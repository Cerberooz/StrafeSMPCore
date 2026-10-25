package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.configuration.file.YamlConfiguration;
import java.nio.file.*;
import java.util.concurrent.*;

/** Real filesystem verification; no Bukkit server or production configuration is needed. */
public final class QueueSettingsVerification {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("strafe-queue-settings-");
        try (QueueSettingsWriter writer = new QueueSettingsWriter()) {
            Path target = root.resolve("nested/config.yml");
            writer.save(target, "unrelated: preserved\nbattles:\n  queue:\n    enabled: true\n", false).get(5, TimeUnit.SECONDS);
            YamlConfiguration yaml = new YamlConfiguration(); yaml.load(target.toFile());
            expect(!yaml.getBoolean("battles.queue.enabled"), "first save uses fallback and creates parent directory");
            expect("preserved".equals(yaml.getString("unrelated")), "fallback values preserved");
            Files.writeString(target, "unrelated: edited-on-disk\nbattles:\n  queue:\n    enabled: false\n");
            writer.save(target, "unrelated: stale\n", true).get(5, TimeUnit.SECONDS);
            yaml.load(target.toFile());
            expect(yaml.getBoolean("battles.queue.enabled"), "existing setting updated");
            expect("edited-on-disk".equals(yaml.getString("unrelated")), "existing disk values beat stale fallback");

            String malformed = "unrelated: [\n"; Files.writeString(target, malformed);
            expectFailure(writer.save(target, "", false), "malformed configuration fails without replacement");
            expect(malformed.equals(Files.readString(target)), "malformed original remains intact");
            Path blocker = root.resolve("regular-file"); Files.writeString(blocker, "keep");
            expectFailure(writer.save(blocker.resolve("config.yml"), "", true), "unwritable parent reports failure");
            expect("keep".equals(Files.readString(blocker)), "failed save preserves blocking file");
            try (var files = Files.walk(root)) {
                expect(files.noneMatch(p -> p.getFileName().toString().startsWith("queue-settings-")), "temporary files cleaned");
            }
            writer.close();
            expectFailure(writer.save(target, "", true), "closed writer rejects new work");
        } finally {
            // Delete only the known temporary directory created by this program.
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
        System.out.println("Queue settings verification passed: " + assertions + " assertions");
    }

    private static void expectFailure(CompletableFuture<Void> future, String description) throws Exception {
        try { future.get(5, TimeUnit.SECONDS); throw new AssertionError(description); }
        catch (ExecutionException expected) { assertions++; }
    }
    private static void expect(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        assertions++;
    }
}
