package cerberooz.cerberooz.strafeSMPCore.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

public final class Database implements AutoCloseable {
    private static final int DB_QUEUE_CAPACITY = 1024;
    private final JavaPlugin plugin;
    private final YamlConfiguration config;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(DB_QUEUE_CAPACITY), r -> {
        Thread thread = new Thread(r, "StrafeSMPCore-Database");
        thread.setDaemon(true);
        return thread;
    }, new ThreadPoolExecutor.AbortPolicy());
    private final AtomicLong lastQueueFullWarningAt = new AtomicLong();
    private final PointsStore points;
    private HikariDataSource dataSource;

    public Database(JavaPlugin plugin) {
        this.plugin = plugin;
        File databaseConfig = new File(plugin.getDataFolder(), "database.yml");
        this.config = YamlConfiguration.loadConfiguration(databaseConfig);
        if (config.contains("supabase")) {
            config.set("supabase", null);
            try { config.save(databaseConfig); }
            catch (java.io.IOException error) {
                plugin.getLogger().warning("The unused legacy Supabase export settings could not be removed from database.yml: " + error.getMessage());
            }
        }
        this.points = new PointsStore(plugin, this, config);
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
            String sslMode = mysqlSslMode(host);
            hikari.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + schema + "?sslMode=" + sslMode
                + "&serverTimezone=UTC&characterEncoding=utf8&connectTimeout=5000&socketTimeout=30000");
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
            "CREATE TABLE IF NOT EXISTS team_allies (team_a VARCHAR(36) NOT NULL, team_b VARCHAR(36) NOT NULL, created_at BIGINT NOT NULL, PRIMARY KEY(team_a,team_b), FOREIGN KEY(team_a) REFERENCES teams(id) ON DELETE CASCADE, FOREIGN KEY(team_b) REFERENCES teams(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS team_warps (team_id VARCHAR(36) NOT NULL, name VARCHAR(32) NOT NULL, world_uuid VARCHAR(36) NOT NULL, x DOUBLE NOT NULL, y DOUBLE NOT NULL, z DOUBLE NOT NULL, yaw FLOAT NOT NULL, pitch FLOAT NOT NULL, PRIMARY KEY(team_id, name), FOREIGN KEY(team_id) REFERENCES teams(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS team_storage (team_id VARCHAR(36) PRIMARY KEY, contents MEDIUMTEXT NOT NULL, FOREIGN KEY(team_id) REFERENCES teams(id) ON DELETE CASCADE)",
            "CREATE TABLE IF NOT EXISTS team_battles (id VARCHAR(36) PRIMARY KEY, ranked BOOLEAN NOT NULL, team_a VARCHAR(36) NOT NULL, team_b VARCHAR(36) NOT NULL, winner_team VARCHAR(36), started_at BIGINT NOT NULL, ended_at BIGINT NOT NULL, duration_seconds INTEGER NOT NULL, battle_size INTEGER NOT NULL, points_a INTEGER NOT NULL DEFAULT 0, points_b INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS arena_history (id VARCHAR(36) PRIMARY KEY, world_uuid VARCHAR(36) NOT NULL, x DOUBLE NOT NULL, z DOUBLE NOT NULL, used_at BIGINT NOT NULL, min_chunk_x INTEGER, max_chunk_x INTEGER, min_chunk_z INTEGER, max_chunk_z INTEGER)",
            "CREATE TABLE IF NOT EXISTS player_points (player_uuid VARCHAR(36) PRIMARY KEY, points INTEGER NOT NULL DEFAULT 1000, wins INTEGER NOT NULL DEFAULT 0, losses INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS player_names (player_uuid VARCHAR(36) PRIMARY KEY, last_name VARCHAR(16) NOT NULL)",
            "CREATE TABLE IF NOT EXISTS player_chat_settings (player_uuid VARCHAR(36) PRIMARY KEY, chat_disabled BOOLEAN NOT NULL DEFAULT FALSE)",
            "CREATE TABLE IF NOT EXISTS player_pack_preferences (player_uuid VARCHAR(36) PRIMARY KEY, pack_enabled BOOLEAN NOT NULL)",
            "CREATE TABLE IF NOT EXISTS solo_battles (id VARCHAR(36) PRIMARY KEY, player_a VARCHAR(36) NOT NULL, player_b VARCHAR(36) NOT NULL, winner_uuid VARCHAR(36), started_at BIGINT NOT NULL, ended_at BIGINT NOT NULL, duration_seconds INTEGER NOT NULL, points_a INTEGER NOT NULL DEFAULT 0, points_b INTEGER NOT NULL DEFAULT 0, ranked BOOLEAN NOT NULL DEFAULT TRUE)",
            "CREATE TABLE IF NOT EXISTS vote_streak_progress (player_uuid VARCHAR(36) PRIMARY KEY, votes INTEGER NOT NULL DEFAULT 0, last_vote_date VARCHAR(10), claimed_stages VARCHAR(255) NOT NULL DEFAULT '', reward_sequence BIGINT NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS vote_streak_events (vote_id VARCHAR(36) PRIMARY KEY, player_uuid VARCHAR(36) NOT NULL, processed_at BIGINT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS vote_streak_rewards (claim_id VARCHAR(36) NOT NULL, command_index INTEGER NOT NULL, player_uuid VARCHAR(36) NOT NULL, player_name VARCHAR(16) NOT NULL, command_text MEDIUMTEXT NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'pending', attempts INTEGER NOT NULL DEFAULT 0, lease_until BIGINT NOT NULL DEFAULT 0, lease_token VARCHAR(36), claim_sequence BIGINT NOT NULL DEFAULT 0, created_at BIGINT NOT NULL, last_error VARCHAR(255), PRIMARY KEY(claim_id,command_index))",
            "CREATE TABLE IF NOT EXISTS vote_streak_reward_resolutions (resolution_id VARCHAR(36) PRIMARY KEY, claim_id VARCHAR(36) NOT NULL, command_index INTEGER NOT NULL, player_uuid VARCHAR(36) NOT NULL, decision VARCHAR(16) NOT NULL, operator VARCHAR(64) NOT NULL, reason VARCHAR(255) NOT NULL, command_text MEDIUMTEXT NOT NULL, resolved_at BIGINT NOT NULL)"
        };
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String sql : schema) {
                if (type.equals("mysql") && sql.startsWith("CREATE TABLE IF NOT EXISTS vote_streak_")) sql += " ENGINE=InnoDB";
                statement.execute(sql);
            }
            if (type.equals("mysql")) ensureTransactionalVoteTables(connection, statement);
            ensureTableColumn(statement, "team_warps", "password_hash", "VARCHAR(160) NOT NULL DEFAULT ''");
            ensureTableColumn(statement, "teams", "team_rank", "VARCHAR(16)");
            ensureTableColumn(statement, "teams", "banner", "MEDIUMTEXT");
            statement.execute("CREATE TABLE IF NOT EXISTS team_rank_purchases (team_id VARCHAR(36) PRIMARY KEY, purchase_id VARCHAR(36) NOT NULL UNIQUE, actor_uuid VARCHAR(36) NOT NULL, rank_from VARCHAR(16) NOT NULL, rank_to VARCHAR(16) NOT NULL, amount DOUBLE NOT NULL, provider VARCHAR(64) NOT NULL, status VARCHAR(16) NOT NULL, created_at BIGINT NOT NULL)");
            ensureTableColumn(statement, "vote_streak_progress", "reward_sequence", "BIGINT NOT NULL DEFAULT 0");
            ensureTableColumn(statement, "vote_streak_rewards", "lease_token", "VARCHAR(36)");
            ensureTableColumn(statement, "vote_streak_rewards", "claim_sequence", "BIGINT NOT NULL DEFAULT 0");
            if (!hasIndex(connection, "vote_streak_rewards", "idx_vote_streak_rewards_due")) {
                statement.execute("CREATE INDEX idx_vote_streak_rewards_due ON vote_streak_rewards(player_uuid,claim_sequence,created_at,command_index)");
            }
            if (!hasIndex(connection, "vote_streak_reward_resolutions", "idx_vote_reward_resolution_target")) {
                statement.execute("CREATE INDEX idx_vote_reward_resolution_target ON vote_streak_reward_resolutions(claim_id,command_index,resolved_at)");
            }
            String sequenceType = type.equals("mysql") ? "BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY" : "INTEGER PRIMARY KEY AUTOINCREMENT";
            statement.execute("CREATE TABLE IF NOT EXISTS points_api_outbox (sequence_id " + sequenceType
                + ",event_id VARCHAR(36) NOT NULL UNIQUE,path VARCHAR(128) NOT NULL,idempotency_key VARCHAR(36),payload MEDIUMTEXT NOT NULL,storage_bytes BIGINT NOT NULL DEFAULT 0,scope_version INTEGER NOT NULL DEFAULT 1,status VARCHAR(16) NOT NULL,attempts INTEGER NOT NULL DEFAULT 0,next_attempt_at BIGINT NOT NULL,created_at BIGINT NOT NULL,last_error VARCHAR(255))");
            ensureOutboxColumn(connection, statement, "storage_bytes", "BIGINT NOT NULL DEFAULT 0");
            ensureOutboxColumn(connection, statement, "scope_version", "INTEGER NOT NULL DEFAULT 0");
            if (!hasIndex(connection, "points_api_outbox", "idx_points_outbox_due")) {
                statement.execute("CREATE INDEX idx_points_outbox_due ON points_api_outbox(status,next_attempt_at,sequence_id)");
            }
            if (!hasIndex(connection, "points_api_outbox", "idx_points_outbox_order")) {
                statement.execute("CREATE INDEX idx_points_outbox_order ON points_api_outbox(status,sequence_id)");
            }
            String dependencySequenceType = type.equals("mysql") ? "BIGINT NOT NULL" : "INTEGER NOT NULL";
            statement.execute("CREATE TABLE IF NOT EXISTS points_api_outbox_dependencies (sequence_id " + dependencySequenceType
                + ",subject_type VARCHAR(8) NOT NULL,subject_id VARCHAR(36) NOT NULL,PRIMARY KEY(sequence_id,subject_type,subject_id))");
            if (!hasIndex(connection, "points_api_outbox_dependencies", "idx_points_outbox_subject")) {
                statement.execute("CREATE INDEX idx_points_outbox_subject ON points_api_outbox_dependencies(subject_type,subject_id,sequence_id)");
            }
            statement.execute("CREATE TABLE IF NOT EXISTS points_api_outbox_audit (audit_id " + sequenceType
                + ",event_id VARCHAR(36) NOT NULL,action VARCHAR(24) NOT NULL,actor VARCHAR(64) NOT NULL,reason VARCHAR(255) NOT NULL,payload_sha256 VARCHAR(64) NOT NULL,storage_bytes BIGINT NOT NULL,created_at BIGINT NOT NULL)");
            statement.execute("CREATE TABLE IF NOT EXISTS points_api_usage (id INTEGER PRIMARY KEY,outbox_events BIGINT NOT NULL,outbox_bytes BIGINT NOT NULL,audit_entries BIGINT NOT NULL,audit_bytes BIGINT NOT NULL,max_outbox_events BIGINT NOT NULL,max_outbox_bytes BIGINT NOT NULL,max_audit_entries BIGINT NOT NULL,max_audit_bytes BIGINT NOT NULL,counter_version INTEGER NOT NULL,revision BIGINT NOT NULL DEFAULT 0,last_capacity_change_by VARCHAR(64),last_capacity_change_reason VARCHAR(255),last_capacity_change_at BIGINT)");
            ensureUsageColumn(connection, statement, "revision", "BIGINT NOT NULL DEFAULT 0");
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
        if (!points.remoteEnabled()) {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM points_api_outbox")) {
                if (rows.next() && rows.getLong(1) > 0) plugin.getLogger().warning("Points API credentials are not configured, but durable point operations remain queued. They will stay saved until API mode is restored; inspect `/strafe tiers queue`.");
            }
        }
    }

    private static void ensureTransactionalVoteTables(Connection connection, Statement statement) throws Exception {
        for (String table : new String[]{"vote_streak_progress", "vote_streak_events", "vote_streak_rewards", "vote_streak_reward_resolutions"}) {
            String engine = null;
            try (ResultSet rows = statement.executeQuery("SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='" + table + "'")) {
                if (rows.next()) engine = rows.getString(1);
            }
            if (engine != null && !engine.equalsIgnoreCase("InnoDB")) {
                statement.execute("ALTER TABLE " + table + " ENGINE=InnoDB");
            }
        }
    }

    private static void ensureTableColumn(Statement statement, String table, String column, String definition) throws Exception {
        if (!table.matches("[a-z_]+") || !column.matches("[a-z_]+")) throw new IllegalArgumentException("Invalid schema identifier");
        String select = "SELECT " + column + " FROM " + table + " LIMIT 0";
        try (ResultSet ignored = statement.executeQuery(select)) {
            // Existing installations can be upgraded without dropping pending vote work.
            return;
        } catch (java.sql.SQLException missingColumn) {
            try {
                statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            } catch (java.sql.SQLException concurrentMigration) {
                try (ResultSet ignored = statement.executeQuery(select)) {
                    // Another server completed the migration after the first metadata query.
                } catch (java.sql.SQLException stillMissing) {
                    concurrentMigration.addSuppressed(stillMissing);
                    throw concurrentMigration;
                }
            }
        }
    }

    private static void ensureOutboxColumn(Connection connection, Statement statement, String column, String definition) throws Exception {
        try (ResultSet ignored = statement.executeQuery("SELECT " + column + " FROM points_api_outbox LIMIT 0")) {
            // Existing table already has the column.
        } catch (java.sql.SQLException missingColumn) {
            statement.execute("ALTER TABLE points_api_outbox ADD COLUMN " + column + " " + definition);
        }
    }

    private static void ensureUsageColumn(Connection connection, Statement statement, String column, String definition) throws Exception {
        try (ResultSet ignored = statement.executeQuery("SELECT " + column + " FROM points_api_usage LIMIT 0")) {
            // Existing installations are upgraded without resetting persisted counters.
        } catch (java.sql.SQLException missingColumn) {
            statement.execute("ALTER TABLE points_api_usage ADD COLUMN " + column + " " + definition);
        }
    }

    private static boolean hasIndex(Connection connection, String table, String name) throws Exception {
        try (ResultSet indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), null, table, false, false)) {
            while (indexes.next()) if (name.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) return true;
        }
        return false;
    }

    private String mysqlSslMode(String host) {
        boolean loopback = host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1")
            || host.equals("::1") || host.equals("[::1]");
        String configured = config.getString("storage.mysql.ssl-mode");
        if (configured == null || configured.isBlank()) {
            // Preserve legacy local TLS settings while making remote TLS fail closed.
            configured = config.getBoolean("storage.mysql.use-ssl", false) ? "VERIFY_IDENTITY" : "auto";
        }
        String mode = configured.equalsIgnoreCase("auto")
            ? (loopback ? "DISABLED" : "VERIFY_IDENTITY")
            : configured.toUpperCase(java.util.Locale.ROOT);
        if (mode.equals("DISABLED") && !loopback) {
            throw new IllegalArgumentException("Remote MySQL requires ssl-mode: VERIFY_IDENTITY");
        }
        if (!mode.equals("DISABLED") && !mode.equals("VERIFY_IDENTITY")) {
            throw new IllegalArgumentException("storage.mysql.ssl-mode must be auto, DISABLED (loopback only), or VERIFY_IDENTITY");
        }
        return mode;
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
        CompletableFuture<T> result = new CompletableFuture<>();
        DatabaseTask<T> queuedTask = new DatabaseTask<>(task, result);
        try {
            executor.execute(queuedTask);
        } catch (RejectedExecutionException rejected) {
            if (!executor.isShutdown()) {
                long now = System.currentTimeMillis();
                long previous = lastQueueFullWarningAt.get();
                if (now - previous >= TimeUnit.MINUTES.toMillis(1)
                    && lastQueueFullWarningAt.compareAndSet(previous, now)) {
                    plugin.getLogger().warning("Database work queue is full; new persistence work was rejected instead of accumulating without bound.");
                }
            }
            queuedTask.failBeforeStart(new RejectedExecutionException(
                executor.isShutdown() ? "Database executor is shutting down" : "Database work queue is full", rejected));
        }
        return result;
    }

    private final class DatabaseTask<T> implements Runnable {
        private final SqlTask<T> task;
        private final CompletableFuture<T> result;
        private final AtomicBoolean started = new AtomicBoolean();

        private DatabaseTask(SqlTask<T> task, CompletableFuture<T> result) {
            this.task = task;
            this.result = result;
        }

        @Override
        public void run() {
            if (!started.compareAndSet(false, true)) return;
            try (Connection connection = dataSource.getConnection()) {
                result.complete(task.run(connection));
            } catch (Throwable exception) {
                plugin.getLogger().log(Level.SEVERE, "Database operation failed", exception);
                result.completeExceptionally(exception);
            }
        }

        private void failBeforeStart(Throwable error) {
            if (started.compareAndSet(false, true)) result.completeExceptionally(error);
        }
    }

    public PointsStore points() { return points; }
    public boolean isMysql() { return config.getString("storage.type", "sqlite").equalsIgnoreCase("mysql"); }

    @FunctionalInterface
    public interface SqlTask<T> {
        T run(Connection connection) throws Exception;
    }

    @Override
    public void close() {
        points.close();
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                failQueuedTasks(executor.shutdownNow());
                executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException exception) {
            failQueuedTasks(executor.shutdownNow());
            Thread.currentThread().interrupt();
        }
        if (dataSource != null) dataSource.close();
    }

    private static void failQueuedTasks(List<Runnable> queued) {
        RejectedExecutionException stopped = new RejectedExecutionException("Database executor stopped before queued work could start");
        for (Runnable runnable : queued) {
            if (runnable instanceof Database.DatabaseTask<?> task) task.failBeforeStart(stopped);
        }
    }
}
