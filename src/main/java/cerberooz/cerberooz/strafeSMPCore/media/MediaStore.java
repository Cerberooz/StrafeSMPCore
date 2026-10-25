package cerberooz.cerberooz.strafeSMPCore.media;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Runtime JDBC uses the core bounded executor/pool. Standalone SQLite is for regression checks. */
final class MediaStore implements AutoCloseable {
    record Row(
            String id,
            String owner,
            String name,
            String title,
            String platform,
            String link,
            long submitted,
            String status,
            List<String> commands,
            List<String> rewards,
            int cursor,
            String channel,
            String message,
            String rejectionReason) {
        Row(String id, String owner, String name, String title, String platform, String link,
                long submitted, String status, List<String> commands, List<String> rewards,
                int cursor, String channel, String message) {
            this(id, owner, name, title, platform, link, submitted, status, commands, rewards,
                    cursor, channel, message, "");
        }
    }

    record Delivery(Row row, String command) {}

    private final Gson gson = new Gson();
    private final Path path;
    private final cerberooz.cerberooz.strafeSMPCore.storage.Database core;
    private final boolean mysql;
    private final String node;
    private final java.util.concurrent.atomic.AtomicInteger pending =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean closed;
    private Connection db;
    private final ThreadPoolExecutor worker =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(256),
                    r -> {
                        Thread t = new Thread(r, "Strafe-Media-Database");
                        t.setDaemon(true);
                        return t;
                    }) {
                @Override
                protected void terminated() {
                    if (core == null && db != null)
                        try {
                            db.close();
                        } catch (SQLException ignored) {
                        }
                }
            };

    MediaStore(Path path) {
        this(
                path,
                UUID.nameUUIDFromBytes(
                                path.toAbsolutePath()
                                        .toString()
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString());
    }

    MediaStore(Path path, String node) {
        this.path = path;
        this.core = null;
        this.mysql = false;
        this.node = node;
    }

    MediaStore(cerberooz.cerberooz.strafeSMPCore.storage.Database core, Path legacy, String node) {
        this.path = legacy;
        this.core = core;
        this.mysql = core.isMysql();
        this.node = node;
    }

    String node() {
        return node;
    }

    interface Work<T> {
        T run() throws Exception;
    }

    private <T> CompletableFuture<T> work(Work<T> job) {
        if (closed)
            return CompletableFuture.failedFuture(
                    new RejectedExecutionException("Media store is closed"));
        if (core != null) {
            if (pending.incrementAndGet() > 256) {
                pending.decrementAndGet();
                return CompletableFuture.failedFuture(
                        new RejectedExecutionException("Media database queue is full"));
            }
            return core.submit(
                            connection -> {
                                db = connection;
                                try {
                                    return job.run();
                                } finally {
                                    db = null;
                                }
                            })
                    .whenComplete((v, e) -> pending.decrementAndGet());
        }
        CompletableFuture<T> f = new CompletableFuture<>();
        try {
            worker.execute(
                    () -> {
                        try {
                            f.complete(job.run());
                        } catch (Exception e) {
                            f.completeExceptionally(e);
                        }
                    });
        } catch (RejectedExecutionException e) {
            f.completeExceptionally(e);
        }
        return f;
    }

    CompletableFuture<Void> start() {
        return work(
                () -> {
                    if (core == null) {
                        Files.createDirectories(path.getParent());
                        db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
                        try (Statement s = db.createStatement()) {
                            s.execute("PRAGMA busy_timeout=5000");
                            s.execute("PRAGMA journal_mode=WAL");
                            s.execute("PRAGMA synchronous=FULL");
                        }
                    }
                    MediaSchema.initialize(db, mysql, core == null ? null : path, node);
                    return null;
                });
    }

    private PreparedStatement prepare(String sql) throws SQLException {
        return db.prepareStatement(
                sql.replaceAll("\\bsubmissions\\b", "media_submissions")
                        .replaceAll("\\bcursor\\b", "`cursor`"));
    }

    private List<String> strings(String json) {
        return List.copyOf(gson.fromJson(json, new TypeToken<List<String>>() {}.getType()));
    }

    private Row row(ResultSet r) throws SQLException {
        return new Row(
                r.getString("id"),
                r.getString("owner"),
                r.getString("name"),
                r.getString("title"),
                r.getString("platform"),
                r.getString("link"),
                r.getLong("submitted"),
                r.getString("status"),
                strings(r.getString("commands")),
                strings(r.getString("rewards")),
                r.getInt("cursor"),
                r.getString("channel"),
                r.getString("message"),
                r.getString("rejection_reason"));
    }

    private Row find(String id) throws SQLException {
        try (PreparedStatement p = prepare("SELECT * FROM submissions WHERE id=?")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? row(r) : null;
            }
        }
    }

    CompletableFuture<Row> get(String id) {
        return work(() -> find(id));
    }

    CompletableFuture<List<Row>> page(String owner, int page) {
        return work(
                () -> {
                    List<Row> result = new ArrayList<>();
                    try (PreparedStatement p =
                            prepare(
                                    "SELECT * FROM submissions "
                                            + (owner == null ? "" : "WHERE owner=? ")
                                            + "ORDER BY submitted DESC,id LIMIT 46 OFFSET ?")) {
                        int i = 1;
                        if (owner != null) p.setString(i++, owner);
                        p.setInt(i, Math.max(0, page) * 45);
                        try (ResultSet r = p.executeQuery()) {
                            while (r.next()) result.add(row(r));
                        }
                    }
                    return List.copyOf(result);
                });
    }

    CompletableFuture<Row> create(
            UUID owner,
            String name,
            String title,
            String platform,
            String link,
            String canonical,
            List<String> commands,
            List<String> rewards,
            int maxPending) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "SELECT count(*) FROM submissions WHERE owner=? AND"
                                            + " status='PENDING'")) {
                        p.setString(1, owner.toString());
                        try (ResultSet r = p.executeQuery()) {
                            if (r.next() && r.getInt(1) >= maxPending)
                                throw new IllegalArgumentException("Too many pending submissions.");
                        }
                    }
                    String id = UUID.randomUUID().toString();
                    try (PreparedStatement p =
                            prepare(
                                    "INSERT INTO"
                                        + " submissions(id,owner,name,title,platform,link,canonical,submitted,status,commands,rewards)"
                                        + " VALUES(?,?,?,?,?,?,?,?,'PENDING',?,?)")) {
                        p.setString(1, id);
                        p.setString(2, owner.toString());
                        p.setString(3, name);
                        p.setString(4, title);
                        p.setString(5, platform);
                        p.setString(6, link);
                        p.setString(7, canonical);
                        p.setLong(8, System.currentTimeMillis());
                        p.setString(9, gson.toJson(commands));
                        p.setString(10, gson.toJson(rewards));
                        p.executeUpdate();
                    }
                    return find(id);
                });
    }

    CompletableFuture<Boolean> decide(String id, String status, String actor, String owner) {
        return decide(id, status, actor, owner, "");
    }

    CompletableFuture<Boolean> decide(String id, String status, String actor, String owner, String reason) {
        if (reason == null || reason.length() > 500
                || reason.codePoints().anyMatch(Character::isISOControl))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid rejection reason"));
        return work(
                () -> {
                    if (!Set.of("APPROVED", "DENIED", "WITHDRAWN").contains(status))
                        throw new IllegalArgumentException();
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET status=?,reviewer=?,rejection_reason=? WHERE id=? AND"
                                            + " status='PENDING'"
                                            + (owner == null ? "" : " AND owner=?"))) {
                        p.setString(1, status);
                        p.setString(2, actor);
                        p.setString(3, status.equals("DENIED") ? reason : "");
                        p.setString(4, id);
                        if (owner != null) p.setString(5, owner);
                        return p.executeUpdate() == 1;
                    }
                });
    }

    CompletableFuture<Delivery> next(String id, String owner) {
        return work(
                () -> {
                    Row r = find(id);
                    if (r == null
                            || !r.owner().equals(owner)
                            || !Set.of("APPROVED", "CLAIMING").contains(r.status())) return null;
                    if (r.cursor() >= r.commands().size()) {
                        try (PreparedStatement p =
                                prepare(
                                        "UPDATE submissions SET status='CLAIMED' WHERE id=? AND"
                                                + " running=0")) {
                            p.setString(1, id);
                            p.executeUpdate();
                        }
                        return null;
                    }
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET"
                                        + " status='CLAIMING',running=1,claim_node=? WHERE id=? AND"
                                        + " running=0 AND status IN ('APPROVED','CLAIMING') AND"
                                        + " cursor=?")) {
                        p.setString(1, node);
                        p.setString(2, id);
                        p.setInt(3, r.cursor());
                        if (p.executeUpdate() != 1) return null;
                    }
                    return new Delivery(r, r.commands().get(r.cursor()));
                });
    }

    CompletableFuture<Boolean> dispatchIntent(Delivery d) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET running=2 WHERE id=? AND cursor=? AND"
                                        + " running=1 AND status='CLAIMING' AND claim_node=?")) {
                        p.setString(1, d.row().id());
                        p.setInt(2, d.row().cursor());
                        p.setString(3, node);
                        return p.executeUpdate() == 1;
                    }
                });
    }

    CompletableFuture<Void> defer(Delivery d) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET running=0 WHERE id=? AND cursor=? AND"
                                        + " running IN (1,2) AND status='CLAIMING' AND"
                                        + " claim_node=?")) {
                        p.setString(1, d.row().id());
                        p.setInt(2, d.row().cursor());
                        p.setString(3, node);
                        p.executeUpdate();
                    }
                    return null;
                });
    }

    CompletableFuture<Void> finish(Delivery d, boolean success) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET running=0,cursor=?,status=? WHERE id=?"
                                            + " AND cursor=? AND running=2 AND claim_node=?")) {
                        int n = d.row().cursor() + (success ? 1 : 0);
                        p.setInt(1, n);
                        p.setString(
                                2,
                                success
                                        ? (n >= d.row().commands().size() ? "CLAIMED" : "CLAIMING")
                                        : "REVIEW");
                        p.setString(3, d.row().id());
                        p.setInt(4, d.row().cursor());
                        p.setString(5, node);
                        p.executeUpdate();
                    }
                    return null;
                });
    }

    CompletableFuture<Void> quarantine(String id) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET status='REVIEW',running=0 WHERE id=?"
                                            + " AND running=2 AND claim_node=?")) {
                        p.setString(1, id);
                        p.setString(2, node);
                        p.executeUpdate();
                    }
                    return null;
                });
    }

    CompletableFuture<List<Row>> resume(String owner) {
        return work(
                () -> {
                    List<Row> rows = new ArrayList<>();
                    try (PreparedStatement p =
                            prepare(
                                    "SELECT * FROM submissions WHERE owner=? AND status='CLAIMING'"
                                            + " AND running=0 LIMIT 100")) {
                        p.setString(1, owner);
                        try (ResultSet r = p.executeQuery()) {
                            while (r.next()) rows.add(row(r));
                        }
                    }
                    return rows;
                });
    }

    CompletableFuture<List<Row>> discordPending() {
        return work(
                () -> {
                    List<Row> rows = new ArrayList<>();
                    String dirty =
                            mysql
                                    ? "discord_dirty=1"
                                    : "((message='' AND status='PENDING') OR (message<>'' AND"
                                          + " discord_status<>status))";
                    try (PreparedStatement p =
                            prepare(
                                    "SELECT * FROM submissions WHERE "
                                            + dirty
                                            + " AND discord_retry_at<=? AND discord_lease_until<=?"
                                            + " ORDER BY discord_retry_at,submitted LIMIT 20")) {
                        p.setLong(1, System.currentTimeMillis());
                        p.setLong(2, System.currentTimeMillis());
                        try (ResultSet r = p.executeQuery()) {
                            while (r.next()) rows.add(row(r));
                        }
                    }
                    return rows;
                });
    }

    CompletableFuture<Boolean> claimDiscord(String id) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET"
                                        + " discord_lease_node=?,discord_lease_until=? WHERE id=?"
                                        + " AND discord_lease_until<=?")) {
                        long now = System.currentTimeMillis();
                        p.setString(1, node);
                        p.setLong(2, now + 300000);
                        p.setString(3, id);
                        p.setLong(4, now);
                        return p.executeUpdate() == 1;
                    }
                });
    }

    CompletableFuture<Void> discordFailed(String id) {
        return work(
                () -> {
                    int attempts = 0;
                    try (PreparedStatement p =
                            prepare("SELECT discord_attempts FROM submissions WHERE id=?")) {
                        p.setString(1, id);
                        try (ResultSet r = p.executeQuery()) {
                            if (r.next()) attempts = r.getInt(1);
                        }
                    }
                    long delay = Math.min(300000, 15000L << Math.min(5, attempts));
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET"
                                        + " discord_retry_at=?,discord_attempts=?,discord_lease_until=0,discord_lease_node=''"
                                        + " WHERE id=? AND (discord_lease_node=? OR"
                                        + " discord_lease_node='')")) {
                        p.setLong(1, System.currentTimeMillis() + delay);
                        p.setInt(2, Math.min(10, attempts + 1));
                        p.setString(3, id);
                        p.setString(4, node);
                        p.executeUpdate();
                    }
                    return null;
                });
    }

    CompletableFuture<Void> message(String id, String channel, String message) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET"
                                        + " channel=?,message=?,discord_status='PENDING',discord_retry_at=0,discord_attempts=0,discord_lease_until=0,discord_lease_node=''"
                                        + " WHERE id=? AND (discord_lease_node=? OR"
                                        + " discord_lease_node='')")) {
                        p.setString(1, channel);
                        p.setString(2, message);
                        p.setString(3, id);
                        p.setString(4, node);
                        p.executeUpdate();
                    }
                    return null;
                });
    }

    CompletableFuture<Void> discordSynced(String id, String status) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET"
                                        + " discord_status=?,discord_retry_at=0,discord_attempts=0,discord_lease_until=0,discord_lease_node=''"
                                        + " WHERE id=? AND (discord_lease_node=? OR"
                                        + " discord_lease_node='')")) {
                        p.setString(1, status);
                        p.setString(2, id);
                        p.setString(3, node);
                        p.executeUpdate();
                    }
                    return null;
                });
    }

    CompletableFuture<Boolean> resolve(String id, boolean retry) {
        return work(
                () -> {
                    try (PreparedStatement p =
                            prepare(
                                    "UPDATE submissions SET status='CLAIMING',cursor=cursor+? WHERE"
                                            + " id=? AND status='REVIEW'")) {
                        p.setInt(1, retry ? 0 : 1);
                        p.setString(2, id);
                        return p.executeUpdate() == 1;
                    }
                });
    }

    public void close() {
        closed = true;
        worker.shutdown();
    }
}
