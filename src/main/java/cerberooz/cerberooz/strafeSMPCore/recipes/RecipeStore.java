package cerberooz.cerberooz.strafeSMPCore.recipes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Dedicated SQLite/MySQL connection. Only immutable strings cross into its bounded worker. */
public final class RecipeStore implements AutoCloseable {
    public record Row(String id, String payload, long version) {}
    public record Snapshot(List<Row> rows, List<String> disabledVanilla) {}
    public static final int MAX_RECIPES = 1000;
    public static final int MAX_PAYLOAD = 262144;
    public static final int MAX_TOTAL_PAYLOAD = 33554432;
    private final Path path;
    private final String jdbcUrl, username, password;
    private final boolean mysql;
    private final java.util.function.Supplier<java.io.InputStream> bundledDatabase;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(256), runnable -> {
            Thread thread = new Thread(runnable, "Strafe-Recipes-Database");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    private Connection connection;

    public RecipeStore(Path path) {
        this.path = path; mysql = false; jdbcUrl = null; username = null; password = null;
        bundledDatabase = null;
    }

    public RecipeStore(Path folder, org.bukkit.configuration.ConfigurationSection config) {
        this(folder, config, null);
    }

    public RecipeStore(Path folder, org.bukkit.configuration.ConfigurationSection config,
            java.util.function.Supplier<java.io.InputStream> bundledDatabase) {
        this.bundledDatabase = bundledDatabase;
        String type = config == null ? "sqlite" : config.getString("type", "sqlite").toLowerCase(java.util.Locale.ROOT);
        mysql = type.equals("mysql");
        if (!mysql && !type.equals("sqlite")) throw new IllegalArgumentException("recipe-db.type must be sqlite or mysql");
        path = folder.resolve(config == null ? "recipes.db" : config.getString("sqlite-file", "recipes.db")).toAbsolutePath().normalize();
        if (!mysql) { jdbcUrl = null; username = null; password = null; return; }
        String host = config.getString("mysql.host", "127.0.0.1");
        String schema = config.getString("mysql.database", "strafe_recipes");
        int port = config.getInt("mysql.port", 3306);
        if (!host.matches("[A-Za-z0-9.\\[\\]:_-]+") || !schema.matches("[A-Za-z0-9_-]+") || port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid recipe-db MySQL address or database name");
        boolean loopback = java.util.Set.of("127.0.0.1", "localhost", "::1", "[::1]").contains(host.toLowerCase(java.util.Locale.ROOT));
        String ssl = config.getString("mysql.ssl-mode", "auto").toUpperCase(java.util.Locale.ROOT);
        if (ssl.equals("AUTO")) ssl = loopback ? "DISABLED" : "VERIFY_IDENTITY";
        if (!(ssl.equals("VERIFY_IDENTITY") || ssl.equals("DISABLED") && loopback))
            throw new IllegalArgumentException("recipe-db.mysql.ssl-mode must be auto or VERIFY_IDENTITY; DISABLED is only allowed on loopback");
        jdbcUrl = "jdbc:mysql://" + host + ":" + port + "/" + schema
                + "?sslMode=" + ssl + "&serverTimezone=UTC&characterEncoding=utf8&connectTimeout=5000&socketTimeout=15000";
        username = config.getString("mysql.username", "root"); password = config.getString("mysql.password", "");
    }

    public boolean usesLocalFile(Path file) { return !mysql && path.toAbsolutePath().normalize().equals(file.toAbsolutePath().normalize()); }

    public CompletableFuture<List<Row>> load() {
        return snapshot().thenApply(Snapshot::rows);
    }

    public CompletableFuture<Snapshot> snapshot() {
        return snapshot(false);
    }

    public CompletableFuture<Snapshot> existingSnapshot() { return snapshot(true); }

    private CompletableFuture<Snapshot> snapshot(boolean requireExisting) {
        return submit(() -> {
            if (requireExisting && !Files.isRegularFile(path)) throw new IllegalStateException("No local recipes.db exists to export");
            if (connection != null && (connection.isClosed() || !connection.isValid(2))) {
                connection.close(); connection = null;
            }
            if (connection == null) {
                if (!mysql) {
                    Files.createDirectories(path.getParent());
                    copyBundledDatabase();
                }
                connection = mysql ? DriverManager.getConnection(jdbcUrl, username, password)
                        : DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
                try (Statement statement = connection.createStatement()) {
                    if (mysql) {
                        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                        statement.execute("CREATE TABLE IF NOT EXISTS recipes (id VARCHAR(64) PRIMARY KEY, payload MEDIUMTEXT NOT NULL, version BIGINT NOT NULL, updated_at BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin");
                        statement.execute("CREATE TABLE IF NOT EXISTS disabled_vanilla (recipe_key VARCHAR(210) PRIMARY KEY) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin");
                        statement.execute("CREATE TABLE IF NOT EXISTS recipe_revision (singleton INTEGER PRIMARY KEY, revision BIGINT NOT NULL) ENGINE=InnoDB");
                        statement.execute("INSERT IGNORE INTO recipe_revision(singleton,revision) VALUES(1,0)");
                        try (ResultSet engines = statement.executeQuery("SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('recipes','disabled_vanilla','recipe_revision')")) {
                            while (engines.next()) if (!"InnoDB".equalsIgnoreCase(engines.getString(1))) throw new SQLException("Recipe tables must use InnoDB");
                        }
                    } else {
                    statement.execute("PRAGMA busy_timeout=5000");
                    statement.execute("PRAGMA journal_mode=WAL");
                    statement.execute("PRAGMA synchronous=FULL");
                    try (ResultSet version = statement.executeQuery("PRAGMA user_version")) {
                        if (version.next() && version.getInt(1) > 1) throw new SQLException("Recipes database schema is newer than this plugin");
                    }
                    statement.execute("CREATE TABLE IF NOT EXISTS recipes (id TEXT PRIMARY KEY, payload TEXT NOT NULL, version INTEGER NOT NULL CHECK(version > 0), updated_at INTEGER NOT NULL)");
                    statement.execute("CREATE TABLE IF NOT EXISTS disabled_vanilla (recipe_key TEXT PRIMARY KEY)");
                    statement.execute("CREATE TABLE IF NOT EXISTS recipe_revision (singleton INTEGER PRIMARY KEY CHECK(singleton=1), revision INTEGER NOT NULL)");
                    statement.execute("INSERT OR IGNORE INTO recipe_revision(singleton,revision) VALUES(1,0)");
                    statement.execute("PRAGMA user_version=1");
                    }
                } catch (Exception initializationFailure) {
                    try { connection.close(); } catch (SQLException closeFailure) { initializationFailure.addSuppressed(closeFailure); }
                    connection = null;
                    throw initializationFailure;
                }
            }
            connection.setAutoCommit(false);
            try {
                List<Row> rows = readRows();
                List<String> disabled = readDisabled();
                connection.commit();
                return new Snapshot(rows, disabled);
            } catch (Exception error) { rollback(error); throw error; }
            finally { connection.setAutoCommit(true); }
        });
    }

    /** Runs on the database worker before SQLite opens the destination. */
    private void copyBundledDatabase() throws java.io.IOException {
        if (bundledDatabase == null || Files.exists(path)) return;
        try (java.io.InputStream input = bundledDatabase.get()) {
            if (input == null) return; // A bundled starter database is optional.
            Path temporary = Files.createTempFile(path.getParent(), "recipes-starter-", ".tmp");
            try {
                Files.copy(input, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                try {
                    // No replacement: an existing server database always takes precedence.
                    Files.move(temporary, path);
                } catch (java.nio.file.FileAlreadyExistsException existing) {
                    // Another initializer installed the database while the resource was copied.
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    private List<Row> readRows() throws SQLException {
            List<Row> rows = new ArrayList<>();
            long totalPayload = 0;
            try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT id,payload,version FROM recipes ORDER BY id")) {
                while (result.next()) {
                    if (rows.size() >= MAX_RECIPES) throw new SQLException("Recipes database exceeds supported recipe count");
                    String payload = result.getString(2);
                    if (payload == null || payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_PAYLOAD) throw new SQLException("Oversized recipe " + result.getString(1));
                    totalPayload += payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                    if (totalPayload > MAX_TOTAL_PAYLOAD) throw new SQLException("Recipes database exceeds the serialized data limit");
                    rows.add(new Row(result.getString(1), payload, result.getLong(3)));
                }
            }
            return List.copyOf(rows);
    }

    public CompletableFuture<Long> save(String id, String payload, long expectedVersion) {
        int payloadBytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (payloadBytes > MAX_PAYLOAD) return CompletableFuture.failedFuture(new IllegalArgumentException("Recipe data is too large"));
        return submit(() -> {
            requireConnected();
            connection.setAutoCommit(false);
            try {
            long next = nextRevision(); // Locks the shared revision before quota checks and writes.
            try (PreparedStatement size = connection.prepareStatement("SELECT COALESCE(SUM("
                    + (mysql ? "OCTET_LENGTH(payload)" : "length(CAST(payload AS BLOB))") + "),0) FROM recipes WHERE id <> ?")) {
                size.setString(1,id);
                try (ResultSet result = size.executeQuery()) {
                    if (result.next() && result.getLong(1) + payloadBytes > MAX_TOTAL_PAYLOAD) throw new IllegalArgumentException("Recipes database data limit reached");
                }
            }
            if (expectedVersion == 0) {
                try (Statement statement = connection.createStatement(); ResultSet count = statement.executeQuery("SELECT COUNT(*) FROM recipes")) {
                    if (count.next() && count.getInt(1) >= MAX_RECIPES) throw new IllegalArgumentException("Recipe limit reached");
                }
                try (PreparedStatement statement = connection.prepareStatement("INSERT INTO recipes(id,payload,version,updated_at) VALUES(?,?,?,?)")) {
                    statement.setString(1,id); statement.setString(2,payload); statement.setLong(3,next); statement.setLong(4,System.currentTimeMillis());
                    if (statement.executeUpdate() != 1) throw conflict();
                }
            } else {
                try (PreparedStatement statement = connection.prepareStatement("UPDATE recipes SET payload=?,version=?,updated_at=? WHERE id=? AND version=?")) {
                    statement.setString(1,payload); statement.setLong(2,next); statement.setLong(3,System.currentTimeMillis()); statement.setString(4,id); statement.setLong(5,expectedVersion);
                    if (statement.executeUpdate() != 1) throw conflict();
                }
            }
            connection.commit(); return next;
            } catch (Exception error) { rollback(error); throw error; }
            finally { connection.setAutoCommit(true); }
        });
    }

    public CompletableFuture<Void> delete(String id, long expectedVersion) {
        return submit(() -> {
            requireConnected();
            connection.setAutoCommit(false);
            try {
            nextRevision();
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM recipes WHERE id=? AND version=?")) {
                statement.setString(1,id); statement.setLong(2,expectedVersion);
                if (statement.executeUpdate() != 1) throw conflict();
            }
            connection.commit(); return null;
            } catch (Exception error) { rollback(error); throw error; }
            finally { connection.setAutoCommit(true); }
        });
    }

    public CompletableFuture<List<String>> disabledVanilla() {
        return submit(() -> {
            requireConnected(); return readDisabled();
        });
    }
    private List<String> readDisabled() throws SQLException {
            List<String> keys = new ArrayList<>();
            try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT recipe_key FROM disabled_vanilla ORDER BY recipe_key")) {
                while (rows.next()) {
                    if (keys.size() >= 10000) throw new SQLException("Too many disabled vanilla recipes");
                    String key = rows.getString(1);
                    if (key == null || !key.matches("minecraft:[a-z0-9_./-]{1,200}")) throw new SQLException("Invalid disabled vanilla recipe key");
                    keys.add(key);
                }
            }
            return List.copyOf(keys);
    }
    public CompletableFuture<Void> setVanillaDisabled(String key,boolean disabled) {
        if (!key.matches("minecraft:[a-z0-9_./-]{1,200}")) return CompletableFuture.failedFuture(new IllegalArgumentException("Expected a minecraft:recipe_key"));
        return submit(() -> {
            requireConnected();
            connection.setAutoCommit(false);
            try {
            nextRevision();
            if (disabled) {
                try (PreparedStatement limit = connection.prepareStatement(
                        "SELECT COUNT(*) FROM disabled_vanilla WHERE recipe_key<>?")) {
                    limit.setString(1,key);
                    try (ResultSet count = limit.executeQuery()) {
                        if (count.next() && count.getInt(1) >= 10000)
                            throw new IllegalArgumentException("Disabled vanilla recipe limit reached");
                    }
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(disabled ? (mysql ? "INSERT IGNORE INTO disabled_vanilla(recipe_key) VALUES(?)" : "INSERT OR IGNORE INTO disabled_vanilla(recipe_key) VALUES(?)") : "DELETE FROM disabled_vanilla WHERE recipe_key=?")) {
                statement.setString(1,key); statement.executeUpdate();
            }
            connection.commit(); return null;
            } catch (Exception error) { rollback(error); throw error; }
            finally { connection.setAutoCommit(true); }
        });
    }

    private long nextRevision() throws SQLException {
        try (Statement sequence = connection.createStatement()) {
            sequence.executeUpdate("UPDATE recipe_revision SET revision = " + (mysql ? "GREATEST" : "MAX")
                    + "(revision, (SELECT COALESCE(MAX(version),0) FROM recipes)) + 1 WHERE singleton=1");
            try (ResultSet result = sequence.executeQuery("SELECT revision FROM recipe_revision WHERE singleton=1")) {
                if (!result.next()) throw new SQLException("Recipe revision is missing");
                return result.getLong(1);
            }
        }
    }

    /** Initial migration only: never merge or overwrite an existing destination. */
    public CompletableFuture<Void> seed(Snapshot source) {
        return submit(() -> {
            requireConnected();
            if (source.rows().size() > MAX_RECIPES || source.disabledVanilla().size() > 10000)
                throw new IllegalArgumentException("Recipe snapshot exceeds supported limits");
            long bytes = 0;
            for (Row row : source.rows()) {
                int size = row.payload().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                bytes += size;
                if (size > MAX_PAYLOAD || bytes > MAX_TOTAL_PAYLOAD) throw new IllegalArgumentException("Recipe snapshot exceeds data limits");
            }
            connection.setAutoCommit(false);
            try {
                long revision = nextRevision();
                try (Statement statement = connection.createStatement(); ResultSet count = statement.executeQuery(
                        "SELECT (SELECT COUNT(*) FROM recipes) + (SELECT COUNT(*) FROM disabled_vanilla)")) {
                    if (!count.next() || count.getLong(1) != 0 || revision != 1)
                        throw new IllegalStateException("Export requires a new, empty recipe database; existing data was not changed");
                }
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO recipes(id,payload,version,updated_at) VALUES(?,?,?,?)")) {
                    for (Row row : source.rows()) {
                        insert.setString(1,row.id()); insert.setString(2,row.payload()); insert.setLong(3,revision++);
                        insert.setLong(4,System.currentTimeMillis()); insert.addBatch();
                    }
                    insert.executeBatch();
                }
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO disabled_vanilla(recipe_key) VALUES(?)")) {
                    for (String key : source.disabledVanilla()) { insert.setString(1,key); insert.addBatch(); }
                    insert.executeBatch();
                }
                try (PreparedStatement update = connection.prepareStatement("UPDATE recipe_revision SET revision=? WHERE singleton=1")) {
                    update.setLong(1,revision); update.executeUpdate();
                }
                connection.commit(); return null;
            } catch (Exception error) { rollback(error); throw error; }
            finally { connection.setAutoCommit(true); }
        });
    }

    private void rollback(Exception error) {
        try { connection.rollback(); } catch (SQLException failure) { error.addSuppressed(failure); }
    }

    private IllegalStateException conflict() { return new IllegalStateException("This recipe was changed or deleted by another editor. Reopen it before saving."); }
    private void requireConnected() throws SQLException { if (connection == null || connection.isClosed()) throw new SQLException("Recipes database is not loaded"); }
    private <T> CompletableFuture<T> submit(Callable<T> action) {
        CompletableFuture<T> future = new CompletableFuture<>();
        if (closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("Recipes database is closing"));
        try { worker.execute(() -> { try { future.complete(action.call()); } catch (Throwable error) { future.completeExceptionally(error); } }); }
        catch (RejectedExecutionException error) { future.completeExceptionally(new IllegalStateException("Recipes database is busy; try again shortly", error)); }
        return future;
    }

    @Override public void close() {
        if (!closed.compareAndSet(false,true)) return;
        // Drain already accepted writes without blocking the Minecraft thread.
        worker.shutdown();
        Thread closer = new Thread(() -> {
            try {
                if (!worker.awaitTermination(30,TimeUnit.SECONDS)) {
                    worker.shutdownNow();
                    worker.awaitTermination(5,TimeUnit.SECONDS);
                }
                if (connection != null) connection.close();
            } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            catch (SQLException ignored) { }
        }, "Strafe-Recipes-Close");
        closer.setDaemon(true); closer.start();
    }
}
