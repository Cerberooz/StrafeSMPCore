package cerberooz.cerberooz.strafeSMPCore.claimables;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Stores only redemption identity and state. Amounts and reward values remain on the items. */
final class ClaimJournal implements AutoCloseable {
    record Receipt(UUID serial, UUID owner, String state) {}

    private Connection db;
    private final ThreadPoolExecutor worker =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(128),
                    task -> {
                        Thread thread = new Thread(task, "Strafe-claimables");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new ThreadPoolExecutor.AbortPolicy()) {
                @Override
                protected void terminated() {
                    try {
                        if (db != null) db.close();
                    } catch (SQLException ignored) {
                    }
                }
            };

    CompletableFuture<Void> open(Path file) {
        return submit(
                () -> {
                    Files.createDirectories(file.getParent());
                    db = DriverManager.getConnection("jdbc:sqlite:" + file);
                    try (var statement = db.createStatement()) {
                        statement.execute("PRAGMA journal_mode=WAL");
                        statement.execute("PRAGMA synchronous=FULL");
                        statement.execute("PRAGMA busy_timeout=3000");
                        statement.execute(
                                "CREATE TABLE IF NOT EXISTS claims(serial TEXT PRIMARY KEY,owner"
                                    + " TEXT NOT NULL,state TEXT NOT NULL,updated_at INTEGER NOT"
                                    + " NULL)");
                        int version;
                        try (var result = statement.executeQuery("PRAGMA user_version")) {
                            version = result.next() ? result.getInt(1) : 0;
                        }
                        // Old REVIEW rows included timed-out, possibly still-running providers.
                        statement.executeUpdate(
                                "UPDATE claims SET state='UNKNOWN' WHERE state IN "
                                        + (version < 1
                                                ? "('RESERVED','RUNNING','REVIEW')"
                                                : "('RESERVED','RUNNING')"));
                        statement.execute("PRAGMA user_version=1");
                        // Waiting for a decision is proven to have no reward effects.
                        statement.executeUpdate("DELETE FROM claims WHERE state='CONFIRMING'");
                    }
                    return null;
                });
    }

    /** Durably fence all external effects before invoking any provider. */
    CompletableFuture<Void> start(UUID serial, UUID owner) {
        return submit(
                () -> {
                    try (var update =
                            db.prepareStatement(
                                    "UPDATE claims SET state='RUNNING',updated_at=? WHERE serial=?"
                                            + " AND owner=? AND state='RESERVED'")) {
                        update.setLong(1, System.currentTimeMillis());
                        update.setString(2, serial.toString());
                        update.setString(3, owner.toString());
                        if (update.executeUpdate() != 1)
                            throw new SQLException("Claim reservation changed");
                    }
                    return null;
                });
    }

    /** Null means this caller acquired the serial. An existing receipt prevents replay. */
    CompletableFuture<Receipt> reserve(UUID serial, UUID owner) {
        return submit(
                () -> {
                    try (var insert =
                            db.prepareStatement(
                                    "INSERT OR IGNORE INTO claims VALUES(?,?,'RESERVED',?)")) {
                        insert.setString(1, serial.toString());
                        insert.setString(2, owner.toString());
                        insert.setLong(3, System.currentTimeMillis());
                        if (insert.executeUpdate() == 1) return null;
                    }
                    Receipt existing = read(serial);
                    if (existing == null) throw new SQLException("Conflicting claim disappeared");
                    return existing;
                });
    }

    CompletableFuture<Void> complete(UUID serial, UUID owner, String state) {
        if (!state.equals("SPENT") && !state.equals("REVIEW") && !state.equals("UNKNOWN"))
            throw new IllegalArgumentException("Invalid receipt state");
        return submit(
                () -> {
                    try (var update =
                            db.prepareStatement(
                                    "UPDATE claims SET state=?,updated_at=? WHERE serial=? AND"
                                            + " owner=? AND state IN"
                                            + " ('RESERVED','RUNNING','UNKNOWN')")) {
                        update.setString(1, state);
                        update.setLong(2, System.currentTimeMillis());
                        update.setString(3, serial.toString());
                        update.setString(4, owner.toString());
                        if (update.executeUpdate() != 1)
                            throw new SQLException("Claim receipt changed unexpectedly");
                    }
                    return null;
                });
    }

