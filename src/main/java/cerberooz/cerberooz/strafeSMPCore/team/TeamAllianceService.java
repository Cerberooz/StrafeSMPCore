package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.sql.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Main-thread alliance index, with one durable, canonical row per mutual relationship. */
public final class TeamAllianceService {
    private final JavaPlugin plugin;
    private final Database database;
    private final TeamService teams;
    private final Map<UUID, Set<UUID>> allies = new HashMap<>();
    private final Map<Request, Long> requests = new HashMap<>();
    private final Set<UUID> changing = ConcurrentHashMap.newKeySet();
    private final Set<CompletableFuture<Void>> pendingChanges = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;

    TeamAllianceService(JavaPlugin plugin, Database database, TeamService teams) {
        this.plugin = plugin; this.database = database; this.teams = teams;
    }

    void load() throws Exception {
        List<Request> saved = database.submit(connection -> {
            List<Request> rows = new ArrayList<>();
            try (Statement query = connection.createStatement(); ResultSet rs = query.executeQuery("SELECT team_a,team_b FROM team_allies")) {
                while (rs.next()) rows.add(new Request(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2))));
            }
            return rows;
        }).get(30, TimeUnit.SECONDS);
        allies.clear();
        for (Request pair : saved) if (teams.byId(pair.from) != null && teams.byId(pair.to) != null) index(pair.from, pair.to);
    }

    public boolean areAllied(Team a, Team b) {
        return a != null && b != null && allies.getOrDefault(a.id(), Set.of()).contains(b.id());
    }

    public List<Team> allies(Team team) {
        return allies.getOrDefault(team.id(), Set.of()).stream().map(teams::byId).filter(Objects::nonNull)
            .sorted(Comparator.comparing(t -> TeamFormatting.plain(t.prefix()), String.CASE_INSENSITIVE_ORDER)).toList();
    }

    public boolean changePending(Team team) { return changing.contains(team.id()); }
    public int limit() { return Math.max(0, plugin.getConfig().getInt("teams.max-team-ally", 2)); }

    public void request(Team from, Team to) {
        validate(from, to);
        pruneRequests();
        if (areAllied(from, to)) throw new IllegalArgumentException("already-allied");
        if (allies(from).size() >= limit() || allies(to).size() >= limit()) throw new IllegalArgumentException("ally-limit");
        Request key = new Request(from.id(), to.id());
        if (requests.containsKey(key)) throw new IllegalArgumentException("request-exists");
        if (requests.keySet().stream().filter(r -> r.from.equals(from.id()) || r.to.equals(to.id())).count() >= 20)
            throw new IllegalArgumentException("request-limit");
        long seconds = Math.max(10, Math.min(3600, plugin.getConfig().getLong("teams.ally-request-expiry-seconds", 120)));
        requests.put(key, System.currentTimeMillis() + seconds * 1000L);
    }

    public boolean hasIncoming(Team receiving, Team from) {
        pruneRequests();
        return requests.containsKey(new Request(from.id(), receiving.id()));
    }

    public void decline(Team receiving, Team from) {
        if (!hasIncoming(receiving, from)) throw new IllegalArgumentException("request-expired");
        requests.remove(new Request(from.id(), receiving.id()));
    }

    /** Null actor denotes the admin override; otherwise SQL also verifies the accepting manager. */
    public CompletableFuture<Void> change(Team a, Team b, boolean add, UUID actor) {
        if (stopping) return CompletableFuture.failedFuture(new IllegalStateException("Plugin is shutting down"));
        try {
            validate(a, b);
            if (add && actor != null && !hasIncoming(a, b)) throw new IllegalArgumentException("request-expired");
            if (add && areAllied(a, b)) throw new IllegalArgumentException("already-allied");
            if (!add && !areAllied(a, b)) throw new IllegalArgumentException("not-allied");
        } catch (IllegalArgumentException error) { return CompletableFuture.failedFuture(error); }
        changing.add(a.id()); changing.add(b.id());
        UUID first = a.id().toString().compareTo(b.id().toString()) < 0 ? a.id() : b.id();
        UUID second = first.equals(a.id()) ? b.id() : a.id();
        int maximum = limit();
        CompletableFuture<Void> completed = new CompletableFuture<>();
        pendingChanges.add(completed);
        completed.whenComplete((ignored, error) -> pendingChanges.remove(completed));
        database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lock(connection, first); lock(connection, second);
                if (actor != null) {
                    try (PreparedStatement query = connection.prepareStatement("SELECT role FROM team_members WHERE player_uuid=? AND team_id=?")) {
                        query.setString(1, actor.toString()); query.setString(2, a.id().toString());
                        try (ResultSet rs = query.executeQuery()) {
                            if (!rs.next() || !(rs.getString(1).equals("OWNER") || rs.getString(1).equals("MANAGER")))
                                throw new IllegalArgumentException("permission");
                        }
                    }
                }
                if (add && (count(connection, first) >= maximum || count(connection, second) >= maximum))
                    throw new IllegalArgumentException("ally-limit");
                String sql = add ? "INSERT INTO team_allies(team_a,team_b,created_at) VALUES(?,?,?)"
                    : "DELETE FROM team_allies WHERE team_a=? AND team_b=?";
                try (PreparedStatement update = connection.prepareStatement(sql)) {
                    update.setString(1, first.toString()); update.setString(2, second.toString());
                    if (add) update.setLong(3, System.currentTimeMillis());
                    update.executeUpdate();
                }
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollback) { error.addSuppressed(rollback); }
                throw error;
            }
        }).whenComplete((ignored, error) -> {
            Runnable apply = () -> {
                if (completed.isDone()) return;
                try {
                    if (error == null) {
                        if (add && teams.byId(a.id()) == a && teams.byId(b.id()) == b) index(a.id(), b.id());
                        else unindex(a.id(), b.id());
                        requests.remove(new Request(a.id(), b.id())); requests.remove(new Request(b.id(), a.id()));
                    }
                } catch (Throwable callbackError) {
                    if (error == null) completed.completeExceptionally(callbackError);
                    else error.addSuppressed(callbackError);
                } finally { changing.remove(a.id()); changing.remove(b.id()); }
                if (!completed.isDone()) {
                    if (error == null) completed.complete(null); else completed.completeExceptionally(error);
                }
            };
            if (Bukkit.isPrimaryThread() && !stopping) apply.run();
            else if (stopping || !plugin.isEnabled()) failChange(a.id(), b.id(), completed, error,
                new IllegalStateException("Plugin was disabled before alliance persistence completion"));
            else {
                try { Bukkit.getScheduler().runTask(plugin, apply); }
                catch (Throwable schedulingError) { failChange(a.id(), b.id(), completed, error, schedulingError); }
            }
        });
        return completed;
    }

    void shutdown() {
        stopping = true;
        changing.clear();
        for (CompletableFuture<Void> pending : List.copyOf(pendingChanges))
            pending.completeExceptionally(new IllegalStateException("Plugin is shutting down"));
    }

    private void failChange(UUID first, UUID second, CompletableFuture<Void> completed, Throwable sourceError,
                            Throwable dispatchError) {
        changing.remove(first);
        changing.remove(second);
        Throwable failure = sourceError == null ? dispatchError : sourceError;
        if (sourceError != null && dispatchError != sourceError) failure.addSuppressed(dispatchError);
        completed.completeExceptionally(failure);
    }

    private void validate(Team a, Team b) {
        if (a == null || b == null || teams.byId(a.id()) != a || teams.byId(b.id()) != b) throw new IllegalArgumentException("invalid");
        if (a.id().equals(b.id())) throw new IllegalArgumentException("self-ally");
        if (teams.rosterChangePending(a) || teams.rosterChangePending(b)) throw new IllegalArgumentException("change-pending");
    }

    void removeDeletedTeam(UUID id) {
        for (UUID other : new HashSet<>(allies.getOrDefault(id, Set.of()))) unindex(id, other);
        requests.keySet().removeIf(r -> r.from.equals(id) || r.to.equals(id));
    }

    private void index(UUID a, UUID b) {
        allies.computeIfAbsent(a, ignored -> new HashSet<>()).add(b);
        allies.computeIfAbsent(b, ignored -> new HashSet<>()).add(a);
    }
    private void unindex(UUID a, UUID b) {
        for (UUID id : List.of(a, b)) {
            Set<UUID> values = allies.get(id);
            if (values != null) { values.remove(id.equals(a) ? b : a); if (values.isEmpty()) allies.remove(id); }
        }
    }
    private void pruneRequests() { long now = System.currentTimeMillis(); requests.values().removeIf(expires -> expires <= now); }
    private static void lock(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement("UPDATE teams SET name=name WHERE id=?")) {
            lock.setString(1, id.toString()); lock.executeUpdate();
        }
        try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM teams WHERE id=?")) {
            query.setString(1, id.toString());
            try (ResultSet rs = query.executeQuery()) { if (!rs.next()) throw new IllegalArgumentException("invalid"); }
        }
    }
    private static int count(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT COUNT(*) FROM team_allies WHERE team_a=? OR team_b=?")) {
            query.setString(1, id.toString()); query.setString(2, id.toString());
            try (ResultSet rs = query.executeQuery()) { rs.next(); return rs.getInt(1); }
        }
    }
    private record Request(UUID from, UUID to) {}
}
