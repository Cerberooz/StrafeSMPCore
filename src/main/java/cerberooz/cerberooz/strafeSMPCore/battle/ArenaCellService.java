package cerberooz.cerberooz.strafeSMPCore.battle;

import com.google.gson.Gson;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Main-thread registry with ordered durable metadata and bounded, full-height FAWE chunk resets. */
public final class ArenaCellService implements Listener, AutoCloseable {
    private static final Set<CompletableFuture<Void>> DRAINING = ConcurrentHashMap.newKeySet();
    public record CellLease(String id, World world, int minX, int minZ, int size, double playableSize) {
        public double centerX() { return minX + size / 2.0; }
        public double centerZ() { return minZ + size / 2.0; }
        public int maxX() { return minX + size - 1; }
        public int maxZ() { return minZ + size - 1; }
    }
    public record CellInfo(String id, String state, String reason, String biome, double water,
                           int minX, int minZ, int size, World world) {}
    private static final class Cell {
        String id, state = "NEW", reason = "", biome = "", worldId, rejection = "";
        int minX, minZ, size, cursor, water, samples;
        boolean manual, retired, busy, templateComplete, tainted;
        // Null revision reads legacy templates. Recaptures never overwrite an existing revision.
        String templateRevision, pendingRevision;
        boolean editWasManual;
        TerrainStats editOriginal;
        transient boolean inspecting;
        transient long lastUsed;
        transient long retryAt;
    }
    private record TerrainStats(String biome, String rejection, String reason, int water, int samples) {}
    private final JavaPlugin plugin;
    private final Gson gson = new Gson();
    private final Map<String, Cell> registry = new LinkedHashMap<>();
    private final Map<Long, List<Cell>> chunkIndex = new HashMap<>();
    private final Queue<CompletableFuture<CellLease>> waiters = new ArrayDeque<>();
    private final Set<CompletableFuture<CellLease>> reservations = new HashSet<>();
    private final ExecutorService workers = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "Strafe-arena-FAWE"); t.setDaemon(true); return t;
    });
    private final ExecutorService journal = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Strafe-arena-journal"); t.setDaemon(true); return t;
    });
    private final Path directory;
    private World world;
    private FaweCellBackend backend;
    private BukkitTask timer;
    private volatile boolean closed;
    private boolean loaded, healthy = true, paused, validating, initializing;
    private int pitch, border, activeJobs, maxConcurrency, demand, maxActiveCells, maxActiveChunks;
    private double playable, maxWater, pauseMspt, resumeMspt;
    private long healthySince;
    private long allocationSequence;
    private boolean generate;

    public ArenaCellService(JavaPlugin plugin) { this.plugin = plugin; directory = plugin.getDataFolder().toPath().resolve("arenas"); }
    public void start() {
        if (timer != null || closed || initializing) return;
        initializing = true;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        readConfig();
        if (world == null || !Bukkit.getPluginManager().isPluginEnabled("FastAsyncWorldEdit") || !plugin.getConfig().getBoolean("battles.arena-cells.enabled", true)) {
            healthy = false; plugin.getLogger().severe("Arena cells require a loaded arena world and FastAsyncWorldEdit."); return;
        }
        backend = new FaweCellBackend(world);
        String loadedWorldId = world.getUID().toString();
        CompletableFuture.allOf(DRAINING.toArray(CompletableFuture[]::new)).handle((ignored, priorError) -> null).thenApplyAsync(ignored -> {
            try {
                Path file = directory.resolve("cells.json");
                if (!Files.exists(file)) {
                    if (Files.isDirectory(directory.resolve("templates"))) throw new IllegalStateException("Arena registry missing while original templates exist");
                    return new Cell[0];
                }
                if (Files.size(file) > 8 * 1024 * 1024) throw new IllegalStateException("Arena registry exceeds size limit");
                Cell[] cells = gson.fromJson(Files.readString(file), Cell[].class);
                if (cells == null) throw new IllegalStateException("Empty arena registry");
                boolean differentWorld = cells.length > 0 && Arrays.stream(cells)
                        .anyMatch(cell -> cell != null && !loadedWorldId.equals(cell.worldId));
                if (differentWorld) {
                    String oldWorldId = cells[0] == null ? null : cells[0].worldId;
                    if (oldWorldId == null || Arrays.stream(cells).anyMatch(cell -> cell == null
                            || !oldWorldId.equals(cell.worldId) || cell.tainted
                            || !Set.of("NEW", "CAPTURING", "READY", "DISABLED").contains(cell.state))) {
                        throw new IllegalStateException("Arena world changed with unfinished restoration or invalid metadata; old registry retained for recovery");
                    }
                    // A clean replacement world needs fresh scans; never apply the previous world's templates.
                    // Keep the registry and its UUID-scoped templates for investigation/recovery.
                    Path archive = directory.resolve("archived-registries").resolve(UUID.randomUUID() + ".json");
                    Files.createDirectories(archive.getParent());
                    Files.copy(file, archive);
                    try (FileChannel channel = FileChannel.open(archive, StandardOpenOption.WRITE)) { channel.force(true); }
                    Path temporary = directory.resolve("cells.json.tmp");
                    Files.writeString(temporary, "[]", StandardCharsets.UTF_8);
                    try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"))
                        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
                    plugin.getLogger().info("Recreated arena world detected. Archived old registry; preparing a fresh arena grid.");
                    return new Cell[0];
                }
                return cells;
            } catch (Exception e) { throw new CompletionException(e); }
        }, journal).whenComplete((cells, error) -> main(() -> {
            if (error != null) { fail(error); return; }
            for (Cell cell : cells) {
                if (cell.id == null || !cell.id.matches("g[0-9]+_-?[0-9]+_-?[0-9]+") || cell.state == null || !Set.of("NEW", "CAPTURING", "READY", "RESERVED", "IN_USE", "RESETTING", "DISABLED", "EDITING", "RECAPTURING").contains(cell.state) || cell.worldId == null
                        || !cell.worldId.equals(world.getUID().toString()) || cell.size < 16 || cell.size > 512 || cell.size % 32 != 0
                        || (cell.minX & 15) != 0 || (cell.minZ & 15) != 0 || Math.abs((long) cell.minX) > 8192 || Math.abs((long) cell.minZ) > 8192
                        || registry.containsKey(cell.id) || registry.size() >= 1024 || !validRevision(cell.templateRevision) || !validRevision(cell.pendingRevision)
                        || maintenance(cell) && (!cell.templateComplete || cell.tainted)) { fail(new IllegalStateException("Invalid arena metadata/world identity")); return; }
                try {
                    String[] coordinates = cell.id.substring(1).split("_");
                    if (Integer.parseInt(coordinates[0]) != cell.size
                            || (long) Integer.parseInt(coordinates[1]) * cell.size - cell.size / 2 != cell.minX
                            || (long) Integer.parseInt(coordinates[2]) * cell.size - cell.size / 2 != cell.minZ)
                        throw new IllegalArgumentException("Arena ID/coordinates mismatch");
                } catch (RuntimeException malformed) { fail(malformed); return; }
                cell.busy = false;
                // Retry unused cells rejected by the old rule that prohibited nearby water.
                // A fresh scan still checks lava, oceans and the configured water percentage.
                if (cell.state.equals("DISABLED") && !cell.manual && !cell.tainted && !cell.templateComplete
                        && "Water/lava near participant spawn zones".equals(cell.reason)) {
                    cell.state = "NEW"; cell.reason = ""; cell.cursor = cell.water = cell.samples = 0;
                }
                if (maintenance(cell)) {
                    // Never restore an old template over unfinished admin edits after restart/crash.
                    cell.state = "EDITING"; cell.manual = true; cell.pendingRevision = null; cell.cursor = 0;
                    cell.reason = "Edit mode retained after restart. Finish edits, leave the cell, then recapture.";
                } else if (cell.templateComplete && !cell.state.equals("DISABLED")) {
                    // READY metadata can precede Minecraft's region-file flush. Always repair on restart.
                    cell.state = "RESETTING"; cell.cursor = 0;
                } else if (Set.of("RESERVED", "IN_USE", "RESETTING", "CAPTURING").contains(cell.state)) {
                    // CAPTURING never hosted a match. Restart validation; other dirty states require their originals.
                    cell.state = cell.state.equals("CAPTURING") ? "NEW" : "RESETTING";
                    cell.cursor = 0; cell.water = 0; cell.samples = 0;
                }
                registry.put(cell.id, cell);
            }
            loaded = true; reconcile();
            timer = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20,
                    Math.max(2, Math.min(100, plugin.getConfig().getInt("battles.arena-cells.work-interval-ticks", 5))));
        }));
    }

    private void readConfig() {
        var config = plugin.getConfig(); String root = "battles.arena-cells.", battle = "battles.";
        World requested = Bukkit.getWorld(config.getString(battle + "arena-world", "teambattles"));
        if (world != null && requested != world && !registry.isEmpty()) { fail(new IllegalStateException("Arena world cannot change with an existing registry")); return; }
        world = requested;
        playable = Math.max(16, Math.min(400, finite(config.getDouble(battle + "starting-border-size", 80), 80)));
        int buffer = Math.max(8, config.getInt(battle + "arena-edge-buffer", 8));
        int derived = (int) Math.ceil((playable + buffer * 2 + 32) / 32) * 32;
        pitch = config.getInt(root + "cell-size", 0); if (pitch == 0) pitch = derived;
        pitch = Math.max(derived, Math.min(512, (pitch + 31) / 32 * 32));
        border = Math.max(pitch, Math.min(4096, config.getInt(root + "world-border-size", 1000)));
        maxWater = Math.max(0, Math.min(100, finite(config.getDouble(root + "max-water-percent", 40), 40)));
        maxConcurrency = Math.max(1, Math.min(2, config.getInt(root + "max-concurrent-resets", 2)));
        maxActiveCells = Math.max(1, Math.min(64, config.getInt(root + "max-active-cells", 4)));
        maxActiveChunks = Math.max(64, Math.min(4096, config.getInt(root + "max-active-chunks", 256)));
        if ((pitch / 16) * (pitch / 16) > maxActiveChunks) fail(new IllegalArgumentException("Cell footprint exceeds max-active-chunks; raise the budget explicitly"));
        pauseMspt = Math.max(20, Math.min(49, finite(config.getDouble(root + "pause-mspt", 40), 40)));
        resumeMspt = Math.min(pauseMspt - 2, Math.max(10, finite(config.getDouble(root + "resume-mspt", 35), 35)));
        generate = config.getBoolean(root + "generate-missing-chunks", false);
    }

    private static double finite(double value, double fallback) { return Double.isFinite(value) ? value : fallback; }
    private static boolean validRevision(String revision) { return revision == null || revision.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"); }
    private static boolean maintenance(Cell cell) { return Set.of("EDITING", "RECAPTURING").contains(cell.state); }
    private static boolean overlaps(Cell a, Cell b) {
        return a.minX < b.minX + b.size && a.minX + a.size > b.minX && a.minZ < b.minZ + b.size && a.minZ + a.size > b.minZ;
    }

    public void reload() { if (!closed) { readConfig(); if (loaded) reconcile(); } }
    private void reconcile() {
        if (world == null) { fail(new IllegalStateException("Arena world is unavailable")); return; }
        double radius = border / 2.0;
        for (Cell cell : registry.values()) cell.retired = cell.size != pitch || !world.getUID().toString().equals(cell.worldId)
                || cell.minX < -radius || cell.minZ < -radius || cell.minX + cell.size > radius || cell.minZ + cell.size > radius;
        int first = (int) Math.ceil((-radius + pitch / 2.0) / pitch), last = (int) Math.floor((radius - pitch / 2.0) / pitch);
        if ((long) (last - first + 1) * (last - first + 1) > 1024) { fail(new IllegalArgumentException("Arena grid exceeds 1024 cells")); return; }
        for (int x = first; x <= last; x++) for (int z = first; z <= last; z++) {
            String id = "g" + pitch + "_" + x + "_" + z;
            if (registry.containsKey(id)) continue;
            if (registry.size() >= 1024) { fail(new IllegalArgumentException("Arena registry exceeds 1024 cells; archive unused grid generations offline")); return; }
            Cell c = new Cell(); c.id = id; c.minX = x * pitch - pitch / 2; c.minZ = z * pitch - pitch / 2; c.size = pitch; c.worldId = world.getUID().toString(); registry.put(id, c);
        }
        rebuildIndex();
        persist().whenComplete((ignored, error) -> main(() -> { if (error != null) fail(error); else applyBorder(); }));
    }

    private boolean overlapsDirty(Cell cell) {
        return registry.values().stream().anyMatch(other -> other != cell && (other.tainted || maintenance(other) || Set.of("RESERVED", "IN_USE", "RESETTING").contains(other.state))
                && other.minX < cell.minX + cell.size && other.minX + other.size > cell.minX
                && other.minZ < cell.minZ + cell.size && other.minZ + other.size > cell.minZ);
    }
    private void applyBorder() {
        if (world == null) return;
        boolean affected = registry.values().stream().anyMatch(c -> c.retired && (maintenance(c) || Set.of("RESERVED", "IN_USE", "RESETTING").contains(c.state)));
        if (!affected || world.getWorldBorder().getSize() < border) {
            var worldBorder = world.getWorldBorder();
            var center = worldBorder.getCenter();
            if (center.getX() != 0 || center.getZ() != 0) worldBorder.setCenter(0, 0);
            if (worldBorder.getSize() != border) worldBorder.setSize(border);
        }
    }
    private int availableSlots() {
        int active = 0, chunks = 0;
        for (Cell c : registry.values()) if (Set.of("RESERVED", "IN_USE").contains(c.state)) { active++; chunks += (c.size / 16) * (c.size / 16); }
        return Math.max(0, Math.min(maxActiveCells - active, (maxActiveChunks - chunks) / ((pitch / 16) * (pitch / 16))));
    }
    public int readyCount() {
        if (!loaded || !healthy || world == null) return 0;
        int limit = availableSlots();
        if (limit <= 0) return 0;
        List<Cell> dirty = registry.values().stream()
            .filter(c -> c.tainted || maintenance(c) || Set.of("RESERVED", "IN_USE", "RESETTING").contains(c.state)).toList();
        Set<Cell> occupied = new HashSet<>();
        for (Player player : world.getPlayers()) {
            Location location = player.getLocation();
            List<Cell> atChunk = chunkIndex.get(chunkKey(location.getBlockX() >> 4, location.getBlockZ() >> 4));
            if (atChunk != null) for (Cell cell : atChunk)
                if (contains(cell, location.getBlockX(), location.getBlockZ())) occupied.add(cell);
        }
        int ready = 0;
        for (Cell cell : registry.values()) {
            if (!cell.state.equals("READY") || cell.busy || cell.inspecting || cell.manual || cell.retired
                || occupied.contains(cell)) continue;
            boolean overlaps = false;
            for (Cell other : dirty) {
                if (other == cell) continue;
                if (other.minX < cell.minX + cell.size && other.minX + other.size > cell.minX
                    && other.minZ < cell.minZ + cell.size && other.minZ + other.size > cell.minZ) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps && ++ready >= limit) break;
        }
        return ready;
    }
    public void setDemand(int demand) { this.demand = Math.max(0, demand); }
    public boolean shortage() { return readyCount() < 2; }
    public String status() { return closed ? "Stopped" : !healthy ? "Unavailable (failed closed)" : !loaded ? "Loading" : paused ? "Paused (server load)" : "Running"; }
    public List<CellInfo> cells() { return registry.values().stream().map(c -> new CellInfo(c.id,
            maintenance(c) || Set.of("RESERVED", "IN_USE", "RESETTING").contains(c.state) ? c.state : c.manual ? "DISABLED_MANUAL" : c.retired ? "RETIRED" : c.state,
            c.state.equals("RECAPTURING") ? "Saving edited terrain: " + c.cursor + "/" + ((c.size / 16) * (c.size / 16)) + " chunks. Refresh to update."
                : maintenance(c) ? c.reason : c.manual ? "Manually disabled" : c.retired ? "Outside current grid" : c.reason, c.biome,
            c.samples == 0 ? 0 : c.water * 100.0 / c.samples, c.minX, c.minZ, c.size, world)).toList(); }
    public CompletableFuture<CellLease> acquire() {
        var future = new CompletableFuture<CellLease>();
        if (closed || !healthy) future.completeExceptionally(new IllegalStateException("Arena service unavailable"));
        else { waiters.add(future); allocate(); }
        return future;
    }
    public CompletableFuture<CellLease> reserveReady() {
        if (readyCount() == 0) return CompletableFuture.completedFuture(null);
        return acquire();
    }
    private void allocate() {
        while (healthy && !closed && !waiters.isEmpty() && availableSlots() > 0) {
            var future = waiters.peek(); if (future.isDone()) { waiters.remove(); continue; }
            Cell c = registry.values().stream().filter(cell -> cell.state.equals("READY") && !cell.busy && !cell.inspecting && !cell.manual && !cell.retired && !overlapsDirty(cell) && !occupied(cell))
                    .min(Comparator.comparingLong(cell -> cell.lastUsed)).orElse(null);
            if (c == null) return;
            waiters.remove(); reservations.add(future); c.state = "RESERVED"; c.tainted = true; c.lastUsed = ++allocationSequence;
            double reservedPlayable = playable;
            persist().whenComplete((ignored, error) -> main(() -> {
                reservations.remove(future);
                if (error != null || closed) { future.completeExceptionally(error == null ? new IllegalStateException("Arena service stopped") : error); if (error != null) fail(error); return; }
                if (occupied(c)) { c.state = "RESETTING"; c.cursor = 0; persist(); future.completeExceptionally(new IllegalStateException("Arena became occupied")); return; }
                CellLease lease = new CellLease(c.id, world, c.minX, c.minZ, c.size, reservedPlayable);
                if (!future.complete(lease)) release(lease);
            }));
        }
    }
    public void release(CellLease lease) {
        if (closed) return;
        Cell c = registry.get(lease.id()); if (c == null || !Set.of("RESERVED", "IN_USE").contains(c.state)) return;
        c.state = "RESETTING"; c.cursor = 0;
        persist().whenComplete((ignored, error) -> main(() -> { if (error != null) fail(error); }));
    }
    public void activate(CellLease lease) {
        Cell c = registry.get(lease.id());
        if (c == null || !c.state.equals("RESERVED")) throw new IllegalStateException("Arena lease is not reserved");
        c.state = "IN_USE"; // RESERVED is already durably dirty; no synchronous I/O is needed here.
    }
    public void invalidate(CellLease lease, String reason) {
        Cell c = registry.get(lease.id()); if (c == null) return;
        c.rejection = reason; release(lease);
    }
    public boolean beginInspection(String id) {
        Cell c = registry.get(id);
        if (c == null || c.busy || c.inspecting || Set.of("CAPTURING", "RECAPTURING", "RESETTING", "RESERVED", "IN_USE").contains(c.state)) return false;
        c.inspecting = true; return true;
    }
    public void endInspection(String id) { Cell c = registry.get(id); if (c != null) c.inspecting = false; }
    public CompletableFuture<Boolean> disable(String id) { return setEnabled(id, false); }
    public CompletableFuture<Boolean> enable(String id) { return setEnabled(id, true); }
    private CompletableFuture<Boolean> setEnabled(String id, boolean enabled) {
        Cell c = registry.get(id); if (c == null) return CompletableFuture.completedFuture(false);
        if (maintenance(c)) return CompletableFuture.failedFuture(new IllegalStateException("Finish edit mode using Recapture or Discard edits in the arena menu."));
        c.manual = !enabled;
        if (enabled && c.state.equals("DISABLED")) {
            c.state = c.templateComplete || c.tainted ? "RESETTING" : "NEW"; c.reason = ""; c.rejection = ""; c.cursor = 0;
            if (c.state.equals("NEW")) c.water = c.samples = 0;
        }
        return persist().thenApply(ignored -> true);
    }

    /** Freeze matchmaking/reset ownership durably before permitting an administrator to build. */
    public CompletableFuture<Boolean> beginEdit(String id) {
        Cell c = registry.get(id);
        if (c == null) return CompletableFuture.completedFuture(false);
        if (closed || !loaded || !healthy || c.busy || c.inspecting || c.retired || c.tainted || !c.templateComplete
                || !Set.of("READY", "DISABLED").contains(c.state))
            return CompletableFuture.failedFuture(new IllegalStateException("Only idle, fully restored arenas can enter edit mode."));
        if (registry.values().stream().anyMatch(other -> other != c && overlaps(c, other)))
            return CompletableFuture.failedFuture(new IllegalStateException("Overlapping arena grid generations must be resolved before editing this cell."));
        if (world.getPlayers().stream().anyMatch(p -> contains(c, p.getLocation().getBlockX(), p.getLocation().getBlockZ())
                && !p.hasPermission("strafesmpcore.admin")))
            return CompletableFuture.failedFuture(new IllegalStateException("Non-admin players must leave this arena first."));
        c.editWasManual = c.manual; c.manual = true; c.state = "EDITING";
        c.editOriginal = new TerrainStats(c.biome, c.rejection, c.reason, c.water, c.samples);
        c.reason = "Edit terrain here, then leave the cell and use Recapture edited terrain.";
        return maintenanceCommit(c);
    }

    public CompletableFuture<Boolean> recapture(String id) {
        Cell c = registry.get(id);
        CompletableFuture<Boolean> refusal = editRefusal(c);
        if (refusal != null) return refusal;
        if (c.retired) return CompletableFuture.failedFuture(new IllegalStateException("This cell is outside the current grid. Restore the grid settings or discard the edits."));
        c.pendingRevision = UUID.randomUUID().toString(); c.state = "RECAPTURING";
        c.cursor = c.samples = c.water = 0; c.biome = ""; c.rejection = ""; c.reason = "";
        return maintenanceCommit(c);
    }

    public CompletableFuture<Boolean> discardEdits(String id) {
        Cell c = registry.get(id);
        CompletableFuture<Boolean> refusal = editRefusal(c);
        if (refusal != null) return refusal;
        c.state = "RESETTING"; c.cursor = 0; c.manual = c.editWasManual;
        if (c.editOriginal != null) {
            c.biome = c.editOriginal.biome(); c.rejection = c.editOriginal.rejection();
            c.water = c.editOriginal.water(); c.samples = c.editOriginal.samples();
        }
        c.editOriginal = null; c.pendingRevision = null; c.reason = "Restoring the previously saved template.";
        return maintenanceCommit(c);
    }

    private CompletableFuture<Boolean> editRefusal(Cell c) {
        if (c == null) return CompletableFuture.completedFuture(false);
        if (closed || !loaded || !healthy || c.busy || c.inspecting || !c.state.equals("EDITING"))
            return CompletableFuture.failedFuture(new IllegalStateException("This arena is not available for edit completion."));
        if (occupied(c)) return CompletableFuture.failedFuture(new IllegalStateException("Everyone must leave the arena first. Use /spawn, then reopen the arena menu."));
        return null;
    }

    private CompletableFuture<Boolean> maintenanceCommit(Cell c) {
        c.busy = true;
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        persist().whenComplete((ignored, error) -> main(() -> {
            if (error != null) { fail(error); result.completeExceptionally(error); }
            else { c.busy = false; result.complete(true); }
        }));
        return result;
    }

    private void tick() {
        if (closed || !loaded || !healthy || world == null) return;
        double mspt = Bukkit.getServer().getAverageTickTime();
        if (mspt >= pauseMspt || Bukkit.getTPS()[0] < 18.5) { paused = true; healthySince = 0; }
        else if (mspt <= resumeMspt && Bukkit.getTPS()[0] >= 19.5) {
            if (healthySince == 0) healthySince = System.currentTimeMillis();
            if (System.currentTimeMillis() - healthySince >= 5000) paused = false;
        }
        if (paused) return;
        int allowed = (demand > readyCount() || !waiters.isEmpty()) && mspt < resumeMspt && Bukkit.getTPS()[0] >= 19.5
                && healthySince != 0 && System.currentTimeMillis() - healthySince > 10000 ? maxConcurrency : 1;
        for (Cell c : registry.values()) {
            if (activeJobs >= allowed) break;
            if (!c.state.equals("RESETTING") || c.busy || c.inspecting || !canReset(c) || c.retryAt > System.currentTimeMillis() || occupied(c)) continue;
            step(c, false);
        }
        // Explicit recaptures use the same bounded job budget and load pauses as normal preparation.
        for (Cell c : registry.values()) {
            if (activeJobs >= allowed) break;
            if (c.state.equals("RECAPTURING") && !c.busy && !c.inspecting && !occupied(c)) {
                if (c.retired) rejectCapture(c, "Arena grid changed during recapture. Restore the grid settings or discard the edits.");
                else step(c, true);
            }
        }
        if (!validating && activeJobs == 0) {
            Cell fresh = registry.values().stream().filter(c -> c.state.equals("NEW") && !c.retired && !c.manual && !c.inspecting && !overlapsDirty(c) && !occupied(c)).findFirst().orElse(null);
            if (fresh != null) { validating = true; fresh.state = "CAPTURING"; fresh.cursor = fresh.water = fresh.samples = 0;
                persist().whenComplete((ignored, error) -> main(() -> { if (error != null) fail(error); else step(fresh, true); })); }
        }
        for (Cell c : registry.values()) if (c.state.equals("CAPTURING") && !c.busy && activeJobs == 0 && !occupied(c)) { step(c, true); break; }
        allocate(); applyBorder();
    }
    public boolean terrainWorkActive() { return activeJobs > 0 || validating; }

    public boolean overlapsRegion(UUID worldId, int minX, int minZ, int maxX, int maxZ) {
        String id = worldId.toString();
        return registry.values().stream().anyMatch(cell -> id.equals(cell.worldId)
                && minX < (long) cell.minX + cell.size && maxX >= cell.minX
                && minZ < (long) cell.minZ + cell.size && maxZ >= cell.minZ);
    }

    private boolean occupied(Cell cell) { return world.getPlayers().stream().anyMatch(p -> contains(cell, p.getLocation().getBlockX(), p.getLocation().getBlockZ())); }
    private boolean contains(Cell c, int x, int z) { return x >= c.minX && x < c.minX + c.size && z >= c.minZ && z < c.minZ + c.size; }
    private Path template(Cell c, int index) { return template(c, c.templateRevision, index); }
    private Path template(Cell c, String revision, int index) {
        Path base = directory.resolve("templates").resolve(c.worldId).resolve(c.id);
        return (revision == null ? base : base.resolve("versions").resolve(revision)).resolve(index + ".schem");
    }
    private void step(Cell c, boolean capture) {
        if (closed || paused || c.busy) return;
        int edge = c.size / 16, total = edge * edge;
        if (c.cursor >= total) {
            if (c.state.equals("RECAPTURING")) { finishRecapture(c); return; }
            if (!capture) {
                // Loaded-only entity index: no chunk loads here, and bounded removals per scheduler pass.
                int removed = 0;
                var box = new org.bukkit.util.BoundingBox(c.minX, world.getMinHeight(), c.minZ,
                        c.minX + c.size, world.getMaxHeight(), c.minZ + c.size);
                for (var entity : world.getNearbyEntities(box)) {
                    if (entity instanceof Player) return;
                    if (removed++ >= 128) return;
                    entity.remove();
                }
            }
            validating = capture ? false : validating;
            boolean rejected = c.rejection != null && !c.rejection.isEmpty();
            boolean ocean = c.biome.equals("ocean") || c.biome.endsWith("_ocean");
            c.state = rejected || ocean || c.samples > 0 && c.water * 100.0 / c.samples >= maxWater ? "DISABLED" : "READY";
            c.reason = rejected ? c.rejection : ocean ? "Ocean biome is not allowed: " + c.biome
                    : c.state.equals("DISABLED") ? "Surface water must be below " + maxWater + "%" : "";
            c.templateComplete = true; c.tainted = false;
            // READY cannot escape before its durable snapshot is committed.
            c.busy = true;
            persist().whenComplete((ignored, error) -> main(() -> { c.busy = false; if (error != null) fail(error); else allocate(); }));
            return;
        }
        int index = c.cursor, cx = (c.minX >> 4) + index % edge, cz = (c.minZ >> 4) + index / edge;
        c.busy = true; activeJobs++;
        world.getChunkAtAsync(cx, cz, generate).orTimeout(15, TimeUnit.SECONDS).whenComplete((chunk, error) -> main(() -> {
            if (closed) return;
            if (error != null || chunk == null) { finishError(c, error == null ? new IllegalStateException("Chunk not pregenerated") : error); return; }
            chunk.addPluginChunkTicket(plugin);
            if (!healthy || paused || Bukkit.getAverageTickTime() >= pauseMspt || Bukkit.getTPS()[0] < 18.5) {
                chunk.removePluginChunkTicket(plugin); c.busy = false; activeJobs--; return;
            }
            if (occupied(c)) { chunk.removePluginChunkTicket(plugin); c.busy = false; activeJobs--; return; }
            if (capture) {
                var snapshot = chunk.getChunkSnapshot(true, true, false);
                String oceanBiome = null;
                for (int x : new int[]{0, 8, 15}) for (int z : new int[]{0, 8, 15}) {
                    int y = Math.max(world.getMinHeight(), Math.min(world.getMaxHeight() - 1, snapshot.getHighestBlockYAt(x, z)));
                    Material block = snapshot.getBlockType(x, y, z); c.samples++;
                    if (block == Material.WATER || block == Material.LAVA) c.water++;
                    String sampledBiome = snapshot.getBiome(x, y, z).getKey().getKey();
                    if (c.biome.isEmpty()) c.biome = sampledBiome;
                    if (sampledBiome.equals("ocean") || sampledBiome.endsWith("_ocean")) oceanBiome = sampledBiome;
                }
                if (oceanBiome != null) {
                    chunk.removePluginChunkTicket(plugin); c.busy = false; activeJobs--; validating = false;
                    c.biome = oceanBiome;
                    rejectCapture(c, "Ocean biome is not allowed: " + oceanBiome);
                    return;
                }
                double spawnRadius = Math.max(1, Math.min(playable * .42, playable / 2 - Math.max(8, plugin.getConfig().getInt("battles.arena-edge-buffer", 8)) - 2));
                boolean lavaNearSpawn = false;
                for (int x = 0; x < 16; x += 4) for (int z = 0; z < 16; z += 4) {
                    double dx = (cx << 4) + x - (c.minX + c.size / 2.0), dz = (cz << 4) + z - (c.minZ + c.size / 2.0);
                    if (Math.abs(Math.abs(dx) - spawnRadius) > 10 || Math.abs(dz) > spawnRadius) continue;
                    int y = Math.max(world.getMinHeight(), Math.min(world.getMaxHeight() - 1, snapshot.getHighestBlockYAt(x, z)));
                    Material block = snapshot.getBlockType(x, y, z);
                    if (block == Material.LAVA) lavaNearSpawn = true;
                }
                if (lavaNearSpawn) {
                    chunk.removePluginChunkTicket(plugin); c.busy = false; activeJobs--; validating = false;
                    rejectCapture(c, "Lava near participant spawn zones"); return;
                }
                if (c.water * 100.0 >= maxWater * total * 9) {
                    chunk.removePluginChunkTicket(plugin); c.busy = false; activeJobs--; validating = false;
                    rejectCapture(c, "Surface water must be below " + maxWater + "%"); return;
                }
            } else {
                int removed = 0;
                for (var entity : chunk.getEntities()) if (!(entity instanceof Player)) {
                    if (removed++ >= 128) { chunk.removePluginChunkTicket(plugin); c.busy = false; activeJobs--; return; }
                    entity.remove();
                }
            }
            Path file = capture && c.state.equals("RECAPTURING") ? template(c, c.pendingRevision, index) : template(c, index);
            CompletableFuture<Void> operation = CompletableFuture.runAsync(() -> {
                try { if (closed) return; if (capture) backend.capture(cx, cz, file); else backend.restore(cx, cz, file); }
                catch (Exception e) { throw new CompletionException(e); }
            }, workers);
            DRAINING.add(operation);
            operation.whenComplete((ignored, failure) -> { DRAINING.remove(operation); main(() -> {
                if (closed) return;
                if (!capture) for (var entity : chunk.getEntities()) if (!(entity instanceof Player)) entity.remove();
                chunk.removePluginChunkTicket(plugin);
                if (failure != null) { finishError(c, failure); return; }
                activeJobs--; c.busy = false; c.cursor++;
                if (capture && c.cursor == total && c.samples > 0 && c.water * 100.0 / c.samples >= maxWater) {
                    rejectCapture(c, "Surface water must be below " + maxWater + "%");
                }
            }); });
        }));
    }
    private void rejectCapture(Cell c, String reason) {
        boolean recapture = c.state.equals("RECAPTURING");
        c.state = recapture ? "EDITING" : "DISABLED"; c.reason = reason;
        if (recapture) c.pendingRevision = null;
        validating = false;
        persist().whenComplete((ignored, error) -> main(() -> { if (error != null) fail(error); }));
    }

    private void finishRecapture(Cell c) {
        if (!c.rejection.isEmpty() || c.biome.equals("ocean") || c.biome.endsWith("_ocean")
                || c.samples > 0 && c.water * 100.0 / c.samples >= maxWater) {
            rejectCapture(c, "Edited terrain did not pass arena validation. Adjust it and recapture again."); return;
        }
        String revision = c.pendingRevision;
        if (revision == null) { rejectCapture(c, "Recapture version is missing. Recapture again."); return; }
        int edge = c.size / 16;
        Path[] files = new Path[edge * edge];
        for (int i = 0; i < files.length; i++) files[i] = template(c, revision, i);
        c.busy = true; activeJobs++;
        CompletableFuture<Void> verification = CompletableFuture.runAsync(() -> {
            try {
                for (int i = 0; i < files.length; i++) backend.verify((c.minX >> 4) + i % edge, (c.minZ >> 4) + i / edge, files[i]);
            } catch (Exception error) { throw new CompletionException(error); }
        }, workers);
        DRAINING.add(verification);
        verification.whenComplete((ignored, error) -> { DRAINING.remove(verification); main(() -> {
            if (error != null) { finishError(c, error); return; }
            activeJobs--;
            c.templateRevision = revision; c.pendingRevision = null; c.templateComplete = true;
            c.state = "READY"; c.manual = c.editWasManual; c.editOriginal = null; c.tainted = false; c.reason = "";
            // The registry pointer changes atomically only after all versioned files are durable and verified.
            persist().whenComplete((saved, failure) -> main(() -> {
                c.busy = false;
                if (failure != null) fail(failure); else allocate();
            }));
        }); });
    }
    private void finishError(Cell c, Throwable error) {
        activeJobs--; c.busy = false; validating = false;
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String detail = cause.getClass().getSimpleName() + ": "
                + String.valueOf(cause.getMessage()).replace('\n', ' ').replace('\r', ' ');
        detail = detail.substring(0, Math.min(240, detail.length()));
        boolean restoring = c.templateComplete || c.tainted;
        boolean recapturing = c.state.equals("RECAPTURING");
        c.state = recapturing ? "EDITING" : "DISABLED";
        if (recapturing) c.pendingRevision = null;
        c.reason = (recapturing ? "Recapture failed; previous template retained: " : restoring ? "Restoration failed: " : "Initial preparation failed: ") + detail;
        if (!generate && "Chunk not pregenerated".equals(cause.getMessage())) {
            c.reason = "Missing pregenerated chunk; pregenerate this cell's footprint, then enable it again";
        }
        plugin.getLogger().log(java.util.logging.Level.WARNING,
                "Arena " + c.id + " unavailable: " + c.reason, cause);
        persist().whenComplete((ignored, failure) -> main(() -> { if (failure != null) fail(failure); }));
    }
    private boolean canReset(Cell cell) {
        boolean earlier = true;
        for (Cell other : registry.values()) {
            if (other == cell) { earlier = false; continue; }
            if (other.minX >= cell.minX + cell.size || other.minX + other.size <= cell.minX
                    || other.minZ >= cell.minZ + cell.size || other.minZ + other.size <= cell.minZ) continue;
            if (maintenance(other) || other.state.equals("RESERVED") || other.state.equals("IN_USE") || other.busy
                    || other.state.equals("RESETTING") && earlier || other.state.equals("DISABLED") && other.tainted) return false;
        }
        return true;
    }
    private CompletableFuture<Void> persist() {
        String snapshot = gson.toJson(registry.values().toArray(Cell[]::new));
        CompletableFuture<Void> commit = CompletableFuture.runAsync(() -> {
            try {
                Files.createDirectories(directory); Path temporary = directory.resolve("cells.json.tmp");
                Files.writeString(temporary, snapshot, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
                Files.move(temporary, directory.resolve("cells.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                // Linux directory fsync makes the rename durable as well; Windows cannot open directories this way.
                if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"))
                    try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
            } catch (Exception e) { throw new CompletionException(e); }
        }, journal);
        DRAINING.add(commit); commit.whenComplete((ignored, failure) -> DRAINING.remove(commit));
        return commit;
    }
    private void fail(Throwable error) {
        healthy = false;
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        String detail = String.valueOf(cause.getMessage()).replace('\n', ' ');
        plugin.getLogger().severe("Arena service failed closed: " + cause.getClass().getSimpleName() + ": " + detail.substring(0, Math.min(detail.length(), 240)));
        while (!waiters.isEmpty()) waiters.remove().completeExceptionally(error);
        for (var future : reservations) future.completeExceptionally(error);
        reservations.clear();
    }
    private void main(Runnable task) {
        if (closed) return;
        if (plugin.getServer().isPrimaryThread()) task.run();
        else if (plugin.isEnabled()) plugin.getServer().getScheduler().runTask(plugin, () -> { if (!closed) task.run(); });
    }
    private static long chunkKey(int x, int z) { return ((long) x << 32) ^ (z & 0xffffffffL); }
    private void rebuildIndex() {
        chunkIndex.clear();
        for (Cell c : registry.values()) for (int x = c.minX >> 4; x < (c.minX + c.size) >> 4; x++)
            for (int z = c.minZ >> 4; z < (c.minZ + c.size) >> 4; z++)
                chunkIndex.computeIfAbsent(chunkKey(x, z), ignored -> new ArrayList<>()).add(c);
    }
    public boolean resetting(Location location) {
        if (world == null || !world.equals(location.getWorld())) return false;
        var cells = chunkIndex.get(chunkKey(location.getBlockX() >> 4, location.getBlockZ() >> 4));
        return cells != null && cells.stream().anyMatch(c -> Set.of("RESETTING", "CAPTURING", "RECAPTURING").contains(c.state));
    }
    private boolean frozen(Location location) {
        if (world == null || chunkIndex.isEmpty() || !world.equals(location.getWorld())) return false;
        return frozenChunk(location.getBlockX() >> 4, location.getBlockZ() >> 4);
    }
    private boolean frozenBlock(org.bukkit.block.Block block) {
        if (world == null || chunkIndex.isEmpty() || !world.equals(block.getWorld())) return false;
        return frozenChunk(block.getX() >> 4, block.getZ() >> 4);
    }
    private boolean frozenChunk(int x, int z) {
        var cells = chunkIndex.get(chunkKey(x, z));
        // Retired/new grids may overlap an active old grid during a cell-size change.
        if (cells == null) return false;
        for (Cell cell : cells) if (cell.state.equals("IN_USE")) return false;
        return true;
    }
    private boolean blockedFor(Player player, Location location) {
        if (!frozen(location)) return false;
        if (!player.hasPermission("strafesmpcore.admin")) return true;
        var cells = chunkIndex.get(chunkKey(location.getBlockX() >> 4, location.getBlockZ() >> 4));
        return cells == null || cells.stream().noneMatch(c -> c.state.equals("EDITING") && !c.busy);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void physics(BlockPhysicsEvent e) { if (frozenBlock(e.getBlock())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void flow(BlockFromToEvent e) { if (frozen(e.getBlock().getLocation()) || frozen(e.getToBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void change(EntityChangeBlockEvent e) { if (frozen(e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void explode(EntityExplodeEvent e) { e.blockList().removeIf(b -> frozen(b.getLocation())); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void explode(BlockExplodeEvent e) { e.blockList().removeIf(b -> frozen(b.getLocation())); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void place(BlockPlaceEvent e) {
        if (blockedFor(e.getPlayer(), e.getBlock().getLocation()) || e instanceof BlockMultiPlaceEvent multi
                && multi.getReplacedBlockStates().stream().anyMatch(block -> blockedFor(e.getPlayer(), block.getLocation()))) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void breakBlock(BlockBreakEvent e) { if (blockedFor(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void grow(BlockGrowEvent e) { if (frozen(e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void spread(BlockSpreadEvent e) { if (frozen(e.getBlock().getLocation()) || frozen(e.getSource().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void burn(BlockBurnEvent e) { if (frozen(e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void fade(BlockFadeEvent e) { if (frozen(e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void form(BlockFormEvent e) { if (frozen(e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void ignite(BlockIgniteEvent e) { if (frozen(e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void spawn(EntitySpawnEvent e) { if (!(e.getEntity() instanceof Player) && frozen(e.getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void drop(ItemSpawnEvent e) { if (frozen(e.getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void creature(CreatureSpawnEvent e) { if (frozen(e.getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void leaves(LeavesDecayEvent e) { if (frozen(e.getBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void fertilize(BlockFertilizeEvent e) { if (frozen(e.getBlock().getLocation()) || e.getBlocks().stream().anyMatch(b -> frozen(b.getLocation()))) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void tree(org.bukkit.event.world.StructureGrowEvent e) { if (frozen(e.getLocation()) || e.getBlocks().stream().anyMatch(b -> frozen(b.getLocation()))) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void bucket(org.bukkit.event.player.PlayerBucketEmptyEvent e) { if (blockedFor(e.getPlayer(), e.getBlockClicked().getLocation()) || blockedFor(e.getPlayer(), e.getBlockClicked().getRelative(e.getBlockFace()).getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void bucket(org.bukkit.event.player.PlayerBucketFillEvent e) { if (blockedFor(e.getPlayer(), e.getBlockClicked().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void entityTeleport(EntityTeleportEvent e) { if (e.getTo() != null && frozen(e.getTo())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void entityMove(io.papermc.paper.event.entity.EntityMoveEvent e) {
        if (e.getEntity() instanceof Player || world == null || e.getEntity().getWorld() != world || !e.hasChangedBlock()) return;
        if (frozen(e.getTo())) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void playerMove(org.bukkit.event.player.PlayerMoveEvent e) {
        if (e.getTo() != null && resetting(e.getTo()) && !resetting(e.getFrom())) e.setTo(e.getFrom());
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void playerTeleport(org.bukkit.event.player.PlayerTeleportEvent e) {
        if (e.getTo() != null && resetting(e.getTo())) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void interact(org.bukkit.event.player.PlayerInteractEvent e) { if (e.getClickedBlock() != null && blockedFor(e.getPlayer(), e.getClickedBlock().getLocation())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void piston(BlockPistonExtendEvent e) {
        if (frozen(e.getBlock().getLocation()) || e.getBlocks().stream().anyMatch(b -> frozen(b.getLocation()) || frozen(b.getRelative(e.getDirection()).getLocation()))) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void piston(BlockPistonRetractEvent e) {
        if (frozen(e.getBlock().getLocation()) || e.getBlocks().stream().anyMatch(b -> frozen(b.getLocation()) || frozen(b.getRelative(e.getDirection()).getLocation()))) e.setCancelled(true);
    }
    @Override public void close() {
        if (closed) return; closed = true;
        if (timer != null) timer.cancel(); HandlerList.unregisterAll(this);
        while (!waiters.isEmpty()) waiters.remove().completeExceptionally(new IllegalStateException("Arena service stopped"));
        for (var future : reservations) future.completeExceptionally(new IllegalStateException("Arena service stopped"));
        reservations.clear();
        workers.shutdown(); journal.shutdown();
        // The platform removes plugin tickets at disable; do not explicitly unload a chunk while FAWE's current batch is finishing.
        // No blocking await on the server thread. Durable RESERVED/RESETTING states restart full restoration.
    }
}

