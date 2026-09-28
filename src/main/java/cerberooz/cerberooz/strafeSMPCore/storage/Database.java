package cerberooz.cerberooz.strafeSMPCore.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.logging.Level;

public final class Database implements AutoCloseable {
    private final JavaPlugin plugin;
    private final YamlConfiguration config;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "StrafeSMPCore-Database");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService exportExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "StrafeSMPCore-Supabase-Export");
        thread.setDaemon(true);
        return thread;
    });
    private final java.util.concurrent.atomic.AtomicBoolean exportRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private HikariDataSource dataSource;

    public Database(JavaPlugin plugin) {
        this.plugin = plugin;
        this.config = YamlConfiguration.loadConfiguration(new File(plugin.getDataFolder(), "database.yml"));
    }

    public void connect() throws Exception {
        String type = config.getString("storage.type", "sqlite").toLowerCase();
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("StrafeSMPCore-Database");
        hikari.setMaximumPoolSize(Math.max(2, config.getInt("storage.mysql.pool-size", 10)));
        hikari.setMinimumIdle(type.equals("sqlite") ? 1 : 2);
        hikari.setConnectionTimeout(10000);
        hikari.setValidationTimeout(5000);
        if (type.equals("sqlite")) {
            File file = new File(plugin.getDataFolder(), config.getString("storage.sqlite-file", "data.db"));
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IllegalStateException("Could not create database directory");
            hikari.setJdbcUrl("jdbc:sqlite:" + file.getAbsolutePath());
            hikari.setDriverClassName("org.sqlite.JDBC");
            hikari.setMaximumPoolSize(1);
            hikari.addDataSourceProperty("foreign_keys", "true");
            hikari.addDataSourceProperty("busy_timeout", "5000");
        } else if (type.equals("mysql")) {
            String host = config.getString("storage.mysql.host", "127.0.0.1");
            int port = config.getInt("storage.mysql.port", 3306);
            String schema = config.getString("storage.mysql.database", "strafesmp");
            hikari.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + schema + "?useSSL=" + config.getBoolean("storage.mysql.use-ssl", false) + "&serverTimezone=UTC&characterEncoding=utf8");
            hikari.setUsername(config.getString("storage.mysql.username", "root"));
            hikari.setPassword(config.getString("storage.mysql.password", ""));
            hikari.setDriverClassName("com.mysql.cj.jdbc.Driver");
        } else {
            throw new IllegalArgumentException("database.yml storage.type must be sqlite or mysql");
        }
        dataSource = new HikariDataSource(hikari);
        initializeSchema(type);
    }

    private void initializeSchema(String type) throws Exception {
        String[] schema = {
            "CREATE TABLE IF NOT EXISTS teams (id VARCHAR(36) PRIMARY KEY, name VARCHAR(255) NOT NULL UNIQUE, prefix VARCHAR(64) NOT NULL, owner_uuid VARCHAR(36) NOT NULL, points INTEGER NOT NULL DEFAULT 1000, wins INTEGER NOT NULL DEFAULT 0, losses INTEGER NOT NULL DEFAULT 0, pvp_enabled BOOLEAN NOT NULL DEFAULT FALSE, home_world VARCHAR(36), home_x DOUBLE, home_y DOUBLE, home_z DOUBLE, home_yaw FLOAT, home_pitch FLOAT, created_at BIGINT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS team_members (player_uuid VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, role VARCHAR(16) NOT NULL, joined_at BIGINT NOT NULL, FOREIGN KEY(team_id) REFERENCES teams(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS team_warps (team_id VARCHAR(36) NOT NULL, name VARCHAR(32) NOT NULL, world_uuid VARCHAR(36) NOT NULL, x DOUBLE NOT NULL, y DOUBLE NOT NULL, z DOUBLE NOT NULL, yaw FLOAT NOT NULL, pitch FLOAT NOT NULL, PRIMARY KEY(team_id, name), FOREIGN KEY(team_id) REFERENCES teams(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS team_storage (team_id VARCHAR(36) PRIMARY KEY, contents MEDIUMTEXT NOT NULL, FOREIGN KEY(team_id) REFERENCES teams(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS team_battles (id VARCHAR(36) PRIMARY KEY, ranked BOOLEAN NOT NULL, team_a VARCHAR(36) NOT NULL, team_b VARCHAR(36) NOT NULL, winner_team VARCHAR(36), started_at BIGINT NOT NULL, ended_at BIGINT NOT NULL, duration_seconds INTEGER NOT NULL, battle_size INTEGER NOT NULL, points_a INTEGER NOT NULL DEFAULT 0, points_b INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS arena_history (id VARCHAR(36) PRIMARY KEY, world_uuid VARCHAR(36) NOT NULL, x DOUBLE NOT NULL, z DOUBLE NOT NULL, used_at BIGINT NOT NULL, min_chunk_x INTEGER, max_chunk_x INTEGER, min_chunk_z INTEGER, max_chunk_z INTEGER)",
            "CREATE TABLE IF NOT EXISTS player_points (player_uuid VARCHAR(36) PRIMARY KEY, points INTEGER NOT NULL DEFAULT 1000, wins INTEGER NOT NULL DEFAULT 0, losses INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS solo_battles (id VARCHAR(36) PRIMARY KEY, player_a VARCHAR(36) NOT NULL, player_b VARCHAR(36) NOT NULL, winner_uuid VARCHAR(36), started_at BIGINT NOT NULL, ended_at BIGINT NOT NULL, duration_seconds INTEGER NOT NULL, points_a INTEGER NOT NULL DEFAULT 0, points_b INTEGER NOT NULL DEFAULT 0, ranked BOOLEAN NOT NULL DEFAULT TRUE)"
        };
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String sql : schema) statement.execute(sql);
            if (type.equals("mysql")) {
                widenTeamColumn(connection, statement, "name", 255);
                widenTeamColumn(connection, statement, "prefix", 64);
            }
            try (ResultSet ignored = statement.executeQuery("SELECT ranked FROM solo_battles LIMIT 0")) {
                // The column is present in newly-created databases.
            } catch (java.sql.SQLException missingColumn) {
                statement.execute("ALTER TABLE solo_battles ADD COLUMN ranked BOOLEAN NOT NULL DEFAULT TRUE");
            }
            for (String column : new String[]{"min_chunk_x", "max_chunk_x", "min_chunk_z", "max_chunk_z"}) {
                try (ResultSet ignored = statement.executeQuery("SELECT " + column + " FROM arena_history LIMIT 0")) {
                    // Existing databases are upgraded without changing historic coordinates.
                } catch (java.sql.SQLException missingColumn) {
                    statement.execute("ALTER TABLE arena_history ADD COLUMN " + column + " INTEGER");
                }
            }
            boolean arenaWorldIndexExists = false;
            try (ResultSet indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), null, "arena_history", false, false)) {
                while (indexes.next()) {
                    if ("idx_arena_history_world".equalsIgnoreCase(indexes.getString("INDEX_NAME"))) {
                        arenaWorldIndexExists = true;
                        break;
                    }
                }
            }
            if (!arenaWorldIndexExists) statement.execute("CREATE INDEX idx_arena_history_world ON arena_history(world_uuid)");
        }
    }

    private static void widenTeamColumn(Connection connection, Statement statement, String column, int requiredLength) throws Exception {
        int currentLength;
        try (ResultSet metadata = connection.getMetaData().getColumns(connection.getCatalog(), null, "teams", column)) {
            if (!metadata.next()) throw new IllegalStateException("Missing teams." + column + " column");
            currentLength = metadata.getInt("COLUMN_SIZE");
        }
        if (currentLength < requiredLength) statement.execute("ALTER TABLE teams MODIFY COLUMN " + column + " VARCHAR(" + requiredLength + ") NOT NULL");
    }

    public <T> CompletableFuture<T> submit(SqlTask<T> task) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection connection = dataSource.getConnection()) {
                return task.run(connection);
            } catch (Exception exception) {
                plugin.getLogger().log(Level.SEVERE, "Database operation failed", exception);
                throw new RuntimeException(exception);
            }
        }, executor);
    }

    public CompletableFuture<SupabaseExporter.ExportSummary> exportToSupabase(String kind) {
        if (!config.getBoolean("supabase.enabled", false)) return CompletableFuture.failedFuture(new IllegalStateException("Supabase export is disabled in database.yml"));
        if (!exportRunning.compareAndSet(false, true)) return CompletableFuture.failedFuture(new IllegalStateException("A Supabase export is already in progress"));
        return CompletableFuture.supplyAsync(() -> {
            try {
                SupabaseExporter.Snapshot snapshot = submit(connection -> {
                    connection.setAutoCommit(false);
                    try {
                        SupabaseExporter.Snapshot result = SupabaseExporter.snapshot(connection, kind);
                        connection.rollback();
                        return result;
                    } catch (Exception error) {
                        try { connection.rollback(); } catch (Exception rollbackError) { error.addSuppressed(rollbackError); }
                        throw error;
                    }
                }).get();
                return SupabaseExporter.upload(snapshot, config);
            } catch (Exception error) {
                Throwable cause = error instanceof java.util.concurrent.ExecutionException && error.getCause() != null ? error.getCause() : error;
                throw new RuntimeException(cause);
            }
        }, exportExecutor).whenComplete((result, error) -> exportRunning.set(false));
    }

    @FunctionalInterface
    public interface SqlTask<T> {
        T run(Connection connection) throws Exception;
    }

    @Override
    public void close() {
        exportExecutor.shutdown();
        try {
            if (!exportExecutor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) exportExecutor.shutdownNow();
        } catch (InterruptedException exception) {
            exportExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                executor.shutdownNow();
                executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException exception) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        if (dataSource != null) dataSource.close();
    }
}
