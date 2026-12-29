package cerberooz.cerberooz.strafeSMPCore.module;

import com.google.gson.Gson;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.io.*;

/** Ordered durable I/O only; never reads or changes Bukkit state. */
final class MoleChamberJournal implements AutoCloseable {
    private final Path directory;
    private final Gson gson = new Gson();
    private final ExecutorService writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(128), r -> { Thread t = new Thread(r, "Strafe-mole-journal"); t.setDaemon(true); return t; }, new ThreadPoolExecutor.AbortPolicy());
    MoleChamberJournal(Path directory) { this.directory = directory; }
    CompletableFuture<List<MolerDreamController.Saved>> load() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Files.createDirectories(directory); List<MolerDreamController.Saved> result = new ArrayList<>();
                try (var files = Files.newDirectoryStream(directory, "*.json")) {
                    for (Path path : files) {
                        if (Files.size(path) > 2_000_000) throw new IllegalStateException("Oversized mole chamber journal");
                        var saved = gson.fromJson(Files.readString(path), MolerDreamController.Saved.class);
                        if (saved == null || saved.id() == null || !path.getFileName().toString().equals(saved.id() + ".json"))
                            throw new IllegalStateException("Invalid mole chamber journal identity");
                        // Permanent chambers (format 2) and migrated legacy records need only recovery metadata.
                        // The controller no longer restores terrain, including old interrupted chambers.
                        result.add(saved);
                        if (result.size() > 25_000) throw new IllegalStateException("Mole recovery journal limit exceeded");
                    }
                }
                // Process interrupted-entry records before lightweight cooldown tombstones.
                result.sort(Comparator.comparingInt((MolerDreamController.Saved record) -> "RETIRED".equals(record.phase()) ? 1 : 0)
                    .thenComparingLong(MolerDreamController.Saved::createdOrder));
                return result;
            } catch (Exception error) { throw new CompletionException(error); }
        }, writer);
    }
    CompletableFuture<Void> save(MolerDreamController.Saved saved) {
        try {
            return CompletableFuture.runAsync(() -> {
                try {
                    Files.createDirectories(directory);
                    Path terrain = directory.resolve(saved.id() + ".terrain.gz");
                    Path target = directory.resolve(saved.id() + ".json"), temporary = directory.resolve(saved.id() + ".tmp");
                    Files.writeString(temporary, gson.toJson(saved.withTerrain(null)), StandardCharsets.UTF_8);
                    force(temporary);
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); syncDirectory();
                    // Delete obsolete snapshots only after permanent-room metadata is durably installed.
                    if (saved.format() == 2 || "RETIRED".equals(saved.phase()) && saved.terrainBoot() == 0) {
                        Files.deleteIfExists(terrain); syncDirectory();
                    }
                } catch (Exception error) { throw new CompletionException(error); }
            }, writer);
        } catch (RejectedExecutionException busy) { return CompletableFuture.failedFuture(busy); }
    }
    private static void force(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) { channel.force(true); }
    }
    CompletableFuture<Void> delete(UUID id) {
        try {
            return CompletableFuture.runAsync(() -> {
                try {
                    Files.deleteIfExists(directory.resolve(id + ".json")); syncDirectory();
                    Files.deleteIfExists(directory.resolve(id + ".terrain.gz")); syncDirectory();
                }
                catch (Exception error) { throw new CompletionException(error); }
            }, writer);
        } catch (RejectedExecutionException busy) { return CompletableFuture.failedFuture(busy); }
    }
    private void syncDirectory() throws Exception {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"))
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }
    @Override public void close() { writer.shutdown(); }
}
