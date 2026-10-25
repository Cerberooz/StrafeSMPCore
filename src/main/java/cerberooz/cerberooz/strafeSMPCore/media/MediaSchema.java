package cerberooz.cerberooz.strafeSMPCore.media;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Portable core schema and transactional, non-destructive legacy-file import. */
final class MediaSchema {
    static final String COLUMNS =
            "id,owner,name,title,platform,link,canonical,submitted,status,commands,rewards,`cursor`,running,channel,message,reviewer,discord_status,discord_retry_at,discord_attempts,claim_node";
    static final int VERSION = 4;

    static void initialize(Connection db, boolean mysql, Path legacy, String node)
            throws Exception {
        String lock = "strafe-media-" + Integer.toHexString(Objects.hashCode(db.getCatalog()));
        if (mysql)
            try (PreparedStatement p = db.prepareStatement("SELECT GET_LOCK(?,10)")) {
                p.setString(1, lock);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next() || r.getInt(1) != 1)
                        throw new SQLException("Could not acquire Media migration lock");
                }
            }
        try {
            String engine =
                    mysql ? " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" : "";
            try (Statement s = db.createStatement()) {
                s.execute(
                        "CREATE TABLE IF NOT EXISTS media_schema(id INTEGER PRIMARY KEY,version"
                                + " INTEGER NOT NULL)"
                                + engine);
                int version = 0;
                try (ResultSet r = s.executeQuery("SELECT version FROM media_schema WHERE id=1")) {
                    if (r.next()) version = r.getInt(1);
                }
                if (version > VERSION)
                    throw new SQLException("Media schema is newer than this plugin");
                s.execute(
                        "CREATE TABLE IF NOT EXISTS media_submissions(id VARCHAR(36) PRIMARY"
                            + " KEY,owner VARCHAR(36) NOT NULL,name VARCHAR(16) NOT NULL,title"
                            + " VARCHAR(100) NOT NULL,platform VARCHAR(32) NOT NULL,link"
                            + " VARCHAR(512) NOT NULL,canonical VARCHAR(512) NOT NULL"
                            + " UNIQUE,submitted BIGINT NOT NULL,status VARCHAR(16) NOT"
                            + " NULL,commands MEDIUMTEXT NOT NULL,rewards MEDIUMTEXT NOT"
                            + " NULL,`cursor` INTEGER NOT NULL DEFAULT 0,running INTEGER NOT NULL"
                            + " DEFAULT 0,channel VARCHAR(32) NOT NULL DEFAULT '',message"
                            + " VARCHAR(32) NOT NULL DEFAULT '',reviewer VARCHAR(80) NOT NULL"
                            + " DEFAULT '',discord_status VARCHAR(16) NOT NULL DEFAULT"
                            + " '',discord_retry_at BIGINT NOT NULL DEFAULT 0,discord_attempts"
                            + " INTEGER NOT NULL DEFAULT 0,claim_node VARCHAR(36) NOT NULL DEFAULT"
                            + " '')"
                                + engine);
                s.execute(
                        "CREATE TABLE IF NOT EXISTS media_imports(source_id VARCHAR(36) PRIMARY"
                                + " KEY,completed_at BIGINT NOT NULL)"
                                + engine);
                try (ResultSet ignored =
                        s.executeQuery(
                                "SELECT discord_lease_until FROM media_submissions LIMIT 0")) {
                } catch (SQLException missing) {
                    s.execute(
                            "ALTER TABLE media_submissions ADD COLUMN discord_lease_until BIGINT"
                                    + " NOT NULL DEFAULT 0");
                }
                try (ResultSet ignored =
                        s.executeQuery(
                                "SELECT discord_lease_node FROM media_submissions LIMIT 0")) {
                } catch (SQLException missing) {
                    s.execute(
                            "ALTER TABLE media_submissions ADD COLUMN discord_lease_node"
                                    + " VARCHAR(36) NOT NULL DEFAULT ''");
                }
                try (ResultSet ignored = s.executeQuery(
                        "SELECT rejection_reason FROM media_submissions LIMIT 0")) {
                } catch (SQLException missing) {
                    s.execute("ALTER TABLE media_submissions ADD COLUMN rejection_reason"
                            + " VARCHAR(500) NOT NULL DEFAULT ''");
                }
                if (mysql) {
                    try (ResultSet r =
                            s.executeQuery(
                                    "SELECT ENGINE FROM information_schema.TABLES WHERE"
                                        + " TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN"
                                        + " ('media_submissions','media_schema','media_imports')")) {
                        while (r.next())
                            if (!"InnoDB".equalsIgnoreCase(r.getString(1)))
                                throw new SQLException("Media tables must use InnoDB");
                    }
                    try (ResultSet ignored =
                            s.executeQuery("SELECT discord_dirty FROM media_submissions LIMIT 0")) {
                    } catch (SQLException missing) {
                        s.execute(
                                "ALTER TABLE media_submissions ADD COLUMN discord_dirty TINYINT"
                                    + " GENERATED ALWAYS AS ((message='' AND status='PENDING') OR"
                                    + " (message<>'' AND discord_status<>status)) STORED");
                    }
                }
                index(db, s, "media_owner_time", "owner,submitted,id", null);
                index(db, s, "media_all_time", "submitted DESC,id", null);
                index(
                        db,
                        s,
                        "media_discord_due",
                        mysql
                                ? "discord_dirty,discord_retry_at,submitted"
                                : "discord_retry_at,submitted",
                        mysql
                                ? null
                                : "(message='' AND status='PENDING') OR (message<>'' AND"
                                        + " discord_status<>status)");
                if (version == 0)
                    s.execute("INSERT INTO media_schema(id,version) VALUES(1," + VERSION + ")");
                else s.execute("UPDATE media_schema SET version=" + VERSION + " WHERE id=1");
            }
            importLegacy(db, legacy, node);
            try (PreparedStatement p =
                    db.prepareStatement(
                            "UPDATE media_submissions SET status='REVIEW',running=0 WHERE running=2"
                                    + " AND claim_node=?")) {
                p.setString(1, node);
                p.executeUpdate();
            }
            try (PreparedStatement p =
                    db.prepareStatement(
                            "UPDATE media_submissions SET running=0 WHERE running=1 AND"
                                    + " status='CLAIMING' AND claim_node=?")) {
                p.setString(1, node);
                p.executeUpdate();
            }
            try (PreparedStatement p =
                    db.prepareStatement(
                            "UPDATE media_submissions SET"
                                    + " discord_lease_until=0,discord_lease_node='' WHERE"
                                    + " discord_lease_node=?")) {
                p.setString(1, node);
                p.executeUpdate();
            }
        } finally {
            if (mysql)
                try (PreparedStatement p = db.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    p.setString(1, lock);
                    p.executeQuery().close();
                }
        }
    }

    private static void index(Connection db, Statement s, String name, String columns, String where)
            throws SQLException {
        try (ResultSet r =
                db.getMetaData()
                        .getIndexInfo(db.getCatalog(), null, "media_submissions", false, false)) {
            while (r.next()) if (name.equalsIgnoreCase(r.getString("INDEX_NAME"))) return;
        }
        s.execute(
                "CREATE INDEX "
                        + name
                        + " ON media_submissions("
                        + columns
                        + ")"
                        + (where == null ? "" : " WHERE " + where));
    }

    static void importLegacy(Connection target, Path file, String node) throws Exception {
        if (file == null || !Files.isRegularFile(file)) return;
        Path receipt = file.resolveSibling(file.getFileName() + ".imported");
        try (PreparedStatement p =
                target.prepareStatement("SELECT source_id FROM media_imports WHERE source_id=?")) {
            p.setString(1, node);
            try (ResultSet r = p.executeQuery()) {
                if (r.next()) {
                    receipt(receipt, node);
                    return;
                }
            }
        }
        if (Files.exists(receipt))
            throw new SQLException(
                    "Legacy Media file was already imported into another core database. Migrate the"
                        + " current core data instead of reimporting this old backup.");
        // Never edit/delete the source. Its database and WAL remain a backup.
        String url = target.getMetaData().getURL();
        boolean sameFile =
                url != null
                        && url.startsWith("jdbc:sqlite:")
                        && Paths.get(url.substring("jdbc:sqlite:".length()))
                                .toAbsolutePath()
                                .normalize()
                                .equals(file.toAbsolutePath().normalize());
        Connection source =
                sameFile
                        ? target
                        : DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement s = source.createStatement()) {
            int version;
            try (ResultSet r = s.executeQuery("PRAGMA user_version")) {
                version = r.next() ? r.getInt(1) : 0;
            }
            if (version > 2)
                throw new SQLException("Legacy Media database is newer than the importer");
            Set<String> columns = new HashSet<>();
            try (ResultSet r = s.executeQuery("PRAGMA table_info(submissions)")) {
                while (r.next()) columns.add(r.getString("name"));
            }
            if (columns.isEmpty()) return;
            boolean auto = target.getAutoCommit();
            target.setAutoCommit(false);
            try (ResultSet rows = s.executeQuery("SELECT * FROM submissions");
                    PreparedStatement insert =
                            target.prepareStatement(
                                    "INSERT INTO media_submissions("
                                            + COLUMNS
                                            + ") VALUES("
                                            + String.join(",", Collections.nCopies(20, "?"))
                                            + ")")) {
                while (rows.next()) {
                    int running = rows.getInt("running");
                    String status = rows.getString("status");
                    if (running == 2 || (version < 2 && running == 1)) {
                        status = "REVIEW";
                    } // Preserve uncertain old delivery.
                    String[] stringCols = {
                        "id", "owner", "name", "title", "platform", "link", "canonical"
                    };
                    int i = 1;
                    for (String column : stringCols) insert.setString(i++, rows.getString(column));
                    insert.setLong(i++, rows.getLong("submitted"));
                    insert.setString(i++, status);
                    insert.setString(i++, rows.getString("commands"));
                    insert.setString(i++, rows.getString("rewards"));
                    insert.setInt(i++, rows.getInt("cursor"));
                    insert.setInt(i++, 0);
                    for (String column :
                            List.of("channel", "message", "reviewer", "discord_status"))
                        insert.setString(
                                i++,
                                columns.contains(column)
                                        ? Objects.requireNonNullElse(rows.getString(column), "")
                                        : "");
                    insert.setLong(
                            i++,
                            columns.contains("discord_retry_at")
                                    ? rows.getLong("discord_retry_at")
                                    : 0);
                    insert.setInt(
                            i++,
                            columns.contains("discord_attempts")
                                    ? rows.getInt("discord_attempts")
                                    : 0);
                    insert.setString(i, node);
                    insert.executeUpdate(); // Conflicts roll back the entire import; never
                    // overwrite claims.
                }
                try (PreparedStatement p =
                        target.prepareStatement(
                                "INSERT INTO media_imports(source_id,completed_at) VALUES(?,?)")) {
                    p.setString(1, node);
                    p.setLong(2, System.currentTimeMillis());
                    p.executeUpdate();
                }
                target.commit();
                receipt(receipt, node);
            } catch (Exception failure) {
                target.rollback();
                throw failure;
            } finally {
                target.setAutoCommit(auto);
            }
        } finally {
            if (source != target) source.close();
        }
    }

    private static void receipt(Path file, String node) throws Exception {
        if (!Files.exists(file))
            Files.writeString(
                    file,
                    "Imported by backend "
                            + node
                            + ". Keep this receipt; migrate the core database when changing"
                            + " storage.\n",
                    StandardOpenOption.CREATE_NEW);
    }
}
