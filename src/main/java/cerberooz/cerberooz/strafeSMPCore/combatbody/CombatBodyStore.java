package cerberooz.cerberooz.strafeSMPCore.combatbody;

import com.google.gson.Gson;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Bounded SQLite worker. Gameplay events never wait for storage. */
final class CombatBodyStore implements AutoCloseable {
    private final Path path;
    private final Gson gson = new Gson();
    private Connection connection;
    // Accessed only by the worker. One entry per player with an outstanding inventory.
    private final Map<UUID, UUID> savedInventories = new HashMap<>();
    private final Map<UUID, UUID> savedOriginals = new HashMap<>();
    private final ThreadPoolExecutor worker =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(2048),
                    task -> {
                        Thread thread = new Thread(task, "Strafe-combat-bodies");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new ThreadPoolExecutor.AbortPolicy()) {
                @Override
                protected void terminated() {
                    try {
                        if (connection != null) connection.close();
                    } catch (SQLException ignored) {
                    }
                }
            };

    // Field names match the persisted CombatBodyRecord JSON. Inventories are stored separately.
    private record Checkpoint(
            UUID player, UUID generation, UUID world, UUID match, UUID enemy,
            String name, String phase, String originalFingerprint, String gear, String texture, String signature,
            double x, double y, double z, double health, double maxHealth, double absorption,
            float yaw, float pitch, int heldSlot, int experience, int fireTicks,
            long expiresAt, long fullTagMillis, long savedAt, List<CombatBodyRecord.Effect> effects) {
        Checkpoint(CombatBodyRecord record) {
            this(record.player, record.generation, record.world, record.match, record.enemy,
                    record.name, record.phase, record.originalFingerprint, record.gear, record.texture, record.signature,
                    record.x, record.y, record.z, record.health, record.maxHealth, record.absorption,
                    record.yaw, record.pitch, record.heldSlot, record.experience, record.fireTicks,
                    record.expiresAt, record.fullTagMillis, record.savedAt, List.copyOf(record.effects));
        }
    }

    private record Write(Checkpoint checkpoint, String inventory, String original) {
        UUID player() { return checkpoint.player(); }
        UUID generation() { return checkpoint.generation(); }
        String phase() { return checkpoint.phase(); }

        boolean complete() {
            return phase().equals("COMPLETE");
        }

        boolean stripInventory() {
            return complete() || phase().equals("EXPIRED");
        }
    }

    CombatBodyStore(Path path) {
        this.path = path;
    }

    CompletableFuture<List<CombatBodyRecord>> open() {
        return submit(
                () -> {
                    Files.createDirectories(path.getParent());
                    connection = DriverManager.getConnection("jdbc:sqlite:" + path);
                    try (var statement = connection.createStatement()) {
                        statement.execute("PRAGMA journal_mode=WAL");
                        statement.execute("PRAGMA synchronous=FULL");
                        statement.execute("PRAGMA busy_timeout=3000");
                        statement.execute(
                                "CREATE TABLE IF NOT EXISTS body_inventories(generation TEXT"
                                    + " PRIMARY KEY,items TEXT NOT NULL)");
                        statement.execute(
                                "CREATE TABLE IF NOT EXISTS body_originals(generation TEXT"
                                    + " PRIMARY KEY,items TEXT NOT NULL)");
                        statement.execute(
                                "CREATE TABLE IF NOT EXISTS bodies(player TEXT PRIMARY"
                                    + " KEY,generation TEXT NOT NULL,phase TEXT NOT NULL,payload"
                                    + " TEXT NOT NULL)");
                    }
                    List<CombatBodyRecord> result = new ArrayList<>();
                    try (var statement = connection.createStatement();
                            var rows =
                                    statement.executeQuery(
                                            "SELECT b.payload,i.items,o.items FROM bodies b LEFT JOIN"
                                                + " body_inventories i ON i.generation=b.generation"
                                                + " LEFT JOIN body_originals o ON o.generation=b.generation"
                                                + " WHERE b.phase<>'COMPLETE'")) {
                        while (rows.next()) {
                            CombatBodyRecord record =
                                    gson.fromJson(rows.getString(1), CombatBodyRecord.class);
                            String items = rows.getString(2);
                            record.originalItems = rows.getString(3);
                            if (record.originalItems != null)
                                savedOriginals.put(record.player, record.generation);
                            else if (items != null && record.originalFingerprint != null) {
                                byte[] originalBytes = Base64.getDecoder().decode(items);
                                String hash = HexFormat.of().formatHex(
                                        MessageDigest.getInstance("SHA-256").digest(originalBytes));
                                if (record.originalFingerprint.equals(hash)) record.originalItems = items;
                            }
                            if (items != null)
                                savedInventories.put(record.player, record.generation);
                            if (record.phase.equals("ACTIVE")
                                    || record.phase.equals("DROP_STARTED")
                                    || record.phase.equals("REVIEW")) record.items = items;
                            result.add(record);
                        }
                    }
                    return result;
                });
    }

