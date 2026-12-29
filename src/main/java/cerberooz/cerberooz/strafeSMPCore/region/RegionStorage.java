package cerberooz.cerberooz.strafeSMPCore.region;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class RegionStorage {
    record Id(UUID world, String region) {}
    record Settings(boolean enabled, boolean paused, boolean immunity, int delay, String rate,
                    String revision, String geometry, List<Long> fullPending, Map<Long, Long> dirty, Boolean autoRestore, Set<Long> playerDirty,
                    Boolean build) {
        boolean autoRestoreEnabled() { return autoRestore == null || autoRestore; }
        boolean buildEnabled() { return build == null || build; }
    }
    record Block(int index, String data, List<String> front, List<String> back, List<String> banner) {}
    record Decoration(List<String> front, List<String> back, List<String> banner) {
        Decoration {
            if (front != null) front = List.copyOf(front);
            if (back != null) back = List.copyOf(back);
            if (banner != null) banner = List.copyOf(banner);
        }
    }

    static final class Palette extends AbstractList<Block> implements RandomAccess {
        private final String[] states;
        private final int[] positions, stateIds;
        private final Map<Integer, Decoration> decorations;

        Palette(List<Block> blocks) {
            Map<String, Integer> ids = new LinkedHashMap<>();
            Map<Integer, Decoration> metadata = new HashMap<>();
            positions = new int[blocks.size()];
            stateIds = new int[blocks.size()];
            for (int i = 0; i < blocks.size(); i++) {
                Block block = blocks.get(i);
                positions[i] = block.index();
                stateIds[i] = ids.computeIfAbsent(block.data(), ignored -> ids.size());
                if (block.front() != null || block.back() != null || block.banner() != null)
                    metadata.put(i, new Decoration(block.front(), block.back(), block.banner()));
            }
            states = ids.keySet().toArray(String[]::new);
            decorations = Map.copyOf(metadata);
        }

        Palette(PaletteData data) throws IOException {
            states = data.states();
            positions = data.positions();
            stateIds = data.stateIds();
            decorations = Map.copyOf(data.decorations());
            if (positions.length != stateIds.length || positions.length > RegionPlus.MAX_BLOCKS)
                throw new IOException("Invalid RegionPlus palette size");
            for (int i = 0; i < positions.length; i++) {
                if (positions[i] < 0 || i > 0 && positions[i] <= positions[i - 1]
                        || stateIds[i] < 0 || stateIds[i] >= states.length || states[stateIds[i]] == null)
                    throw new IOException("Invalid RegionPlus palette entry");
            }
        }

        PaletteData data() { return new PaletteData(states, positions, stateIds, decorations); }
        boolean containsPosition(int index) { return Arrays.binarySearch(positions, index) >= 0; }
        Block find(int index) {
            int offset = Arrays.binarySearch(positions, index);
            return offset < 0 ? null : get(offset);
        }
        @Override public int size() { return positions.length; }
        @Override public Block get(int offset) {
            Decoration decoration = decorations.isEmpty() ? null : decorations.get(offset);
            return new Block(positions[offset], states[stateIds[offset]],
                    decoration == null ? null : decoration.front(),
                    decoration == null ? null : decoration.back(),
                    decoration == null ? null : decoration.banner());
        }
    }

    private record PaletteData(String[] states, int[] positions, int[] stateIds, Map<Integer, Decoration> decorations) {}

    static final class ChunkIndex {
        private final int first;
        private final BitSet positions, solid;

        private ChunkIndex(int first, BitSet positions, BitSet solid) {
            this.first = first;
            this.positions = positions;
            this.solid = solid;
        }

        static ChunkIndex from(Palette palette) {
            int first = palette.isEmpty() ? 0 : palette.positions[0];
            BitSet positions = new BitSet(), solid = new BitSet();
            for (int i = 0; i < palette.size(); i++) {
                int bit = palette.positions[i] - first;
                positions.set(bit);
                String state = palette.states[palette.stateIds[i]];
                if (!state.equals("minecraft:air") && !state.equals("minecraft:cave_air")
                        && !state.equals("minecraft:void_air")) solid.set(bit);
            }
            return new ChunkIndex(first, positions, solid);
        }

        int size() { return positions.cardinality(); }
        boolean containsPosition(int index) { return index >= first && positions.get(index - first); }
        boolean hasMapBlock(int index) { return index >= first && solid.get(index - first); }

        void write(DataOutputStream out) throws IOException {
            out.writeInt(1);
            out.writeInt(first);
            writeBits(out, positions);
            writeBits(out, solid);
        }

        private static void writeBits(DataOutputStream out, BitSet bits) throws IOException {
            byte[] bytes = bits.toByteArray();
            out.writeInt(bytes.length);
            out.write(bytes);
        }

        static ChunkIndex read(DataInputStream in) throws IOException {
            if (in.readInt() != 1) throw new IOException("Unsupported RegionPlus chunk index version");
            int first = in.readInt();
            if (first < 0 || first >= RegionPlus.MAX_BLOCKS) throw new IOException("Invalid RegionPlus index offset");
            BitSet positions = readBits(in), solid = readBits(in);
            BitSet outside = (BitSet) solid.clone();
            outside.andNot(positions);
            if (!outside.isEmpty() || (long) first + positions.length() > RegionPlus.MAX_BLOCKS)
                throw new IOException("Invalid RegionPlus protection index");
            return new ChunkIndex(first, positions, solid);
        }

        private static BitSet readBits(DataInputStream in) throws IOException {
            int length = in.readInt();
            if (length < 0 || length > (RegionPlus.MAX_BLOCKS + 7) / 8)
                throw new IOException("Invalid RegionPlus index size");
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            return BitSet.valueOf(bytes);
        }
    }

    record Saved(Id id, Settings settings, Map<Long, ChunkIndex> chunks) {}
    private static final Gson GSON = new Gson();
    private final Path root;
    // Accessed only by RegionPlus's disk worker. Job-local references survive cache eviction.
    private final Map<Path, Palette> cache = new LinkedHashMap<>(8, 0.75f, true);

    RegionStorage(Path root) { this.root = root; }

    List<Saved> load() throws IOException {
        if (!Files.isDirectory(root)) return List.of();
        List<Saved> result = new ArrayList<>();
        int allBlocks = 0;
        try (var worlds = Files.list(root)) {
            for (Path world : worlds.filter(Files::isDirectory).toList()) {
                UUID id;
                try { id = UUID.fromString(world.getFileName().toString()); }
                catch (IllegalArgumentException ignored) { continue; }
                try (var regions = Files.list(world)) {
                    for (Path folder : regions.filter(Files::isDirectory).toList()) {
                        Path config = folder.resolve("region.json");
                        if (!Files.isRegularFile(config)) continue;
                        Settings settings = GSON.fromJson(Files.readString(config), Settings.class);
                        Map<Long, ChunkIndex> chunks = new TreeMap<>();
                        if (settings.revision() != null) {
                            try (var paths = Files.list(folder.resolve(UUID.fromString(settings.revision()).toString()))) {
                                int total = 0;
                                for (Path path : paths.filter(p -> p.toString().endsWith(".gz")).toList()) {
                                    long key = Long.parseLong(path.getFileName().toString().replace(".gz", ""));
                                    ChunkIndex index = loadIndex(path);
                                    int count = index.size();
                                    if ((total += count) > RegionPlus.MAX_BLOCKS
                                            || (allBlocks += count) > RegionPlus.MAX_TOTAL_BLOCKS
                                            || chunks.size() >= RegionPlus.MAX_CHUNKS)
                                        throw new IOException("Region snapshot exceeds limits: " + folder);
                                    chunks.put(key, index);
                                }
                            }
                        }
                        result.add(new Saved(new Id(id, folder.getFileName().toString()), settings, chunks));
                        if (result.size() > RegionPlus.MAX_REGIONS) throw new IOException("Too many RegionPlus regions");
                    }
                }
            }
        }
        return result;
    }

    void save(Id id, Settings settings) throws IOException {
        write(folder(id).resolve("region.json"), out -> out.write(GSON.toJson(settings).getBytes(StandardCharsets.UTF_8)));
    }

    ChunkIndex chunk(Id id, String revision, long key, List<Block> blocks) throws IOException {
        Palette palette = new Palette(blocks);
        Path path = chunkPath(id, revision, key);
        write(path, out -> {
            try (var zip = new GZIPOutputStream(out); var writer = new OutputStreamWriter(zip, StandardCharsets.UTF_8)) {
                GSON.toJson(palette.data(), writer);
            }
        });
        ChunkIndex index = ChunkIndex.from(palette);
        writeIndex(path, index);
        cache.remove(path);
        return index;
    }

    Palette readChunk(Id id, String revision, long key) throws IOException {
        Path path = chunkPath(id, revision, key);
        Palette palette = cache.get(path);
        if (palette != null) return palette;
        palette = readPalette(path);
        cache.put(path, palette);
        if (cache.size() > 4) cache.remove(cache.keySet().iterator().next());
        return palette;
    }

    private static ChunkIndex loadIndex(Path chunk) throws IOException {
        Path index = indexPath(chunk);
        if (Files.exists(index)) {
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(index)))) {
                return ChunkIndex.read(in);
            }
        }
        // Existing revisions are upgraded a chunk at a time without retaining their palettes.
        ChunkIndex rebuilt = ChunkIndex.from(readPalette(chunk));
        writeIndex(chunk, rebuilt);
        return rebuilt;
    }

    private static void writeIndex(Path chunk, ChunkIndex index) throws IOException {
        write(indexPath(chunk), out -> {
            var data = new DataOutputStream(out);
            index.write(data);
        });
    }

    private static Path indexPath(Path chunk) { return chunk.resolveSibling(chunk.getFileName() + ".idx"); }

    private Path chunkPath(Id id, String revision, long key) {
        return folder(id).resolve(UUID.fromString(revision).toString()).resolve(key + ".gz");
    }

    private static Palette readPalette(Path path) throws IOException {
        try (var reader = new JsonReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(path)), StandardCharsets.UTF_8))) {
            return reader.peek() == JsonToken.BEGIN_ARRAY
                    ? new Palette(GSON.<List<Block>>fromJson(reader, new TypeToken<List<Block>>() {}.getType()))
                    : new Palette(GSON.<PaletteData>fromJson(reader, PaletteData.class));
        }
    }

    void discard(Id id, String revision) throws IOException {
        if (revision == null) return;
        Path dir = folder(id).resolve(UUID.fromString(revision).toString());
        cache.keySet().removeIf(path -> path.startsWith(dir));
        if (!Files.isDirectory(dir)) return;
        try (var files = Files.list(dir)) {
            for (Path file : files.toList()) Files.deleteIfExists(file);
        }
        Files.deleteIfExists(dir);
    }

    private Path folder(Id id) {
        if (!id.region().matches("[a-z0-9_+'-]{1,100}")) throw new IllegalArgumentException("Unsupported region ID");
        return root.resolve(id.world().toString()).resolve(id.region());
    }

    private interface Output { void write(OutputStream out) throws IOException; }
    private static void write(Path file, Output writer) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), ".region-", ".tmp");
        try {
            try (var out = Files.newOutputStream(temp)) { writer.write(out); }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
}
