package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.configuration.file.YamlConfiguration;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** Small bounded writer; no disk or YAML file access runs on the command thread. */
final class QueueSettingsWriter implements AutoCloseable {
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(1), task -> {
            Thread thread = new Thread(task, "Strafe-Queue-Settings"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());

    CompletableFuture<Void> save(Path target, String fallback, boolean enabled) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            worker.execute(() -> {
                try {
                    YamlConfiguration yaml = new YamlConfiguration();
                    // Change only this setting in the current file, preserving other configuration values.
                    if (Files.exists(target)) yaml.load(target.toFile()); else yaml.loadFromString(fallback);
                    yaml.set("battles.queue.enabled", enabled);
                    Files.createDirectories(target.getParent());
                    Path temporary = Files.createTempFile(target.getParent(), "queue-settings-", ".tmp");
                    try {
                        Files.writeString(temporary, yaml.saveToString(), StandardCharsets.UTF_8);
                        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
                        try { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
                        catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
                    } finally { Files.deleteIfExists(temporary); }
                    result.complete(null);
                } catch (Exception error) { result.completeExceptionally(error); }
            });
        } catch (RejectedExecutionException error) { result.completeExceptionally(error); }
        return result;
    }

    @Override public void close() { worker.shutdown(); }
}