    CompletableFuture<Void> release(UUID serial, UUID owner) {
        return release(serial, owner, false);
    }

    /** Only after the original provider confirms it made no reward mutation. */
    CompletableFuture<Void> releaseAfterNoEffect(UUID serial, UUID owner) {
        return release(serial, owner, true);
    }

    private CompletableFuture<Void> release(UUID serial, UUID owner, boolean confirmedNoEffect) {
        return submit(
                () -> {
                    try (var delete =
                            db.prepareStatement(
                                    "DELETE FROM claims WHERE serial=? AND owner=? AND state IN "
                                            + (confirmedNoEffect
                                                    ? "('RESERVED','RUNNING','UNKNOWN','CONFIRMING')"
                                                    : "('RESERVED','RUNNING')"))) {
                        delete.setString(1, serial.toString());
                        delete.setString(2, owner.toString());
                        delete.executeUpdate();
                    }
                    return null;
                });
    }

    CompletableFuture<Receipt> status(UUID serial) {
        return submit(() -> read(serial));
    }

    CompletableFuture<Void> conversion(UUID serial, UUID owner, boolean waiting) {
        return submit(() -> {
            try (var update = db.prepareStatement("UPDATE claims SET state=?,updated_at=? WHERE serial=? AND owner=? AND state=?")) {
                update.setString(1, waiting ? "CONFIRMING" : "RUNNING");
                update.setLong(2, System.currentTimeMillis());
                update.setString(3, serial.toString());
                update.setString(4, owner.toString());
                update.setString(5, waiting ? "RUNNING" : "CONFIRMING");
                if (update.executeUpdate() != 1) throw new SQLException("Conversion reservation changed");
            }
            return null;
        });
    }

    CompletableFuture<Boolean> resolve(UUID serial, boolean retry) {
        return submit(
                () -> {
                    String sql =
                            retry
                                    ? "DELETE FROM claims WHERE serial=? AND state='REVIEW'"
                                    : "UPDATE claims SET state='SPENT' WHERE serial=? AND"
                                            + " state IN ('REVIEW','UNKNOWN')";
                    try (var statement = db.prepareStatement(sql)) {
                        statement.setString(1, serial.toString());
                        return statement.executeUpdate() == 1;
                    }
                });
    }

    CompletableFuture<java.util.Set<UUID>> spent(java.util.Collection<UUID> serials) {
        java.util.List<UUID> bounded = serials.stream().distinct().limit(41).toList();
        return submit(
                () -> {
                    java.util.Set<UUID> result = new java.util.HashSet<>();
                    try (var query =
                            db.prepareStatement("SELECT state FROM claims WHERE serial=?")) {
                        for (UUID serial : bounded) {
                            query.setString(1, serial.toString());
                            try (var row = query.executeQuery()) {
                                if (row.next() && row.getString(1).equals("SPENT"))
                                    result.add(serial);
                            }
                        }
                    }
                    return java.util.Set.copyOf(result);
                });
    }

    static boolean rejected(Throwable error) {
        while (error != null) {
            if (error instanceof RejectedExecutionException) return true;
            error = error.getCause();
        }
        return false;
    }

    private Receipt read(UUID serial) throws SQLException {
        try (var query = db.prepareStatement("SELECT owner,state FROM claims WHERE serial=?")) {
            query.setString(1, serial.toString());
            try (var result = query.executeQuery()) {
                return result.next()
                        ? new Receipt(
                                serial, UUID.fromString(result.getString(1)), result.getString(2))
                        : null;
            }
        }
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
        // A locked file or a backed-up queue must not hold a player's inventory indefinitely.
        // The durable operation still runs: an uncertain response never authorizes a reward retry.
        return result.orTimeout(10, TimeUnit.SECONDS);
    }

    public void close() {
        worker.shutdown();
    }
}
