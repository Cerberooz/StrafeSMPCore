package cerberooz.cerberooz.strafeSMPCore.battle;

import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.extent.clipboard.BlockArrayClipboard;
import com.sk89q.worldedit.extent.clipboard.io.BuiltInClipboardFormat;
import com.sk89q.worldedit.function.operation.ForwardExtentCopy;
import com.sk89q.worldedit.function.operation.Operations;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.CuboidRegion;
import com.fastasyncworldedit.core.extent.processor.lighting.RelightMode;
import com.fastasyncworldedit.core.extent.clipboard.CPUOptimizedClipboard;
import org.bukkit.World;
import java.nio.file.*;
import java.io.*;

/** All methods run on the bounded arena executor, never on the server thread. */
final class FaweCellBackend {
    private final com.sk89q.worldedit.world.World extent;
    private final int minY, maxY;
    FaweCellBackend(World world) {
        extent = BukkitAdapter.adapt(world); minY = world.getMinHeight(); maxY = world.getMaxHeight() - 1;
    }
    void capture(int cx, int cz, Path destination) throws Exception {
        var min = BlockVector3.at(cx << 4, minY, cz << 4);
        var max = BlockVector3.at((cx << 4) + 15, maxY, (cz << 4) + 15);
        var region = new CuboidRegion(extent, min, max);
        // One chunk at a time: use a bounded memory buffer instead of FAWE's
        // global clipboard factory, which leaves random .bd files on disk.
        try (var clipboard = new BlockArrayClipboard(region, new CPUOptimizedClipboard(region));
             EditSession session = session()) {
            clipboard.setOrigin(min);
            var copy = new ForwardExtentCopy(session, region, clipboard, min);
            copy.setCopyingEntities(false);
            Operations.complete(copy);
            Files.createDirectories(destination.getParent());
            Path temporary = destination.resolveSibling(destination.getFileName() + ".tmp");
            try (var output = new FileOutputStream(temporary.toFile());
                 var writer = BuiltInClipboardFormat.SPONGE_V2_SCHEMATIC.getWriter(output)) {
                writer.write(clipboard);
            }
            try (var file = java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE)) { file.force(true); }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Path manifest = destination.resolveSibling(destination.getFileName() + ".meta"), temporaryManifest = manifest.resolveSibling(manifest.getFileName() + ".tmp");
            String properties = "cx=" + cx + "\ncz=" + cz + "\nminY=" + minY + "\nmaxY=" + maxY + "\nsha256=" + digest(destination) + "\n";
            Files.writeString(temporaryManifest, properties);
            try (var file = java.nio.channels.FileChannel.open(temporaryManifest, StandardOpenOption.WRITE)) { file.force(true); }
            Files.move(temporaryManifest, manifest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"))
                try (var file = java.nio.channels.FileChannel.open(destination.getParent(), StandardOpenOption.READ)) { file.force(true); }
        }
    }

    void verify(int cx, int cz, Path source) throws Exception {
        if (Files.size(source) > 16 * 1024 * 1024) throw new IOException("Chunk schematic exceeds 16MiB limit");
        var manifest = new java.util.Properties();
        try (var input = Files.newInputStream(source.resolveSibling(source.getFileName() + ".meta"))) { manifest.load(input); }
        if (!String.valueOf(cx).equals(manifest.getProperty("cx")) || !String.valueOf(cz).equals(manifest.getProperty("cz"))
                || !String.valueOf(minY).equals(manifest.getProperty("minY")) || !String.valueOf(maxY).equals(manifest.getProperty("maxY"))
                || !digest(source).equals(manifest.getProperty("sha256"))) throw new IOException("Chunk schematic identity/checksum mismatch");
    }

    void restore(int cx, int cz, Path source) throws Exception {
        verify(cx, cz, source);
        try (var input = Files.newInputStream(source);
             // FAST_V2 reads our existing Sponge V2 templates and supports an
             // explicit output factory; the standard Sponge reader ignores it.
             var reader = BuiltInClipboardFormat.FAST_V2.getReader(input);
             var clipboard = reader.read(java.util.UUID.randomUUID(), dimensions -> {
                 if (dimensions.x() != 16 || dimensions.z() != 16 || dimensions.y() != maxY - minY + 1)
                     throw new IllegalArgumentException("Chunk schematic dimensions do not match arena bounds");
                 return new CPUOptimizedClipboard(new CuboidRegion(BlockVector3.ZERO, dimensions.subtract(BlockVector3.ONE)));
             });
             EditSession session = session()) {
            var dimensions = clipboard.getDimensions();
            if (dimensions.x() != 16 || dimensions.z() != 16 || dimensions.y() != maxY - minY + 1)
                throw new IOException("Chunk schematic dimensions do not match arena bounds");
            // Schematic readers may normalize the source coordinates. Anchor explicitly to the expected world chunk.
            var destination = BlockVector3.at(cx << 4, minY, cz << 4);
            var copy = new ForwardExtentCopy(clipboard, clipboard.getRegion(), clipboard.getRegion().getMinimumPoint(), session, destination);
            copy.setCopyingEntities(false);
            Operations.complete(copy);
        }
    }
    private static String digest(Path path) throws Exception {
        var hash = java.security.MessageDigest.getInstance("SHA-256");
        try (var input = new java.security.DigestInputStream(Files.newInputStream(path), hash)) { input.transferTo(OutputStream.nullOutputStream()); }
        return java.util.HexFormat.of().formatHex(hash.digest());
    }
    private EditSession session() {
        // Templates provide recovery; recording an additional FAWE undo history would duplicate the work and storage.
        // OPTIMAL explicitly retains lighting repair even when the server's global fast-mode default differs.
        return WorldEdit.getInstance().newEditSessionBuilder().world(extent)
                .limitUnlimited().changeSetNull().fastMode(true).relightMode(RelightMode.OPTIMAL).build();
    }
}