    CompletableFuture<Void> save(CombatBodyRecord record) {
        return saveAll(List.of(record));
    }

    CompletableFuture<Void> saveAll(Collection<CombatBodyRecord> records) {
        List<Write> writes = new ArrayList<>(records.size());
        for (CombatBodyRecord record : records) {
            writes.add(new Write(new Checkpoint(record), record.items, record.originalItems));
        }
        return submit(
                () -> {
                    connection.setAutoCommit(false);
                    try (var inventory =
                                    connection.prepareStatement(
                                            "INSERT INTO body_inventories(generation,items)"
                                                + " VALUES(?,?) ON CONFLICT(generation) DO UPDATE"
                                                + " SET items=excluded.items");
                            var deleteInventory =
                                    connection.prepareStatement(
                                            "DELETE FROM body_inventories WHERE generation=?");
                            var original =
                                    connection.prepareStatement(
                                            "INSERT INTO body_originals(generation,items) VALUES(?,?)");
                            var deleteOriginal =
                                    connection.prepareStatement(
                                            "DELETE FROM body_originals WHERE generation=?");
                            var state =
                                    connection.prepareStatement(
                                            "INSERT INTO bodies(player,generation,phase,payload)"
                                                + " VALUES(?,?,?,?) ON CONFLICT(player) DO UPDATE"
                                                + " SET generation=excluded.generation,phase=excluded.phase,payload=excluded.payload");
                            var deleteState =
                                    connection.prepareStatement(
                                            "DELETE FROM bodies WHERE player=? AND generation=?")) {
                        for (Write write : writes) {
                            UUID priorOriginal = savedOriginals.get(write.player());
                            boolean sameOriginal = write.generation().equals(priorOriginal);
                            if (priorOriginal != null && (!sameOriginal || write.complete())) {
                                deleteOriginal.setString(1, priorOriginal.toString());
                                deleteOriginal.executeUpdate();
                            }
                            if (!write.complete() && write.original() != null && !sameOriginal) {
                                original.setString(1, write.generation().toString());
                                original.setString(2, write.original());
                                original.executeUpdate();
                            }
                            UUID prior = savedInventories.get(write.player());
                            boolean sameGeneration = write.generation().equals(prior);
                            if (prior != null && (!sameGeneration || write.stripInventory())) {
                                deleteInventory.setString(1, prior.toString());
                                deleteInventory.executeUpdate();
                            }
                            if (!write.stripInventory()
                                    && write.inventory() != null
                                    && (!sameGeneration || write.phase().equals("DROP_STARTED"))) {
                                inventory.setString(1, write.generation().toString());
                                inventory.setString(2, write.inventory());
                                inventory.executeUpdate();
                            }
                            if (write.complete()) {
                                deleteState.setString(1, write.player().toString());
                                deleteState.setString(2, write.generation().toString());
                                deleteState.executeUpdate();
                            } else {
                                state.setString(1, write.player().toString());
                                state.setString(2, write.generation().toString());
                                state.setString(3, write.phase());
                                state.setString(4, gson.toJson(write.checkpoint()));
                                state.executeUpdate();
                            }
                        }
                        connection.commit();
                        for (Write write : writes) {
                            if (write.complete()) savedOriginals.remove(write.player());
                            else if (write.original() != null)
                                savedOriginals.put(write.player(), write.generation());
                            if (write.stripInventory()) savedInventories.remove(write.player());
                            else if (write.inventory() != null)
                                savedInventories.put(write.player(), write.generation());
                        }
                    } catch (Exception error) {
                        connection.rollback();
                        throw error;
                    } finally {
                        connection.setAutoCommit(true);
                    }
                    return null;
                });
    }

    private <T> CompletableFuture<T> submit(Callable<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            worker.execute(
                    () -> {
                        try {
                            result.complete(action.call());
                        } catch (Throwable error) {
                            result.completeExceptionally(error);
                        }
                    });
        } catch (RejectedExecutionException full) {
            result.completeExceptionally(full);
        }
        return result;
    }

    boolean hasCapacity() {
        return !worker.isShutdown() && worker.getQueue().remainingCapacity() > 16;
    }

    public void close() {
        worker.shutdown();
    }
}
