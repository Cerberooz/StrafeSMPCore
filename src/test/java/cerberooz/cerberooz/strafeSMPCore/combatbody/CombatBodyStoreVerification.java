package cerberooz.cerberooz.strafeSMPCore.combatbody;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

public final class CombatBodyStoreVerification {
    static int checks;

    static void check(boolean condition, String text) {
        if (!condition) throw new AssertionError(text);
        checks++;
    }

    static ExecutorService worker(CombatBodyStore store) throws Exception {
        var f = CombatBodyStore.class.getDeclaredField("worker");
        f.setAccessible(true);
        return (ExecutorService) f.get(store);
    }

    static void close(CombatBodyStore store) throws Exception {
        store.close();
        check(
                worker(store).awaitTermination(5, TimeUnit.SECONDS),
                "worker shuts down");
    }

    public static void main(String[] args) throws Exception {
        checks += CombatLogoutVerification.run();
        checks += CombatRecoveryVerification.run();
        checks += cerberooz.cerberooz.strafeSMPCore.module.DeathMessageVerification.run();
        check(CombatBodies.timerSegments(30_000, 30_000) == 20, "refreshed timer shows a full bar");
        check(CombatBodies.timerSegments(28_500, 30_000) == 19, "timer progresses after one twentieth of its duration");
        check(CombatBodies.timerSegments(25_000, 30_000) == 17, "elapsed timer drains smaller segments");
        check(CombatBodies.timerSegments(15_000, 30_000) == 10, "half a timer shows half a bar");
        check(CombatBodies.timerSegments(1, 30_000) == 1, "last segment stays filled until expiry");
        check(CombatBodies.timerSegments(0, 30_000) == 0, "expired timer is empty");
        Path root = Path.of("build/verification/combat-body-store/" + UUID.randomUUID());
        Files.createDirectories(root);
        Path file = root.resolve("bodies.db");
        CombatBodyRecord record = new CombatBodyRecord();
        record.player = UUID.randomUUID();
        record.generation = UUID.randomUUID();
        record.name = "Player";
        record.world = UUID.randomUUID();
        record.maxHealth = 40;
        record.health = 13;
        record.items = "original-inventory";
        record.originalItems = "original-baseline";
        record.gear = "gear";
        record.originalFingerprint = "fingerprint";
        CombatBodyStore store = new CombatBodyStore(file);
        check(store.open().get(5, TimeUnit.SECONDS).isEmpty(), "new journal empty");
        store.save(record).get(5, TimeUnit.SECONDS);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement s = db.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT payload FROM bodies")) {
                check(
                        rs.next() && !rs.getString(1).contains("original-inventory")
                            && !rs.getString(1).contains("original-baseline"),
                        "inventory excluded from periodic payload");
            }
            record.items = "must-not-rewrite-inventory";
            record.originalItems = "must-not-rewrite-baseline";
            record.health = 9;
            record.effects.add(new CombatBodyRecord.Effect("minecraft:speed", 100, 0, false, true, true));
            CountDownLatch releaseWorker = new CountDownLatch(1);
            worker(store).submit(() -> releaseWorker.await(5, TimeUnit.SECONDS));
            CompletableFuture<Void> queued;
            try {
                queued = store.save(record);
                record.health = 1;
                record.effects.clear();
            } finally {
                releaseWorker.countDown();
            }
            queued.get(5, TimeUnit.SECONDS);
            try (ResultSet rs = s.executeQuery("SELECT payload FROM bodies")) {
                check(rs.next(), "queued checkpoint persisted");
                CombatBodyRecord saved = new com.google.gson.Gson().fromJson(rs.getString(1), CombatBodyRecord.class);
                check(saved.health == 9 && saved.effects.size() == 1,
                        "queued checkpoint retains original health and a detached effect list");
            }
            record.health = 9;
            try (ResultSet rs = s.executeQuery("SELECT items FROM body_inventories")) {
                check(
                        rs.next() && rs.getString(1).equals("original-inventory"),
                        "checkpoints leave immutable inventory untouched");
            }
            try (ResultSet rs = s.executeQuery("SELECT items FROM body_originals")) {
                check(rs.next() && rs.getString(1).equals("original-baseline"),
                        "checkpoints do not rewrite the reconnect baseline");
            }
            record.phase = "DROP_STARTED";
            record.items = "death-inventory";
            store.save(record).get(5, TimeUnit.SECONDS);
            try (ResultSet rs = s.executeQuery("SELECT items FROM body_inventories")) {
                check(
                        rs.next() && rs.getString(1).equals("death-inventory"),
                        "death snapshot records final equipment");
            }
        }
        close(store);
        store = new CombatBodyStore(file);
        var loaded = store.open().get(5, TimeUnit.SECONDS);
        check(loaded.size() == 1, "restart loads outstanding record");
        var revived = loaded.getFirst();
        check(revived.originalItems.equals("original-baseline"),
                "death snapshot does not replace the original reconnect inventory");
        check(
                revived.phase.equals("DROP_STARTED")
                        && revived.items.equals("death-inventory")
                        && revived.health == 9,
                "durable ambiguous death snapshot preserved");
        revived.phase = "DEAD";
        store.save(revived).get(5, TimeUnit.SECONDS);
        close(store);
        store = new CombatBodyStore(file);
        revived = store.open().get(5, TimeUnit.SECONDS).getFirst();
        check(revived.items == null, "dead receipts avoid retaining inventory in memory");
        check(revived.originalItems.equals("original-baseline"),
                "dead receipts retain the baseline for reconnect verification");
        revived.phase = "COMPLETE";
        store.save(revived).get(5, TimeUnit.SECONDS);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement s = db.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM body_inventories")) {
            check(rs.next() && rs.getInt(1) == 0, "completed receipt releases inventory blob");
        }
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement s = db.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM body_originals")) {
            check(rs.next() && rs.getInt(1) == 0, "completed receipt releases reconnect baseline");
        }
        revived.generation = UUID.randomUUID();
        revived.phase = "ACTIVE";
        revived.items = "new-generation";
        revived.originalItems = "new-baseline";
        store.save(revived).get(5, TimeUnit.SECONDS);
        UUID current = revived.generation;
        revived.generation = UUID.randomUUID();
        store.save(revived).get(5, TimeUnit.SECONDS);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement s = db.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM body_inventories")) {
            check(rs.next() && rs.getInt(1) == 1, "new generation removes orphaned old snapshot");
        }
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement s = db.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM body_originals")) {
            check(rs.next() && rs.getInt(1) == 1, "new generation removes the previous baseline");
        }
        revived.phase = "EXPIRED";
        store.save(revived).get(5, TimeUnit.SECONDS);
        close(store);
        store = new CombatBodyStore(file);
        revived = store.open().get(5, TimeUnit.SECONDS).getFirst();
        check(
                revived.items == null && revived.phase.equals("EXPIRED"),
                "expired body restores vitals without loot blob");
        check(revived.originalItems.equals("new-baseline"),
                "expired body still verifies the original inventory after restart");
        revived.generation = UUID.randomUUID();
        revived.phase = "ACTIVE";
        revived.originalItems = null;
        byte[] legacy = "legacy-inventory".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        revived.items = Base64.getEncoder().encodeToString(legacy);
        revived.originalFingerprint = HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(legacy));
        store.save(revived).get(5, TimeUnit.SECONDS);
        close(store);
        store = new CombatBodyStore(file);
        revived = store.open().get(5, TimeUnit.SECONDS).getFirst();
        check(revived.items.equals(revived.originalItems),
                "legacy original snapshot becomes a semantic reconnect baseline");
        store.save(revived).get(5, TimeUnit.SECONDS);
        revived.phase = "EXPIRED";
        store.save(revived).get(5, TimeUnit.SECONDS);
        close(store);
        store = new CombatBodyStore(file);
        revived = store.open().get(5, TimeUnit.SECONDS).getFirst();
        check(revived.originalItems != null && revived.items == null,
                "migrated baseline survives expiry and restart");
        close(store);
        check(
                store.save(revived).isCompletedExceptionally(),
                "closed store rejects work without blocking");
        System.out.println("Combat body storage verification passed: " + checks + " assertions");
    }
}
