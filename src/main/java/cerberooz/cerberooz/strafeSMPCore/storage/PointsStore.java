package cerberooz.cerberooz.strafeSMPCore.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.configuration.file.FileConfiguration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Level;

/** Persists point writes locally before asynchronously delivering them to the central API. */
public final class PointsStore implements AutoCloseable {
    private static final int BATCH_SIZE = 500;
    private static final int MAX_DEAD_LETTERS_SHOWN = 8;
    private static final int OUTBOX_ROW_OVERHEAD_BYTES = 1024;
    private static final long MIN_OUTBOX_BYTES = 1024L * 1024L;
    private static final long MAX_OUTBOX_EVENTS = 1_000_000L;
    private static final long MAX_OUTBOX_BYTES = 4_294_967_296L;
    private static final long MIN_AUDIT_BYTES = 64L * 1024L;
    private static final long MAX_AUDIT_ENTRIES = 250_000L;
    private static final long MAX_AUDIT_BYTES = 536_870_912L;
    private static final int MAX_COUNTER_REPAIR_ATTEMPTS = 4;
    private static final long CAPACITY_WARNING_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final long BASE_RETRY_MILLIS = 5_000L;
    private static final long MAX_RETRY_MILLIS = TimeUnit.MINUTES.toMillis(15);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    private final JavaPlugin plugin;
    private final Database database;
    private final boolean remoteEnabled;
    private final PointsApiClient api;
    private final ScheduledExecutorService worker;
    private final long syncIntervalMillis;
    private volatile String competitiveRegion;
    private volatile String leaderboardRegion;
    private volatile long maxOutboxEvents;
    private volatile long maxOutboxBytes;
    private volatile long maxAuditEntries;
    private volatile long maxAuditBytes;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean workerStarted = new AtomicBoolean();
    private final AtomicBoolean startupReady = new AtomicBoolean();
    private final AtomicBoolean baselineRetryQueued = new AtomicBoolean();
    private final AtomicBoolean requestInFlight = new AtomicBoolean();
    private final AtomicBoolean tickQueued = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong nextRefreshAt = new AtomicLong();
    private final AtomicLong lastOutboxCapacityWarningAt = new AtomicLong();
    private final AtomicLong lastAuditCapacityWarningAt = new AtomicLong();
    private volatile boolean snapshotSeasonKnown;
    private volatile String snapshotSeason;
    private volatile Consumer<List<PointsApiClient.Balance>> balanceListener = ignored -> {};

    public PointsStore(JavaPlugin plugin, Database database, FileConfiguration config) {
        this.plugin = plugin;
        this.database = database;
        this.competitiveRegion = normalizeCompetitiveRegion(plugin.getConfig().getString("competitive.region", "AS"));
        this.leaderboardRegion = normalizeLeaderboardRegion(plugin.getConfig().getString("leaderboard.region", "AS"));
        this.maxOutboxEvents = bounded(config.getLong("points-api.outbox.max-events", 100_000L), 1L, MAX_OUTBOX_EVENTS);
        this.maxOutboxBytes = bounded(config.getLong("points-api.outbox.max-bytes", 268_435_456L), MIN_OUTBOX_BYTES, MAX_OUTBOX_BYTES);
        this.maxAuditEntries = bounded(config.getLong("points-api.outbox.max-audit-entries", 50_000L), 1L, MAX_AUDIT_ENTRIES);
        this.maxAuditBytes = bounded(config.getLong("points-api.outbox.max-audit-bytes", 16_777_216L), MIN_AUDIT_BYTES, MAX_AUDIT_BYTES);
        String baseUrl = config.getString("points-api.base-url", "").trim();
        String apiKey = config.getString("points-api.api-key", "").trim();
        boolean hasBaseUrl = !baseUrl.isEmpty();
        boolean hasApiKey = !apiKey.isEmpty();
        this.remoteEnabled = hasBaseUrl && hasApiKey;
        if (hasBaseUrl != hasApiKey) {
            plugin.getLogger().warning("Points API is disabled because both points-api.base-url and points-api.api-key must be set.");
        }
        if (remoteEnabled) {
            this.api = new PointsApiClient(baseUrl, apiKey, config.getInt("points-api.request-timeout-seconds", 10));
            long interval = config.getLong("points-api.sync-interval-seconds", 60);
            this.syncIntervalMillis = TimeUnit.SECONDS.toMillis(Math.max(30, Math.min(3600, interval)));
            this.worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "StrafeSMPCore-Points-API");
                thread.setDaemon(true);
                return thread;
            });
        } else {
            this.api = null;
            this.syncIntervalMillis = 0;
            this.worker = null;
        }
    }

    public boolean remoteEnabled() { return remoteEnabled; }

    /** True when region authorization is configured and the durable result outbox is ready. */
    public boolean competitiveReady() { return remoteEnabled && startupReady.get() && !closed.get(); }

    /** Returns false when the API key's immutable region disagrees with the configured deployment region. */
    public boolean configuredRegionMatches(String apiRegion) {
        return competitiveRegion != null && competitiveRegion.equals(apiRegion);
    }

    public boolean competitiveRegionConfigured() { return competitiveRegion != null; }

    public String configuredCompetitiveRegion() { return competitiveRegion; }

    /** Read-only region preflight. Missing assignments are allowed and remain unassigned. */
    public CompletableFuture<CompetitiveRegionCheck> checkCompetitiveRegions(Collection<UUID> playerIds) {
        if (!remoteEnabled || closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("Competitive region API is unavailable"));
        List<UUID> ids = validatedPlayerIds(playerIds, 1);
        JsonObject body = new JsonObject();
        JsonArray players = new JsonArray();
        ids.forEach(id -> players.add(id.toString()));
        body.add("playerIds", players);
        return api.post("/v1/competitive-region/check", null, GSON.toJson(body)).thenApply(response -> {
            String region = requiredRegion(response, "region");
            if (!response.has("players") || !response.get("players").isJsonArray()) {
                throw new IllegalStateException("Competitive region API response is missing players");
            }
            Map<UUID, String> assigned = new java.util.HashMap<>();
            Set<UUID> seen = new LinkedHashSet<>();
            for (JsonElement element : response.getAsJsonArray("players")) {
                if (!element.isJsonObject()) throw new IllegalStateException("Competitive region API returned an invalid player row");
                JsonObject row = element.getAsJsonObject();
                UUID id = UUID.fromString(requiredText(row, "playerId"));
                if (!ids.contains(id) || !seen.add(id)) throw new IllegalStateException("Competitive region API returned an unexpected player");
                if (!row.has("region")) throw new IllegalStateException("Competitive region API response omitted a player region");
                if (!row.get("region").isJsonNull()) assigned.put(id, requiredRegion(row, "region"));
            }
            if (seen.size() != ids.size()) throw new IllegalStateException("Competitive region API returned an incomplete player list");
            return new CompetitiveRegionCheck(region, Map.copyOf(assigned));
        });
    }

    /** Atomically assigns any unassigned participants and records an idempotent match claim. */
    public CompletableFuture<CompetitiveMatchClaim> authorizeCompetitiveMatch(UUID matchId, Collection<UUID> playerIds,
                                                                              String subjectType, UUID subjectAId, UUID subjectBId) {
        if (!remoteEnabled || closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("Competitive region API is unavailable"));
        if (matchId == null) return CompletableFuture.failedFuture(new IllegalArgumentException("Match ID is required"));
        if (!("player".equals(subjectType) || "team".equals(subjectType)) || subjectAId == null || subjectBId == null
            || subjectAId.equals(subjectBId) || competitiveRegion == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Competitive match identity or region is invalid"));
        }
        List<UUID> ids = validatedPlayerIds(playerIds, 2);
        if ("player".equals(subjectType) && (!ids.contains(subjectAId) || !ids.contains(subjectBId))) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Solo match subjects must be match participants"));
        }
        JsonObject body = new JsonObject();
        body.addProperty("matchId", matchId.toString());
        body.addProperty("expectedRegion", competitiveRegion);
        body.addProperty("subjectType", subjectType);
        body.addProperty("subjectAId", subjectAId.toString());
        body.addProperty("subjectBId", subjectBId.toString());
        JsonArray players = new JsonArray();
        ids.forEach(id -> players.add(id.toString()));
        body.add("playerIds", players);
        return api.post("/v1/matches/authorize", matchId.toString(), GSON.toJson(body)).handle((response, error) -> {
            if (error != null) {
                Throwable cause = unwrap(error);
                if (cause instanceof PointsApiClient.ApiException apiError) {
                    if (apiError.errorCode().equals("competitive_region_conflict")) {
                        UUID playerId = null;
                        try { if (apiError.playerId() != null) playerId = UUID.fromString(apiError.playerId()); }
                        catch (IllegalArgumentException ignored) { }
                        throw new CompletionException(new CompetitiveRegionMismatchException(
                            playerId, apiError.lockedRegion(), apiError.serverRegion()));
                    }
                    if (apiError.errorCode().equals("competitive_server_region_mismatch")) {
                        throw new CompletionException(new CompetitiveRegionConfigurationMismatchException(
                            competitiveRegion, apiError.serverRegion()));
                    }
                }
                throw new CompletionException(cause);
            }
            if (!response.has("allowed") || !response.get("allowed").isJsonPrimitive()
                || !response.getAsJsonPrimitive("allowed").isBoolean()) {
                throw new CompletionException(new IllegalStateException("Competitive match authorization response is malformed"));
            }
            if (!response.get("allowed").getAsBoolean()) {
                UUID playerId = null;
                try { if (response.has("conflictPlayerId")) playerId = UUID.fromString(response.get("conflictPlayerId").getAsString()); }
                catch (IllegalArgumentException ignored) { }
                String locked = response.has("conflictRegion") ? response.get("conflictRegion").getAsString() : null;
                String server = response.has("region") ? response.get("region").getAsString() : null;
                throw new CompletionException(new CompetitiveRegionMismatchException(playerId, locked, server));
            }
            boolean duplicate = response.has("duplicate") && response.get("duplicate").getAsBoolean();
            String claimedRegion = requiredRegion(response, "region");
            if (!competitiveRegion.equals(claimedRegion)) {
                throw new CompletionException(new IllegalStateException("Competitive match authorization returned an unexpected region"));
            }
            return new CompetitiveMatchClaim(claimedRegion, duplicate);
        });
    }

    private static List<UUID> validatedPlayerIds(Collection<UUID> playerIds, int minimum) {
        if (playerIds == null) throw new IllegalArgumentException("Player IDs are required");
        List<UUID> ids = playerIds.stream().filter(java.util.Objects::nonNull).distinct().sorted().toList();
        if (ids.size() != playerIds.size() || ids.size() < minimum || ids.size() > 1_000) {
            throw new IllegalArgumentException("Competitive player roster must contain " + minimum + " to 1,000 unique player IDs");
        }
        return ids;
    }

    private static String requiredText(JsonObject object, String key) {
        if (!object.has(key) || !object.get(key).isJsonPrimitive() || !object.getAsJsonPrimitive(key).isString()) {
            throw new IllegalStateException("Competitive region API response is missing " + key);
        }
        return object.get(key).getAsString();
    }

    private static String requiredRegion(JsonObject object, String key) {
        String region = requiredText(object, key);
        if (!Set.of("AS", "EU", "NA", "SA", "OC", "AF").contains(region)) {
            throw new IllegalStateException("Competitive region API returned an invalid region");
        }
        return region;
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof java.util.concurrent.ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    public record CompetitiveRegionCheck(String serverRegion, Map<UUID, String> assignedRegions) {
        public String assignedRegion(UUID playerId) { return assignedRegions.get(playerId); }
    }

    public record CompetitiveMatchClaim(String region, boolean duplicate) {}

    public static final class CompetitiveRegionMismatchException extends RuntimeException {
        private final UUID playerId;
        private final String lockedRegion;
        private final String serverRegion;

        public CompetitiveRegionMismatchException(UUID playerId, String lockedRegion, String serverRegion) {
            super("Participant competitive region does not match this server");
            this.playerId = playerId;
            this.lockedRegion = lockedRegion;
            this.serverRegion = serverRegion;
        }
        public UUID playerId() { return playerId; }
        public String lockedRegion() { return lockedRegion; }
        public String serverRegion() { return serverRegion; }
    }

    public static final class CompetitiveRegionConfigurationMismatchException extends RuntimeException {
        private final String configuredRegion;
        private final String apiRegion;

        public CompetitiveRegionConfigurationMismatchException(String configuredRegion, String apiRegion) {
            super("Configured competitive region does not match the points API key region");
            this.configuredRegion = configuredRegion;
            this.apiRegion = apiRegion;
        }
        public String configuredRegion() { return configuredRegion; }
        public String apiRegion() { return apiRegion; }
    }

    public void reloadLeaderboardRegion() {
        // competitive.region identifies this running server and must stay paired
        // with the API key loaded at construction. Changing regions requires restart.
        leaderboardRegion = normalizeLeaderboardRegion(plugin.getConfig().getString("leaderboard.region", "AS"));
    }

    private static String normalizeCompetitiveRegion(String region) {
        if (region == null) return null;
        String normalized = region.trim().toUpperCase(Locale.ROOT);
        return Set.of("AS", "EU", "NA", "SA", "OC", "AF").contains(normalized) ? normalized : null;
    }

    public String currentSeason() {
        if (!snapshotSeasonKnown || snapshotSeason == null) {
            throw new IllegalStateException("The API season is not known yet; refresh tiers before pushing rosters.");
        }
        return snapshotSeason;
    }

    public void setBalanceListener(Consumer<List<PointsApiClient.Balance>> listener) {
        this.balanceListener = listener == null ? ignored -> {} : listener;
    }

    /** Queue insert-only initial balances, then start the retry and reconciliation worker. */
    public CompletableFuture<Void> start(Collection<PointsApiClient.Balance> initialBalances) {
        if (!remoteEnabled) return CompletableFuture.completedFuture(null);
        if (!started.compareAndSet(false, true)) return CompletableFuture.completedFuture(null);
        List<PointsApiClient.Balance> rows = new ArrayList<>(initialBalances);
        return enqueueStartupSnapshot(rows);
    }

    public CompletableFuture<Void> enqueueProfileSnapshot(Collection<PointsApiClient.Balance> balances) {
        if (!remoteEnabled || balances.isEmpty()) return CompletableFuture.completedFuture(null);
        List<PointsApiClient.Balance> rows = new ArrayList<>(balances);
        return database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                for (int i = 0; i < rows.size(); i += BATCH_SIZE) {
                    enqueue(connection, profileRequest(rows.subList(i, Math.min(rows.size(), i + BATCH_SIZE))));
                }
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }).whenComplete((ignored, error) -> {
            if (error == null) wake();
        });
    }

    private CompletableFuture<Void> enqueueStartupSnapshot(List<PointsApiClient.Balance> rows) {
        return database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                repairLegacyOutbox(connection);
                reconcileUsageCountersOnStartup(connection);
                for (int i = 0; i < rows.size(); i += BATCH_SIZE) {
                    enqueue(connection, snapshotRequest(rows.subList(i, Math.min(rows.size(), i + BATCH_SIZE)), false), true);
                }
                enqueue(connection, snapshotImportFinalizeRequest(), true);
                connection.commit();
                startupReady.set(true);
                return null;
            } catch (Exception error) {
                startupReady.set(false);
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }).whenComplete((ignored, error) -> {
            startWorker();
            if (error != null) {
                plugin.getLogger().log(Level.SEVERE, "Could not enqueue the initial points API snapshot; existing outbox events will continue draining, while API-synced balance changes wait for the baseline to fit.", rootCause(error));
                scheduleBaselineRetry(rows);
                return;
            }
            nextRefreshAt.set(0L);
            plugin.getLogger().info("Points API enabled; point writes are saved to a durable local queue before delivery.");
            wake();
        });
    }

    private void startWorker() {
        if (workerStarted.compareAndSet(false, true)) worker.scheduleWithFixedDelay(this::tickSafely, 0, 1, TimeUnit.SECONDS);
    }

    private void scheduleBaselineRetry(List<PointsApiClient.Balance> rows) {
        if (closed.get() || !baselineRetryQueued.compareAndSet(false, true)) return;
        try {
            worker.schedule(() -> {
                baselineRetryQueued.set(false);
                if (closed.get() || startupReady.get()) return;
                enqueueStartupSnapshot(rows);
            }, 30, TimeUnit.SECONDS);
        } catch (RuntimeException ignored) {
            baselineRetryQueued.set(false);
        }
    }

    public void enqueueTeamSeed(Connection connection, PointsApiClient.Balance balance) throws SQLException {
        enqueueInitialBalance(connection, balance);
    }

    public void enqueueInitialBalance(Connection connection, PointsApiClient.Balance balance) throws SQLException {
        if (!remoteEnabled) return;
        requireStartupReady();
        enqueue(connection, snapshotRequest(List.of(balance), true));
    }

    public void enqueueProfile(Connection connection, String subjectType, UUID subjectId, String displayName, String prefix, Integer memberCount) throws SQLException {
        if (!remoteEnabled) return;
        JsonObject row = new JsonObject();
        row.addProperty("subjectType", subjectType);
        row.addProperty("subjectId", subjectId.toString());
        row.addProperty("displayName", displayName == null ? "Unknown" : displayName);
        addNullable(row, "prefix", prefix);
        addNullableInt(row, "memberCount", memberCount);
        addNullable(row, "region", configuredRegion());
        JsonObject body = new JsonObject();
        JsonArray profiles = new JsonArray();
        profiles.add(row);
        body.add("profiles", profiles);
        enqueue(connection, new ApiRequest(UUID.randomUUID().toString(), "/v1/points/profiles", null, GSON.toJson(body)));
    }

    public void enqueueTeamRoster(Connection connection, UUID teamId, String displayName, String prefix, JsonArray members,
                                  String season, long publishedAt) throws SQLException {
        if (!remoteEnabled) return;
        JsonObject row = new JsonObject();
        row.addProperty("subjectType", "team");
        row.addProperty("subjectId", teamId.toString());
        row.addProperty("displayName", displayName == null ? "Unknown" : displayName);
        addNullable(row, "prefix", prefix);
        addNullableInt(row, "memberCount", members.size());
        addNullable(row, "region", configuredRegion());
        row.add("members", members);
        row.addProperty("rosterSeason", season);
        row.addProperty("rosterPublishedAt", publishedAt);
        JsonObject body = new JsonObject();
        JsonArray profiles = new JsonArray();
        profiles.add(row);
        body.add("profiles", profiles);
        enqueue(connection, new ApiRequest(UUID.randomUUID().toString(), "/v1/points/profiles", null, GSON.toJson(body)));
    }

    public void enqueueDelete(Connection connection, UUID eventId, String subjectType, UUID subjectId, String reason) throws SQLException {
        if (!remoteEnabled) return;
        JsonObject body = new JsonObject();
        body.addProperty("subjectType", subjectType);
        body.addProperty("subjectId", subjectId.toString());
        if (reason != null && !reason.isBlank()) body.addProperty("reason", reason);
        enqueue(connection, new ApiRequest(eventId.toString(), "/v1/points/delete", eventId.toString(), GSON.toJson(body)));
    }

    public void enqueueMatch(Connection connection, UUID matchId, String subjectType, UUID subjectAId, UUID subjectBId,
                             UUID winnerId, boolean ranked, long startedAt, long endedAt, int battleSize,
                             int deltaA, int deltaB, String displayA, String prefixA, Integer memberCountA,
                             String displayB, String prefixB, Integer memberCountB) throws SQLException {
        if (!remoteEnabled) return;
        requireStartupReady();
        JsonObject body = new JsonObject();
        body.addProperty("matchId", matchId.toString());
        body.addProperty("subjectType", subjectType);
        body.addProperty("subjectAId", subjectAId.toString());
        body.addProperty("subjectBId", subjectBId.toString());
        if (winnerId == null) body.add("winnerId", JsonNull.INSTANCE); else body.addProperty("winnerId", winnerId.toString());
        body.addProperty("ranked", ranked);
        body.addProperty("startedAt", startedAt);
        body.addProperty("endedAt", endedAt);
        body.addProperty("durationSeconds", (int) Math.max(0L, (endedAt - startedAt) / 1000L));
        if (subjectType.equals("team")) body.addProperty("battleSize", battleSize);
        body.addProperty("deltaA", deltaA);
        body.addProperty("deltaB", deltaB);
        body.add("displayA", displayProfile(displayA, prefixA, memberCountA));
        body.add("displayB", displayProfile(displayB, prefixB, memberCountB));
        enqueue(connection, new ApiRequest(matchId.toString(), "/v1/matches/settle", matchId.toString(), GSON.toJson(body)));
    }

    public CompletableFuture<QueueStatus> queueStatus() {
        return database.submit(connection -> {
            int pending;
            int dead;
            int discarded;
            long oldest;
            UsageState usage = reconcileUsageCounters(connection);
            boolean countersRepaired = usage.countersRepaired();
            try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                "SELECT SUM(CASE WHEN status='pending' THEN 1 ELSE 0 END),"
                    + "SUM(CASE WHEN status='dead' THEN 1 ELSE 0 END),SUM(CASE WHEN status='discarded' THEN 1 ELSE 0 END),"
                    + "MIN(CASE WHEN status IN ('pending','dead') THEN created_at END) FROM points_api_outbox")) {
                if (!rows.next()) throw new SQLException("Could not read points API queue status");
                pending = rows.getInt(1);
                dead = rows.getInt(2);
                discarded = rows.getInt(3);
                oldest = rows.getLong(4);
            }
            String lastError = null;
            try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                "SELECT last_error FROM points_api_outbox WHERE last_error IS NOT NULL ORDER BY sequence_id DESC LIMIT 1")) {
                if (rows.next()) lastError = rows.getString(1);
            }
            List<DeadLetter> deadLetters = new ArrayList<>();
            try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                "SELECT event_id,path,last_error,created_at FROM points_api_outbox WHERE status='dead' ORDER BY sequence_id LIMIT " + MAX_DEAD_LETTERS_SHOWN)) {
                while (rows.next()) deadLetters.add(new DeadLetter(rows.getString(1), rows.getString(2), rows.getString(3), rows.getLong(4)));
            }
            return new QueueStatus(remoteEnabled, pending, dead, discarded, oldest, usage.outboxEvents(), usage.outboxBytes(),
                usage.maxOutboxEvents(), usage.maxOutboxBytes(), usage.auditEntries(), usage.auditBytes(), usage.maxAuditEntries(),
                usage.maxAuditBytes(), lastError, List.copyOf(deadLetters), countersRepaired,
                usage.lastCapacityChangeBy(), usage.lastCapacityChangeReason(), usage.lastCapacityChangeAt());
        });
    }

    public CompletableFuture<ResolutionResult> resolveDeadLetter(UUID eventId, String action, String actor, String reason) {
        if (!remoteEnabled) return CompletableFuture.failedFuture(new IllegalStateException("Points API is not configured"));
        if (!"retry".equals(action) && !"discard".equals(action)) return CompletableFuture.failedFuture(new IllegalArgumentException("Resolution must be retry or discard"));
        String normalizedReason = reason == null ? "" : reason.replaceAll("[\\p{Cntrl}]", " ").trim();
        String normalizedActor = actor == null || actor.isBlank() ? "unknown" : actor.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (normalizedReason.isBlank() || normalizedReason.length() > 255) return CompletableFuture.failedFuture(new IllegalArgumentException("A resolution reason of 1 to 255 characters is required"));
        if (normalizedActor.length() > 64) normalizedActor = normalizedActor.substring(0, 64);
        String finalActor = normalizedActor;
        return database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                String payload;
                try (PreparedStatement query = connection.prepareStatement("SELECT payload FROM points_api_outbox WHERE event_id=? AND status='dead'")) {
                    query.setString(1, eventId.toString());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) throw new IllegalArgumentException("No dead letter exists for event " + eventId);
                        payload = row.getString(1);
                    }
                }
                insertAudit(connection, eventId.toString(), action, finalActor, normalizedReason, payload);
                String status = action.equals("retry") ? "pending" : "discarded";
                try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE points_api_outbox SET status=?,attempts=0,next_attempt_at=?,last_error=CASE WHEN ?='pending' THEN NULL ELSE last_error END WHERE event_id=? AND status='dead'")) {
                    update.setString(1, status);
                    update.setLong(2, System.currentTimeMillis());
                    update.setString(3, status);
                    update.setString(4, eventId.toString());
                    if (update.executeUpdate() != 1) throw new SQLException("Dead letter changed while it was being resolved");
                }
                connection.commit();
                plugin.getLogger().warning("Points API event " + eventId + " was explicitly " + action + " by " + finalActor + ": " + normalizedReason);
                wake();
                return new ResolutionResult(eventId, action);
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
    }

    /** Raise persisted capacity limits without deleting queue or audit records or restarting the plugin. */
    public CompletableFuture<CapacityLimits> raiseCapacity(CapacityLimits requested, String actor, String reason) {
        if (!remoteEnabled) return CompletableFuture.failedFuture(new IllegalStateException("Points API is not configured"));
        if (requested == null) return CompletableFuture.failedFuture(new IllegalArgumentException("Capacity limits are required"));
        if (requested.maxEvents() < 1 || requested.maxEvents() > MAX_OUTBOX_EVENTS
            || requested.maxBytes() < MIN_OUTBOX_BYTES || requested.maxBytes() > MAX_OUTBOX_BYTES
            || requested.maxAuditEntries() < 1 || requested.maxAuditEntries() > MAX_AUDIT_ENTRIES
            || requested.maxAuditBytes() < MIN_AUDIT_BYTES || requested.maxAuditBytes() > MAX_AUDIT_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Requested limits are outside the supported bounded range"));
        }
        String normalizedReason = reason == null ? "" : reason.replaceAll("[\\p{Cntrl}]", " ").trim();
        String normalizedActor = actor == null || actor.isBlank() ? "unknown" : actor.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (normalizedReason.isBlank() || normalizedReason.length() > 255) return CompletableFuture.failedFuture(new IllegalArgumentException("A capacity change reason of 1 to 255 characters is required"));
        if (normalizedActor.length() > 64) normalizedActor = normalizedActor.substring(0, 64);
        String finalActor = normalizedActor;
        return database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                UsageState current = reconcileUsageCounters(connection);
                if (requested.maxEvents() < current.maxOutboxEvents() || requested.maxBytes() < current.maxOutboxBytes()
                    || requested.maxAuditEntries() < current.maxAuditEntries() || requested.maxAuditBytes() < current.maxAuditBytes()) {
                    throw new IllegalArgumentException("Capacity changes may only raise limits; current limits are " + current.maxOutboxEvents()
                        + "," + current.maxOutboxBytes() + "," + current.maxAuditEntries() + "," + current.maxAuditBytes());
                }
                if (requested.maxEvents() == current.maxOutboxEvents() && requested.maxBytes() == current.maxOutboxBytes()
                    && requested.maxAuditEntries() == current.maxAuditEntries() && requested.maxAuditBytes() == current.maxAuditBytes()) {
                    throw new IllegalArgumentException("At least one capacity limit must increase");
                }
                if (requested.maxEvents() < current.outboxEvents() || requested.maxBytes() < current.outboxBytes()
                    || requested.maxAuditEntries() < current.auditEntries() || requested.maxAuditBytes() < current.auditBytes()) {
                    throw new IllegalArgumentException("Requested limits must remain above current stored usage");
                }
                long changedAt = System.currentTimeMillis();
                try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE points_api_usage SET max_outbox_events=?,max_outbox_bytes=?,max_audit_entries=?,max_audit_bytes=?,last_capacity_change_by=?,last_capacity_change_reason=?,last_capacity_change_at=?,revision=revision+1 "
                        + "WHERE id=1 AND revision=? AND outbox_events=? AND outbox_bytes=? AND audit_entries=? AND audit_bytes=? "
                        + "AND max_outbox_events=? AND max_outbox_bytes=? AND max_audit_entries=? AND max_audit_bytes=? "
                        + "AND outbox_events<=? AND outbox_bytes<=? AND audit_entries<=? AND audit_bytes<=?")) {
                    update.setLong(1, requested.maxEvents());
                    update.setLong(2, requested.maxBytes());
                    update.setLong(3, requested.maxAuditEntries());
                    update.setLong(4, requested.maxAuditBytes());
                    update.setString(5, finalActor);
                    update.setString(6, normalizedReason);
                    update.setLong(7, changedAt);
                    update.setLong(8, current.revision());
                    update.setLong(9, current.outboxEvents());
                    update.setLong(10, current.outboxBytes());
                    update.setLong(11, current.auditEntries());
                    update.setLong(12, current.auditBytes());
                    update.setLong(13, current.maxOutboxEvents());
                    update.setLong(14, current.maxOutboxBytes());
                    update.setLong(15, current.maxAuditEntries());
                    update.setLong(16, current.maxAuditBytes());
                    update.setLong(17, requested.maxEvents());
                    update.setLong(18, requested.maxBytes());
                    update.setLong(19, requested.maxAuditEntries());
                    update.setLong(20, requested.maxAuditBytes());
                    if (update.executeUpdate() != 1) throw new SQLException("Points API usage or limits changed concurrently; inspect queue status and retry the capacity raise");
                }
                connection.commit();
                maxOutboxEvents = requested.maxEvents();
                maxOutboxBytes = requested.maxBytes();
                maxAuditEntries = requested.maxAuditEntries();
                maxAuditBytes = requested.maxAuditBytes();
                plugin.getLogger().warning("Points API capacity raised by " + finalActor + " (events=" + requested.maxEvents()
                    + ", bytes=" + requested.maxBytes() + ", auditEntries=" + requested.maxAuditEntries() + ", auditBytes="
                    + requested.maxAuditBytes() + "): " + normalizedReason);
                return requested;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
    }

    /** Pull selected authoritative API balances now, refusing to overwrite queued local events. */
    public CompletableFuture<Void> refreshNow(Set<String> subjectTypes) {
        if (!remoteEnabled) return CompletableFuture.failedFuture(new IllegalStateException("Points API is not configured"));
        Set<String> types = Set.copyOf(subjectTypes);
        if (types.isEmpty() || types.stream().anyMatch(type -> !type.equals("team") && !type.equals("player"))) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Refresh requires team and/or player points"));
        }
        if (!requestInFlight.compareAndSet(false, true)) return CompletableFuture.failedFuture(new IllegalStateException("A points API request is already in progress"));
        return database.submit(connection -> hasOutboxRows(connection, types)).thenCompose(pending -> {
            if (pending) return CompletableFuture.failedFuture(new IllegalStateException("Resolve or drain queued point events for these subjects before refreshing"));
            return fetchSnapshots(types).thenCompose(batch -> applySnapshotChunk(batch.balances(), 0, types)
                .thenApply(applied -> {
                    if (applied) pinSnapshotSeason(batch.currentSeason());
                    return applied;
                }))
                .thenCompose(applied -> applied ? CompletableFuture.<Void>completedFuture(null)
                    : CompletableFuture.<Void>failedFuture(new IllegalStateException("A point event was queued during refresh; refresh again after it drains")));
        }).whenComplete((ignored, error) -> requestInFlight.set(false));
    }

    private ApiRequest snapshotRequest(List<PointsApiClient.Balance> balances, boolean createMissing) {
        JsonObject body = new JsonObject();
        JsonArray rows = new JsonArray();
        for (PointsApiClient.Balance balance : balances) {
            JsonObject row = new JsonObject();
            row.addProperty("subjectType", balance.subjectType());
            row.addProperty("subjectId", balance.subjectId().toString());
            row.addProperty("points", balance.points());
            row.addProperty("wins", balance.wins());
            row.addProperty("losses", balance.losses());
            addNullable(row, "displayName", balance.displayName() == null ? "Unknown" : balance.displayName());
            addNullable(row, "prefix", balance.prefix());
            addNullableInt(row, "memberCount", balance.memberCount());
            rows.add(row);
        }
        body.add("balances", rows);
        body.addProperty("createMissing", createMissing);
        return new ApiRequest(UUID.randomUUID().toString(), "/v1/points/snapshot", null, GSON.toJson(body));
    }

    private ApiRequest snapshotImportFinalizeRequest() {
        return new ApiRequest(UUID.randomUUID().toString(), "/v1/points/snapshot/finalize", null, "{}");
    }

    private ApiRequest profileRequest(List<PointsApiClient.Balance> balances) {
        JsonObject body = new JsonObject();
        JsonArray rows = new JsonArray();
        for (PointsApiClient.Balance balance : balances) {
            JsonObject row = new JsonObject();
            row.addProperty("subjectType", balance.subjectType());
            row.addProperty("subjectId", balance.subjectId().toString());
            addNullable(row, "displayName", balance.displayName() == null ? "Unknown" : balance.displayName());
            addNullable(row, "prefix", balance.prefix());
            addNullableInt(row, "memberCount", balance.memberCount());
            addNullable(row, "region", configuredRegion());
            rows.add(row);
        }
        body.add("profiles", rows);
        return new ApiRequest(UUID.randomUUID().toString(), "/v1/points/profiles", null, GSON.toJson(body));
    }

    private String configuredRegion() {
        return leaderboardRegion;
    }

    private String normalizeLeaderboardRegion(String region) {
        if (region == null || region.isBlank()) return null;
        String normalized = region.trim().toUpperCase(java.util.Locale.ROOT);
        if (Set.of("AS", "EU", "NA", "SA", "OC", "AF").contains(normalized)) return normalized;
        plugin.getLogger().warning("Invalid leaderboard.region '" + region + "'; region badges are omitted. Use AS, EU, NA, SA, OC, AF, or empty.");
        return null;
    }

    private static JsonObject displayProfile(String name, String prefix, Integer memberCount) {
        JsonObject display = new JsonObject();
        display.addProperty("displayName", name == null ? "Unknown" : name);
        addNullable(display, "prefix", prefix);
        addNullableInt(display, "memberCount", memberCount);
        return display;
    }

    private static void addNullable(JsonObject object, String key, String value) {
        if (value == null) object.add(key, JsonNull.INSTANCE); else object.addProperty(key, value);
    }

    private static void addNullableInt(JsonObject object, String key, Integer value) {
        if (value == null) object.add(key, JsonNull.INSTANCE); else object.addProperty(key, value);
    }

    private void enqueue(Connection connection, ApiRequest request) throws SQLException {
        enqueue(connection, request, false);
    }

    private void enqueue(Connection connection, ApiRequest request, boolean startupSnapshot) throws SQLException {
        if (connection.getAutoCommit()) throw new SQLException("Points API outbox changes must share the caller's point-data transaction");
        if (!startupSnapshot) requireStartupReady();
        List<Dependency> dependencies = dependencies(request);
        long storageBytes = outboxStorageEstimate(request, dependencies.size());
        UsageState usage = ensureUsageCounters(connection);
        maybeWarnOutboxCapacity(usage.outboxEvents(), usage.outboxBytes(), usage.maxOutboxEvents(), usage.maxOutboxBytes(), storageBytes);
        reserveOutboxUsage(connection, storageBytes);
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO points_api_outbox(event_id,path,idempotency_key,payload,storage_bytes,scope_version,status,attempts,next_attempt_at,created_at,last_error) VALUES(?,?,?,?,?,1,'pending',0,?,?,NULL)")) {
            insert.setString(1, request.eventId());
            insert.setString(2, request.path());
            if (request.idempotencyKey() == null) insert.setNull(3, Types.VARCHAR); else insert.setString(3, request.idempotencyKey());
            insert.setString(4, request.payload());
            insert.setLong(5, storageBytes);
            long now = System.currentTimeMillis();
            insert.setLong(6, now);
            insert.setLong(7, now);
            insert.executeUpdate();
        }
        long sequenceId;
        try (PreparedStatement query = connection.prepareStatement("SELECT sequence_id FROM points_api_outbox WHERE event_id=?")) {
            query.setString(1, request.eventId());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("Could not read the inserted points API event sequence");
                sequenceId = row.getLong(1);
            }
        }
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO points_api_outbox_dependencies(sequence_id,subject_type,subject_id) VALUES(?,?,?)")) {
            for (Dependency dependency : dependencies) {
                insert.setLong(1, sequenceId);
                insert.setString(2, dependency.subjectType());
                insert.setString(3, dependency.subjectId());
                insert.addBatch();
            }
            insert.executeBatch();
        }
        wake();
    }

    private static List<Dependency> dependencies(ApiRequest request) throws SQLException {
        JsonObject body;
        try { body = JsonParser.parseString(request.payload()).getAsJsonObject(); }
        catch (RuntimeException error) { throw new SQLException("Could not index malformed points API outbox data", error); }
        LinkedHashSet<Dependency> result = new LinkedHashSet<>();
        try {
            if (request.path().equals("/v1/matches/settle")) {
                addDependency(result, body.get("subjectType").getAsString(), body.get("subjectAId").getAsString());
                addDependency(result, body.get("subjectType").getAsString(), body.get("subjectBId").getAsString());
            } else if (request.path().equals("/v1/points/bulk")) {
                String type = body.get("subjectType").getAsString();
                validateSubjectType(type);
                result.add(new Dependency(type, "*"));
            } else if (request.path().equals("/v1/points/adjust") || request.path().equals("/v1/points/set")
                || request.path().equals("/v1/points/delete")) {
                addDependency(result, body.get("subjectType").getAsString(), body.get("subjectId").getAsString());
            } else if (request.path().equals("/v1/points/profiles")) {
                for (var row : body.getAsJsonArray("profiles")) {
                    JsonObject profile = row.getAsJsonObject();
                    addDependency(result, profile.get("subjectType").getAsString(), profile.get("subjectId").getAsString());
                }
            } else if (request.path().equals("/v1/points/snapshot")) {
                for (var row : body.getAsJsonArray("balances")) {
                    JsonObject balance = row.getAsJsonObject();
                    addDependency(result, balance.get("subjectType").getAsString(), balance.get("subjectId").getAsString());
                }
            } else if (request.path().equals("/v1/points/snapshot/finalize")) {
                result.add(new Dependency("team", "*"));
                result.add(new Dependency("player", "*"));
            } else throw new IllegalArgumentException("Unsupported points API outbox route");
        } catch (RuntimeException error) {
            throw new SQLException("Could not derive subject dependencies for points API event " + request.eventId(), error);
        }
        if (result.isEmpty()) throw new SQLException("Points API outbox event has no subject dependencies");
        return List.copyOf(result);
    }

    private static void addDependency(Set<Dependency> result, String subjectType, String subjectId) {
        validateSubjectType(subjectType);
        UUID.fromString(subjectId);
        result.add(new Dependency(subjectType, subjectId));
    }

    private static void validateSubjectType(String subjectType) {
        if (!subjectType.equals("team") && !subjectType.equals("player")) throw new IllegalArgumentException("Unknown points API subject type");
    }

    private static long outboxStorageEstimate(ApiRequest request, int dependencyCount) {
        long payloadBytes = request.payload().getBytes(StandardCharsets.UTF_8).length;
        long identityBytes = request.path().getBytes(StandardCharsets.UTF_8).length
            + (request.idempotencyKey() == null ? 0 : request.idempotencyKey().getBytes(StandardCharsets.UTF_8).length);
        return OUTBOX_ROW_OVERHEAD_BYTES + payloadBytes * 2L + identityBytes + dependencyCount * 64L;
    }

    private void insertAudit(Connection connection, String eventId, String action, String actor, String reason, String payload) throws SQLException {
        if (connection.getAutoCommit()) throw new SQLException("Points API audit changes must share the caller's database transaction");
        long auditSize = auditStorageEstimate(action, actor, reason);
        UsageState usage = ensureUsageCounters(connection);
        maybeWarnAuditCapacity(usage.auditEntries(), usage.auditBytes(), usage.maxAuditEntries(), usage.maxAuditBytes(), auditSize);
        reserveAuditUsage(connection, auditSize);
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO points_api_outbox_audit(event_id,action,actor,reason,payload_sha256,storage_bytes,created_at) VALUES(?,?,?,?,?,?,?)")) {
            insert.setString(1, eventId);
            insert.setString(2, action);
            insert.setString(3, actor);
            insert.setString(4, reason);
            insert.setString(5, sha256(payload));
            insert.setLong(6, auditSize);
            insert.setLong(7, System.currentTimeMillis());
            insert.executeUpdate();
        }
    }

    private static long auditStorageEstimate(String action, String actor, String reason) {
        return 512L + action.getBytes(StandardCharsets.UTF_8).length + actor.getBytes(StandardCharsets.UTF_8).length
            + reason.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String sha256(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte part : hash) result.append(String.format(Locale.ROOT, "%02x", part));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private void requireStartupReady() throws SQLException {
        if (remoteEnabled && started.get() && !startupReady.get()) {
            throw new SQLException("Points API startup balance snapshot is not queued yet; retry this point change after the outbox frees capacity");
        }
    }

    private void repairLegacyOutbox(Connection connection) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT sequence_id,event_id,path,idempotency_key,payload FROM points_api_outbox WHERE scope_version<1 OR storage_bytes=0 ORDER BY sequence_id");
             ResultSet rows = query.executeQuery();
             PreparedStatement dependencyInsert = connection.prepareStatement(
                "INSERT INTO points_api_outbox_dependencies(sequence_id,subject_type,subject_id) VALUES(?,?,?)");
             PreparedStatement update = connection.prepareStatement(
                "UPDATE points_api_outbox SET storage_bytes=?,scope_version=1 WHERE sequence_id=?")) {
            while (rows.next()) {
                long sequenceId = rows.getLong(1);
                ApiRequest request = new ApiRequest(rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5));
                List<Dependency> scopes = dependencies(request);
                for (Dependency dependency : scopes) {
                    dependencyInsert.setLong(1, sequenceId);
                    dependencyInsert.setString(2, dependency.subjectType());
                    dependencyInsert.setString(3, dependency.subjectId());
                    dependencyInsert.addBatch();
                }
                try (PreparedStatement clearDependencies = connection.prepareStatement("DELETE FROM points_api_outbox_dependencies WHERE sequence_id=?")) {
                    clearDependencies.setLong(1, sequenceId);
                    clearDependencies.executeUpdate();
                }
                dependencyInsert.executeBatch();
                update.setLong(1, outboxStorageEstimate(request, scopes.size()));
                update.setLong(2, sequenceId);
                update.executeUpdate();
            }
        }
    }

    private void reconcileUsageCountersOnStartup(Connection connection) throws SQLException {
        UsageState stored = ensureUsageCounters(connection);
        ActualUsage actual = actualUsage(connection);
        long configuredOutboxEvents = bounded(Math.max(stored.maxOutboxEvents(), maxOutboxEvents), 1L, MAX_OUTBOX_EVENTS);
        long configuredOutboxBytes = bounded(Math.max(stored.maxOutboxBytes(), maxOutboxBytes), MIN_OUTBOX_BYTES, MAX_OUTBOX_BYTES);
        long configuredAuditEntries = bounded(Math.max(stored.maxAuditEntries(), maxAuditEntries), 1L, MAX_AUDIT_ENTRIES);
        long configuredAuditBytes = bounded(Math.max(stored.maxAuditBytes(), maxAuditBytes), MIN_AUDIT_BYTES, MAX_AUDIT_BYTES);
        boolean drifted = !stored.matches(actual);
        boolean limitsChanged = configuredOutboxEvents != stored.maxOutboxEvents() || configuredOutboxBytes != stored.maxOutboxBytes()
            || configuredAuditEntries != stored.maxAuditEntries() || configuredAuditBytes != stored.maxAuditBytes();
        if (drifted || limitsChanged) {
            long changedAt = limitsChanged ? System.currentTimeMillis() : 0L;
            if (!compareAndSwapUsageCounters(connection, stored, actual, configuredOutboxEvents, configuredOutboxBytes,
                configuredAuditEntries, configuredAuditBytes, limitsChanged, changedAt)) {
                throw new SQLException("Points API usage changed during startup reconciliation; the startup snapshot will retry without replacing newer counters");
            }
            stored = new UsageState(actual.outboxEvents(), actual.outboxBytes(), actual.auditEntries(), actual.auditBytes(),
                configuredOutboxEvents, configuredOutboxBytes, configuredAuditEntries, configuredAuditBytes,
                limitsChanged ? "database.yml" : stored.lastCapacityChangeBy(),
                limitsChanged ? "Configured limits raised during startup" : stored.lastCapacityChangeReason(),
                limitsChanged ? changedAt : stored.lastCapacityChangeAt(), stored.revision() + 1L, false);
        }
        if (limitsChanged) {
            plugin.getLogger().info("Raised persisted points API capacity to the higher limits configured in database.yml.");
        }
        maxOutboxEvents = configuredOutboxEvents;
        maxOutboxBytes = configuredOutboxBytes;
        maxAuditEntries = configuredAuditEntries;
        maxAuditBytes = configuredAuditBytes;
        if (drifted) plugin.getLogger().warning("Reconciled points API outbox/audit usage counters from persisted rows during startup.");
    }

    /** Ensures a counter row exists; old outbox rows are counted once before first use. */
    private UsageState ensureUsageCounters(Connection connection) throws SQLException {
        UsageState existing = readUsageState(connection);
        if (existing != null) return existing;
        ActualUsage actual = actualUsage(connection);
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO points_api_usage(id,outbox_events,outbox_bytes,audit_entries,audit_bytes,max_outbox_events,max_outbox_bytes,max_audit_entries,max_audit_bytes,counter_version,revision) VALUES(1,?,?,?,?,?,?,?,?,1,0)")) {
            insert.setLong(1, actual.outboxEvents());
            insert.setLong(2, actual.outboxBytes());
            insert.setLong(3, actual.auditEntries());
            insert.setLong(4, actual.auditBytes());
            insert.setLong(5, maxOutboxEvents);
            insert.setLong(6, maxOutboxBytes);
            insert.setLong(7, maxAuditEntries);
            insert.setLong(8, maxAuditBytes);
            insert.executeUpdate();
        } catch (SQLException insertError) {
            UsageState concurrentlyCreated = readUsageState(connection);
            if (concurrentlyCreated == null) throw insertError;
            return concurrentlyCreated;
        }
        plugin.getLogger().info("Initialized points API usage counters from existing outbox and audit rows.");
        return new UsageState(actual.outboxEvents(), actual.outboxBytes(), actual.auditEntries(), actual.auditBytes(),
            maxOutboxEvents, maxOutboxBytes, maxAuditEntries, maxAuditBytes, null, null, 0L, 0L, false);
    }

    private static UsageState readUsageState(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery(
            "SELECT outbox_events,outbox_bytes,audit_entries,audit_bytes,max_outbox_events,max_outbox_bytes,max_audit_entries,max_audit_bytes,last_capacity_change_by,last_capacity_change_reason,last_capacity_change_at,revision FROM points_api_usage WHERE id=1")) {
            if (!row.next()) return null;
            return new UsageState(row.getLong(1), row.getLong(2), row.getLong(3), row.getLong(4), row.getLong(5), row.getLong(6),
                row.getLong(7), row.getLong(8), row.getString(9), row.getString(10), row.getLong(11), row.getLong(12), false);
        }
    }

    private static ActualUsage actualUsage(Connection connection) throws SQLException {
        long events;
        long bytes;
        try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery(
            "SELECT COUNT(*),COALESCE(SUM(storage_bytes),0) FROM points_api_outbox")) {
            if (!row.next()) throw new SQLException("Could not count points API outbox usage");
            events = row.getLong(1);
            bytes = row.getLong(2);
        }
        long auditEntries;
        long auditBytes;
        try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery(
            "SELECT COUNT(*),COALESCE(SUM(storage_bytes),0) FROM points_api_outbox_audit")) {
            if (!row.next()) throw new SQLException("Could not count points API audit usage");
            auditEntries = row.getLong(1);
            auditBytes = row.getLong(2);
        }
        return new ActualUsage(events, bytes, auditEntries, auditBytes);
    }

    private UsageState reconcileUsageCounters(Connection connection) throws SQLException {
        int attempts = connection.getAutoCommit() ? MAX_COUNTER_REPAIR_ATTEMPTS : 1;
        for (int attempt = 0; attempt < attempts; attempt++) {
            UsageState stored = ensureUsageCounters(connection);
            ActualUsage actual = actualUsage(connection);
            if (stored.matches(actual)) {
                return new UsageState(actual.outboxEvents(), actual.outboxBytes(), actual.auditEntries(), actual.auditBytes(),
                    stored.maxOutboxEvents(), stored.maxOutboxBytes(), stored.maxAuditEntries(), stored.maxAuditBytes(),
                    stored.lastCapacityChangeBy(), stored.lastCapacityChangeReason(), stored.lastCapacityChangeAt(), stored.revision(), false);
            }
            if (compareAndSwapUsageCounters(connection, stored, actual, stored.maxOutboxEvents(), stored.maxOutboxBytes(),
                stored.maxAuditEntries(), stored.maxAuditBytes(), false, 0L)) {
                plugin.getLogger().warning("Points API usage counters disagreed with stored rows; rebuilt them from the outbox and audit tables.");
                return new UsageState(actual.outboxEvents(), actual.outboxBytes(), actual.auditEntries(), actual.auditBytes(),
                    stored.maxOutboxEvents(), stored.maxOutboxBytes(), stored.maxAuditEntries(), stored.maxAuditBytes(),
                    stored.lastCapacityChangeBy(), stored.lastCapacityChangeReason(), stored.lastCapacityChangeAt(), stored.revision() + 1L, true);
            }
            if (!connection.getAutoCommit()) break;
        }
        throw new SQLException("Points API usage changed during reconciliation; counters were left untouched, retry the operation");
    }

    private static boolean compareAndSwapUsageCounters(Connection connection, UsageState expected, ActualUsage actual,
                                                       long maxOutboxEvents, long maxOutboxBytes,
                                                       long maxAuditEntries, long maxAuditBytes,
                                                       boolean recordConfiguredCapacityRaise, long changedAt) throws SQLException {
        String capacityAudit = recordConfiguredCapacityRaise
            ? ",last_capacity_change_by='database.yml',last_capacity_change_reason='Configured limits raised during startup',last_capacity_change_at=?"
            : "";
        String sql = "UPDATE points_api_usage SET outbox_events=?,outbox_bytes=?,audit_entries=?,audit_bytes=?,"
            + "max_outbox_events=?,max_outbox_bytes=?,max_audit_entries=?,max_audit_bytes=?,counter_version=1,revision=revision+1"
            + capacityAudit + " WHERE id=1 AND revision=? AND outbox_events=? AND outbox_bytes=? AND audit_entries=? AND audit_bytes=?"
            + " AND max_outbox_events=? AND max_outbox_bytes=? AND max_audit_entries=? AND max_audit_bytes=?";
        try (PreparedStatement update = connection.prepareStatement(sql)) {
            update.setLong(1, actual.outboxEvents());
            update.setLong(2, actual.outboxBytes());
            update.setLong(3, actual.auditEntries());
            update.setLong(4, actual.auditBytes());
            update.setLong(5, maxOutboxEvents);
            update.setLong(6, maxOutboxBytes);
            update.setLong(7, maxAuditEntries);
            update.setLong(8, maxAuditBytes);
            int parameter = 9;
            if (recordConfiguredCapacityRaise) update.setLong(parameter++, changedAt);
            update.setLong(parameter++, expected.revision());
            update.setLong(parameter++, expected.outboxEvents());
            update.setLong(parameter++, expected.outboxBytes());
            update.setLong(parameter++, expected.auditEntries());
            update.setLong(parameter++, expected.auditBytes());
            update.setLong(parameter++, expected.maxOutboxEvents());
            update.setLong(parameter++, expected.maxOutboxBytes());
            update.setLong(parameter++, expected.maxAuditEntries());
            update.setLong(parameter, expected.maxAuditBytes());
            return update.executeUpdate() == 1;
        }
    }

    private static void reserveOutboxUsage(Connection connection, long storageBytes) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE points_api_usage SET outbox_events=outbox_events+1,outbox_bytes=outbox_bytes+?,revision=revision+1 "
                + "WHERE id=1 AND outbox_events<max_outbox_events AND outbox_bytes<=max_outbox_bytes-?")) {
            update.setLong(1, storageBytes);
            update.setLong(2, storageBytes);
            if (update.executeUpdate() == 1) return;
        }
        UsageState latest = readUsageState(connection);
        if (latest == null) throw new SQLException("Points API usage counters are missing during outbox reservation");
        throw outboxCapacityException(latest);
    }

    private static OutboxCapacityException outboxCapacityException(UsageState usage) {
        return new OutboxCapacityException("Points API outbox capacity reached (" + usage.outboxEvents() + "/" + usage.maxOutboxEvents()
            + " events, " + usage.outboxBytes() + "/" + usage.maxOutboxBytes() + " estimated bytes); no point or match change was committed");
    }

    private static void decrementOutboxUsage(Connection connection, long storageBytes) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE points_api_usage SET outbox_events=outbox_events-1,outbox_bytes=outbox_bytes-?,revision=revision+1 WHERE id=1 AND outbox_events>0 AND outbox_bytes>=?")) {
            update.setLong(1, storageBytes);
            update.setLong(2, storageBytes);
            if (update.executeUpdate() != 1) throw new SQLException("Points API outbox usage counters are inconsistent; inspect queue status to repair them");
        }
    }

    private static void reserveAuditUsage(Connection connection, long storageBytes) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE points_api_usage SET audit_entries=audit_entries+1,audit_bytes=audit_bytes+?,revision=revision+1 "
                + "WHERE id=1 AND audit_entries<max_audit_entries AND audit_bytes<=max_audit_bytes-?")) {
            update.setLong(1, storageBytes);
            update.setLong(2, storageBytes);
            if (update.executeUpdate() == 1) return;
        }
        throw auditCapacityException();
    }

    private static SQLException auditCapacityException() {
        return new SQLException("Points API resolution audit is at capacity; raise the runtime limits with `/strafe tiers queue raise` before resolving another event");
    }

    private void maybeWarnOutboxCapacity(long events, long bytes, long maxEvents, long maxBytes, long addedBytes) {
        if (events + 1 < maxEvents * 4L / 5L && bytes + addedBytes < maxBytes * 4L / 5L) return;
        long now = System.currentTimeMillis();
        long previous = lastOutboxCapacityWarningAt.get();
        if (now - previous < CAPACITY_WARNING_INTERVAL_MILLIS || !lastOutboxCapacityWarningAt.compareAndSet(previous, now)) return;
        plugin.getLogger().warning("Points API outbox is approaching its configured cap (" + events + "/" + maxEvents
            + " events, " + bytes + "/" + maxBytes + " estimated bytes). Raise capacity or resolve older blocked events before point persistence pauses.");
    }

    private void maybeWarnAuditCapacity(long entries, long bytes, long maxEntries, long maxBytes, long addedBytes) {
        if (entries + 1 < maxEntries * 4L / 5L && bytes + addedBytes < maxBytes * 4L / 5L) return;
        long now = System.currentTimeMillis();
        long previous = lastAuditCapacityWarningAt.get();
        if (now - previous < CAPACITY_WARNING_INTERVAL_MILLIS || !lastAuditCapacityWarningAt.compareAndSet(previous, now)) return;
        plugin.getLogger().warning("Points API resolution audit is approaching its configured cap (" + entries + "/" + maxEntries
            + " entries, " + bytes + "/" + maxBytes + " estimated bytes). Raise its runtime capacity before resolving more blocked events.");
    }

    private static long bounded(long value, long minimum, long maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private void wake() {
        if (worker == null || !started.get() || closed.get() || !tickQueued.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                tickQueued.set(false);
                tickSafely();
            });
        } catch (RuntimeException ignored) {
            tickQueued.set(false); /* Shutdown leaves committed rows for the next startup. */
        }
    }

    private void tickSafely() {
        if (closed.get() || !started.get() || !requestInFlight.compareAndSet(false, true)) return;
        database.submit(connection -> {
            try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery(
                "SELECT candidate.sequence_id,candidate.event_id,candidate.path,candidate.idempotency_key,candidate.payload,candidate.status,candidate.attempts,candidate.next_attempt_at "
                    + "FROM points_api_outbox candidate WHERE candidate.status='pending' AND candidate.next_attempt_at<=" + System.currentTimeMillis() + " "
                    + "AND NOT EXISTS (SELECT 1 FROM points_api_outbox earlier "
                    + "JOIN points_api_outbox_dependencies earlier_scope ON earlier_scope.sequence_id=earlier.sequence_id "
                    + "JOIN points_api_outbox_dependencies candidate_scope ON candidate_scope.sequence_id=candidate.sequence_id "
                    + "WHERE earlier.sequence_id<candidate.sequence_id AND earlier.status IN ('pending','dead') "
                    + "AND earlier_scope.subject_type=candidate_scope.subject_type "
                    + "AND (earlier_scope.subject_id=candidate_scope.subject_id OR earlier_scope.subject_id='*' OR candidate_scope.subject_id='*')) "
                    + "ORDER BY candidate.sequence_id LIMIT 1")) {
                if (!row.next()) return null;
                return new OutboxItem(row.getLong(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5),
                    row.getString(6), row.getInt(7), row.getLong(8));
            }
        }).whenComplete((item, error) -> {
            if (error != null) {
                requestInFlight.set(false);
                plugin.getLogger().log(Level.WARNING, "Could not read the points API outbox; queued point changes remain saved locally.", rootCause(error));
                return;
            }
            if (item == null) {
                maybeRefreshSnapshot();
                return;
            }
            if (!item.status().equals("pending") || item.nextAttemptAt() > System.currentTimeMillis()) {
                requestInFlight.set(false);
                return;
            }
            api.post(item.path(), item.idempotencyKey(), item.payload()).whenComplete((response, requestError) -> {
                if (requestError != null) recordFailure(item, rootCause(requestError));
                else acknowledge(item, response);
            });
        });
    }

    private void acknowledge(OutboxItem item, JsonObject response) {
        List<PointsApiClient.Balance> balances;
        try {
            validateResponse(item, response);
            balances = responseBalances(response);
            if (hasMutationBalanceRows(item.path())) {
                SeasonMetadata seasons = mutationSeasons(response);
                boolean duplicate = response.get("duplicate").getAsBoolean();
                boolean safeToMerge = !duplicate && snapshotSeasonKnown
                    && java.util.Objects.equals(seasons.eventSeason(), seasons.currentSeason())
                    && java.util.Objects.equals(snapshotSeason, seasons.currentSeason());
                if (!safeToMerge) balances = List.of();
            }
        }
        catch (RuntimeException error) {
            recordFailure(item, error);
            return;
        }
        List<PointsApiClient.Balance> acknowledgedBalances = balances;
        database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                Long storageBytes = null;
                try (PreparedStatement query = connection.prepareStatement("SELECT storage_bytes FROM points_api_outbox WHERE sequence_id=? AND event_id=?")) {
                    query.setLong(1, item.sequenceId());
                    query.setString(2, item.eventId());
                    try (ResultSet row = query.executeQuery()) { if (row.next()) storageBytes = row.getLong(1); }
                }
                boolean removed = false;
                if (storageBytes != null) {
                    try (PreparedStatement deleteScopes = connection.prepareStatement("DELETE FROM points_api_outbox_dependencies WHERE sequence_id=?")) {
                        deleteScopes.setLong(1, item.sequenceId());
                        deleteScopes.executeUpdate();
                    }
                    try (PreparedStatement delete = connection.prepareStatement("DELETE FROM points_api_outbox WHERE sequence_id=? AND event_id=?")) {
                        delete.setLong(1, item.sequenceId());
                        delete.setString(2, item.eventId());
                        removed = delete.executeUpdate() == 1;
                    }
                    if (removed) decrementOutboxUsage(connection, storageBytes);
                }
                boolean empty = !hasOutboxRows(connection);
                if (removed && empty && !acknowledgedBalances.isEmpty()) applyBalances(connection, acknowledgedBalances);
                connection.commit();
                return new Acknowledgement(empty, removed && empty ? acknowledgedBalances : List.of());
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }).whenComplete((ack, error) -> {
            requestInFlight.set(false);
            if (error != null) {
                recordFailure(item, rootCause(error));
                return;
            }
            if (!ack.balances().isEmpty()) notifyBalanceListener(ack.balances());
            if (ack.queueEmpty() && acknowledgedBalances.isEmpty()) nextRefreshAt.set(0L);
            if (response.has("affectedCount") && !response.get("affectedCount").isJsonNull()) {
                plugin.getLogger().info("Points API applied a bulk update to " + response.get("affectedCount").getAsInt() + " entries.");
            }
            if (ack.queueEmpty()) wake();
        });
    }

    private void recordFailure(OutboxItem item, Throwable error) {
        Throwable cause = rootCause(error);
        PointsApiClient.ApiException apiError = findApiException(cause);
        if (apiError != null && apiError.errorCode().equals("subject_deleted") && isSafeObsoleteNoop(item)) {
            database.submit(connection -> {
                connection.setAutoCommit(false);
                try {
                    String payload;
                    try (PreparedStatement query = connection.prepareStatement("SELECT payload FROM points_api_outbox WHERE sequence_id=? AND event_id=?")) {
                        query.setLong(1, item.sequenceId());
                        query.setString(2, item.eventId());
                        try (ResultSet row = query.executeQuery()) {
                            if (!row.next()) { connection.rollback(); return false; }
                            payload = row.getString(1);
                        }
                    }
                    insertAudit(connection, item.eventId(), "subject-deleted-noop", "system",
                        "API returned subject_deleted; retained as an obsolete no-op", payload);
                    try (PreparedStatement update = connection.prepareStatement("UPDATE points_api_outbox SET status='discarded',last_error='http_409:subject_deleted' WHERE sequence_id=? AND event_id=?")) {
                        update.setLong(1, item.sequenceId());
                        update.setString(2, item.eventId());
                        if (update.executeUpdate() != 1) throw new SQLException("Could not resolve obsolete points event");
                    }
                    connection.commit();
                    return true;
                } catch (Exception failure) {
                    try { connection.rollback(); } catch (SQLException rollbackError) { failure.addSuppressed(rollbackError); }
                    throw failure;
                }
            }).whenComplete((ignored, storeError) -> {
                if (storeError != null) {
                    database.submit(connection -> {
                        try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE points_api_outbox SET status='dead',last_error='http_409:subject_deleted;audit-required' WHERE sequence_id=? AND event_id=?")) {
                            update.setLong(1, item.sequenceId());
                            update.setString(2, item.eventId());
                            update.executeUpdate();
                        }
                        return null;
                    }).whenComplete((marked, markError) -> {
                        requestInFlight.set(false);
                        if (markError != null) {
                            plugin.getLogger().log(Level.SEVERE, "Could not audit or block an obsolete operation for a deleted points subject; it remains durable and may retry.", rootCause(markError));
                        } else {
                            plugin.getLogger().log(Level.SEVERE, "An obsolete points event for a deleted subject was blocked because its audit entry could not be stored. Increase the audit capacity, then explicitly discard it.", rootCause(storeError));
                            wake();
                        }
                    });
                } else {
                    requestInFlight.set(false);
                    plugin.getLogger().warning("Retained points API event " + item.eventId() + " as an audited obsolete single-subject no-op after subject deletion (" + item.path() + ").");
                    wake();
                }
            });
            return;
        }
        boolean retryable = apiError == null || apiError.retryable();
        int status = apiError == null ? 0 : apiError.statusCode();
        String code = apiError == null ? "network_error" : apiError.errorCode();
        int attempts = item.attempts() + 1;
        long delay = retryDelay(attempts);
        String errorCode = (status == 0 ? "network" : "http_" + status) + ":" + code;
        database.submit(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                "UPDATE points_api_outbox SET status=?,attempts=?,next_attempt_at=?,last_error=? WHERE sequence_id=? AND event_id=?")) {
                update.setString(1, retryable ? "pending" : "dead");
                update.setInt(2, attempts);
                update.setLong(3, System.currentTimeMillis() + delay);
                update.setString(4, errorCode);
                update.setLong(5, item.sequenceId());
                update.setString(6, item.eventId());
                update.executeUpdate();
            }
            return null;
        }).whenComplete((ignored, storeError) -> {
            requestInFlight.set(false);
            if (storeError != null) {
                plugin.getLogger().log(Level.SEVERE, "Could not update the points API retry state; the original request remains durable.", rootCause(storeError));
            } else if (retryable) {
                long seconds = Math.max(1, delay / 1000);
                plugin.getLogger().warning("Points API request is queued for retry in " + seconds + " seconds (" + errorCode + ", attempt " + attempts + ").");
            } else {
                String requestId = apiError == null ? null : apiError.requestId();
                plugin.getLogger().severe("Points API permanently rejected a queued request (" + errorCode
                    + (requestId == null ? "" : ", request " + requestId) + "); it remains in the outbox as a dead letter. Use `/strafe tiers queue retry <event-id> <reason>` after correcting the cause.");
            }
        });
    }

    private static boolean isSafeObsoleteNoop(OutboxItem item) {
        try {
            JsonObject body = JsonParser.parseString(item.payload()).getAsJsonObject();
            return switch (item.path()) {
                case "/v1/points/adjust", "/v1/points/set", "/v1/points/delete" ->
                    validSubject(body.get("subjectType").getAsString(), body.get("subjectId").getAsString());
                case "/v1/points/snapshot" -> body.has("balances") && body.get("balances").isJsonArray()
                    && body.getAsJsonArray("balances").size() == 1
                    && validSubject(body.getAsJsonArray("balances").get(0).getAsJsonObject().get("subjectType").getAsString(),
                        body.getAsJsonArray("balances").get(0).getAsJsonObject().get("subjectId").getAsString());
                case "/v1/points/profiles" -> body.has("profiles") && body.get("profiles").isJsonArray()
                    && body.getAsJsonArray("profiles").size() == 1
                    && validSubject(body.getAsJsonArray("profiles").get(0).getAsJsonObject().get("subjectType").getAsString(),
                        body.getAsJsonArray("profiles").get(0).getAsJsonObject().get("subjectId").getAsString());
                default -> false;
            };
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static boolean validSubject(String subjectType, String subjectId) {
        try {
            validateSubjectType(subjectType);
            UUID.fromString(subjectId);
            return true;
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private void maybeRefreshSnapshot() {
        long now = System.currentTimeMillis();
        if (now < nextRefreshAt.get()) {
            requestInFlight.set(false);
            return;
        }
        nextRefreshAt.set(now + syncIntervalMillis);
        refreshWithoutClaim().whenComplete((applied, error) -> {
            requestInFlight.set(false);
            if (error != null) {
                plugin.getLogger().log(Level.WARNING, "Could not reconcile point balances from the API; the local mirror is retained.", rootCause(error));
            } else if (applied) {
                plugin.getLogger().fine("Reconciled point balances from the API.");
            }
        });
    }

    private CompletableFuture<Boolean> refreshWithoutClaim() {
        return database.submit(PointsStore::hasOutboxRows).thenCompose(pending -> {
            if (pending) return CompletableFuture.completedFuture(false);
            return fetchAndApplySnapshot();
        });
    }

    private CompletableFuture<Boolean> fetchAndApplySnapshot() {
        return fetchSnapshots(Set.of("team", "player")).thenCompose(batch ->
            applySnapshotChunk(batch.balances(), 0, Set.of("team", "player")).thenApply(applied -> {
                if (applied) pinSnapshotSeason(batch.currentSeason());
                return applied;
            }));
    }

    private CompletableFuture<SnapshotBatch> fetchSnapshots(Set<String> subjectTypes) {
        CompletableFuture<SnapshotAggregate> result = CompletableFuture.completedFuture(new SnapshotAggregate());
        for (String subjectType : List.of("team", "player")) {
            if (!subjectTypes.contains(subjectType)) continue;
            result = result.thenCombine(api.fetchSnapshot(subjectType), (aggregate, snapshot) -> {
                if (aggregate.seasonKnown && !java.util.Objects.equals(aggregate.currentSeason, snapshot.currentSeason())) {
                    throw new IllegalStateException("Points API snapshots crossed a season boundary; the local mirror was not updated");
                }
                aggregate.currentSeason = snapshot.currentSeason();
                aggregate.seasonKnown = true;
                aggregate.balances.addAll(snapshot.items());
                return aggregate;
            });
        }
        return result.thenApply(aggregate -> new SnapshotBatch(aggregate.currentSeason, List.copyOf(aggregate.balances)));
    }

    private void pinSnapshotSeason(String season) {
        snapshotSeason = season;
        snapshotSeasonKnown = true;
    }

    private static boolean hasMutationBalanceRows(String path) {
        return path.equals("/v1/matches/settle") || path.equals("/v1/points/adjust") || path.equals("/v1/points/set");
    }

    private CompletableFuture<Boolean> applySnapshotChunk(List<PointsApiClient.Balance> balances, int offset, Set<String> subjectTypes) {
        if (offset >= balances.size()) return database.submit(connection -> !hasOutboxRows(connection, subjectTypes));
        int end = Math.min(balances.size(), offset + BATCH_SIZE);
        List<PointsApiClient.Balance> chunk = balances.subList(offset, end);
        return database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                if (hasOutboxRows(connection, subjectTypes)) {
                    connection.rollback();
                    return false;
                }
                applyBalances(connection, chunk);
                connection.commit();
                return true;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }).thenCompose(applied -> {
            if (!applied) return CompletableFuture.completedFuture(false);
            notifyBalanceListener(chunk);
            return applySnapshotChunk(balances, end, subjectTypes);
        });
    }

    private static List<PointsApiClient.Balance> responseBalances(JsonObject response) {
        if (!response.has("items") || !response.get("items").isJsonArray()) return List.of();
        List<PointsApiClient.Balance> balances = new ArrayList<>();
        for (var item : response.getAsJsonArray("items")) {
            if (!item.isJsonObject()) throw new IllegalStateException("Points API returned a malformed balance row");
            balances.add(PointsApiClient.Balance.fromJson(item.getAsJsonObject()));
        }
        return List.copyOf(balances);
    }

    private static void validateResponse(OutboxItem item, JsonObject response) {
        String path = item.path();
        JsonObject request = JsonParser.parseString(item.payload()).getAsJsonObject();
        if (isPointMutation(path)) mutationSeasons(response);
        if (path.equals("/v1/matches/settle") || path.equals("/v1/points/adjust") || path.equals("/v1/points/set")) {
            requireEventId(response, item.eventId());
            requireDuplicate(response);
            List<PointsApiClient.Balance> balances = responseBalances(response);
            int expected = path.equals("/v1/matches/settle") ? 2 : 1;
            if (balances.size() != expected) throw new IllegalStateException("Points API returned the wrong number of balance rows");
            if (path.equals("/v1/matches/settle")) {
                requireBalanceSubject(balances.get(0), request.get("subjectType").getAsString(), request.get("subjectAId").getAsString());
                requireBalanceSubject(balances.get(1), request.get("subjectType").getAsString(), request.get("subjectBId").getAsString());
            } else {
                requireBalanceSubject(balances.get(0), request.get("subjectType").getAsString(), request.get("subjectId").getAsString());
            }
        } else if (path.equals("/v1/points/snapshot")) {
            List<PointsApiClient.Balance> balances = responseBalancesRequired(response);
            int inserted = requiredNonNegativeInt(response, "insertedCount");
            int existing = requiredNonNegativeInt(response, "existingCount");
            int deleted = requiredNonNegativeInt(response, "deletedCount");
            int skippedCount = requiredNonNegativeInt(response, "skippedCount");
            if (!request.has("balances") || !request.get("balances").isJsonArray()
                || (long) inserted + existing != balances.size()
                || (long) inserted + existing + deleted + skippedCount != request.getAsJsonArray("balances").size()) {
                throw new IllegalStateException("Points API snapshot response did not match the queued seed");
            }
            int requestIndex = 0;
            int skipped = 0;
            for (PointsApiClient.Balance balance : balances) {
                boolean found = false;
                while (requestIndex < request.getAsJsonArray("balances").size()) {
                    JsonObject expected = request.getAsJsonArray("balances").get(requestIndex++).getAsJsonObject();
                    if (balance.subjectType().equals(expected.get("subjectType").getAsString())
                        && balance.subjectId().toString().equals(expected.get("subjectId").getAsString())) {
                        found = true;
                        break;
                    }
                    skipped++;
                }
                if (!found) throw new IllegalStateException("Points API snapshot returned an unknown or out-of-order balance row");
            }
            int omitted = skipped + request.getAsJsonArray("balances").size() - requestIndex;
            if (omitted != deleted + skippedCount) throw new IllegalStateException("Points API snapshot omitted a different number of skipped or tombstoned rows than reported");
        } else if (path.equals("/v1/points/snapshot/finalize")) {
            if (!response.has("snapshotImportEnabled") || !response.get("snapshotImportEnabled").isJsonPrimitive()
                || !response.getAsJsonPrimitive("snapshotImportEnabled").isBoolean()
                || response.get("snapshotImportEnabled").getAsBoolean()) {
                throw new IllegalStateException("Points API did not confirm that local snapshot imports are closed");
            }
            requiredNullableSeason(response, "currentSeason");
        } else if (path.equals("/v1/points/bulk")) {
            requireEventId(response, item.eventId());
            requireDuplicate(response);
            requiredNonNegativeInt(response, "affectedCount");
        } else if (path.equals("/v1/points/delete")) {
            requireEventId(response, item.eventId());
            requireDuplicate(response);
            requiredNonNegativeInt(response, "deletedCount");
        } else if (path.equals("/v1/points/profiles")) {
            if (response.has("error")) throw new IllegalStateException("Points API returned an error object with a success status");
            int updated = requiredNonNegativeInt(response, "updatedCount");
            int submitted = request.has("profiles") && request.get("profiles").isJsonArray()
                ? request.getAsJsonArray("profiles").size() : -1;
            if (submitted < 0 || updated > submitted) throw new IllegalStateException("Points API profile response did not match the queued profiles");
        } else {
            throw new IllegalStateException("Points API returned a response for an unknown queued route");
        }
    }

    private static List<PointsApiClient.Balance> responseBalancesRequired(JsonObject response) {
        if (!response.has("items") || !response.get("items").isJsonArray()) throw new IllegalStateException("Points API snapshot response is missing its items array");
        return responseBalances(response);
    }

    private static boolean isPointMutation(String path) {
        return path.equals("/v1/matches/settle") || path.equals("/v1/points/adjust") || path.equals("/v1/points/set")
            || path.equals("/v1/points/bulk") || path.equals("/v1/points/delete");
    }

    private static SeasonMetadata mutationSeasons(JsonObject response) {
        return new SeasonMetadata(requiredNullableSeason(response, "eventSeason"), requiredNullableSeason(response, "currentSeason"));
    }

    private static String requiredNullableSeason(JsonObject response, String key) {
        if (!response.has(key)) throw new IllegalStateException("Points API mutation response is missing " + key);
        JsonElement season = response.get(key);
        if (season.isJsonNull()) return null;
        if (!season.isJsonPrimitive() || !season.getAsJsonPrimitive().isString()) {
            throw new IllegalStateException("Points API mutation response has malformed " + key);
        }
        String value = season.getAsString();
        if (value.isBlank() || value.length() > 128) throw new IllegalStateException("Points API mutation response has malformed " + key);
        return value;
    }

    private static void requireBalanceSubject(PointsApiClient.Balance balance, String subjectType, String subjectId) {
        if (!balance.subjectType().equals(subjectType) || !balance.subjectId().toString().equals(subjectId)) {
            throw new IllegalStateException("Points API returned a balance for the wrong subject");
        }
    }

    private static void requireEventId(JsonObject response, String expected) {
        if (!response.has("eventId") || !response.get("eventId").isJsonPrimitive()
            || !response.getAsJsonPrimitive("eventId").isString()
            || !response.get("eventId").getAsString().equals(expected)) {
            throw new IllegalStateException("Points API response eventId did not match its queued operation");
        }
    }

    private static void requireDuplicate(JsonObject response) {
        if (!response.has("duplicate") || !response.get("duplicate").isJsonPrimitive()
            || !response.getAsJsonPrimitive("duplicate").isBoolean()) {
            throw new IllegalStateException("Points API response is missing a boolean duplicate flag");
        }
    }

    private static int requiredNonNegativeInt(JsonObject response, String key) {
        if (!response.has(key) || !response.get(key).isJsonPrimitive()
            || !response.getAsJsonPrimitive(key).isNumber()) throw new IllegalStateException("Points API response is missing a numeric " + key);
        try {
            long value = new java.math.BigDecimal(response.get(key).getAsString()).longValueExact();
            if (value < 0 || value > Integer.MAX_VALUE) throw new IllegalStateException("Points API returned an out-of-range " + key);
            return (int) value;
        } catch (NumberFormatException | ArithmeticException error) {
            throw new IllegalStateException("Points API returned an invalid " + key, error);
        }
    }

    private void notifyBalanceListener(List<PointsApiClient.Balance> balances) {
        if (!plugin.isEnabled()) return;
        List<PointsApiClient.Balance> copy = List.copyOf(balances);
        Bukkit.getScheduler().runTask(plugin, () -> {
            try { balanceListener.accept(copy); }
            catch (RuntimeException error) { plugin.getLogger().log(Level.WARNING, "Could not apply reconciled points to the in-memory cache.", error); }
        });
    }

    private static void applyBalances(Connection connection, List<PointsApiClient.Balance> balances) throws SQLException {
        try (PreparedStatement updateTeam = connection.prepareStatement("UPDATE teams SET points=?,wins=?,losses=? WHERE id=?");
             PreparedStatement updatePlayer = connection.prepareStatement("UPDATE player_points SET points=?,wins=?,losses=? WHERE player_uuid=?");
             PreparedStatement insertPlayer = connection.prepareStatement("INSERT INTO player_points(player_uuid,points,wins,losses) VALUES(?,?,?,?)")) {
            for (PointsApiClient.Balance balance : balances) {
                if (balance.points() < 0 || balance.wins() < 0 || balance.losses() < 0) throw new SQLException("Points API returned negative balance stats");
                if (balance.subjectType().equals("team")) {
                    updateTeam.setInt(1, balance.points()); updateTeam.setInt(2, balance.wins()); updateTeam.setInt(3, balance.losses()); updateTeam.setString(4, balance.subjectId().toString()); updateTeam.addBatch();
                } else if (balance.subjectType().equals("player")) {
                    updatePlayer.setInt(1, balance.points()); updatePlayer.setInt(2, balance.wins()); updatePlayer.setInt(3, balance.losses()); updatePlayer.setString(4, balance.subjectId().toString());
                    if (updatePlayer.executeUpdate() == 0) {
                        boolean exists;
                        try (PreparedStatement check = connection.prepareStatement("SELECT 1 FROM player_points WHERE player_uuid=?")) {
                            check.setString(1, balance.subjectId().toString());
                            try (ResultSet rows = check.executeQuery()) { exists = rows.next(); }
                        }
                        if (!exists) {
                            insertPlayer.setString(1, balance.subjectId().toString()); insertPlayer.setInt(2, balance.points()); insertPlayer.setInt(3, balance.wins()); insertPlayer.setInt(4, balance.losses()); insertPlayer.executeUpdate();
                        }
                    }
                    if (usablePlayerName(balance.displayName())) upsertPlayerName(connection, balance.subjectId(), balance.displayName());
                } else {
                    throw new SQLException("Points API returned an unknown subject type");
                }
            }
            updateTeam.executeBatch();
        }
    }

    private static void upsertPlayerName(Connection connection, UUID playerId, String name) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("UPDATE player_names SET last_name=? WHERE player_uuid=?")) {
            update.setString(1, name);
            update.setString(2, playerId.toString());
            if (update.executeUpdate() > 0) return;
        }
        try (PreparedStatement check = connection.prepareStatement("SELECT 1 FROM player_names WHERE player_uuid=?")) {
            check.setString(1, playerId.toString());
            try (ResultSet rows = check.executeQuery()) { if (rows.next()) return; }
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO player_names(player_uuid,last_name) VALUES(?,?)")) {
            insert.setString(1, playerId.toString());
            insert.setString(2, name);
            insert.executeUpdate();
        }
    }

    private static boolean usablePlayerName(String name) {
        return name != null && !name.isBlank() && name.length() <= 16 && !name.equalsIgnoreCase("Unknown");
    }

    private static boolean hasOutboxRows(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT 1 FROM points_api_outbox WHERE status IN ('pending','dead') LIMIT 1")) {
            return rows.next();
        }
    }

    private static boolean hasOutboxRows(Connection connection, Set<String> subjectTypes) throws SQLException {
        if (subjectTypes.size() == 2) return hasOutboxRows(connection);
        String type = subjectTypes.iterator().next();
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM points_api_outbox outbox JOIN points_api_outbox_dependencies dependency ON dependency.sequence_id=outbox.sequence_id "
                + "WHERE outbox.status IN ('pending','dead') AND dependency.subject_type=? LIMIT 1")) {
            statement.setString(1, type);
            try (ResultSet rows = statement.executeQuery()) { return rows.next(); }
        }
    }

    private static long retryDelay(int attempts) {
        int exponent = Math.min(20, Math.max(0, attempts - 1));
        return Math.min(MAX_RETRY_MILLIS, BASE_RETRY_MILLIS << exponent);
    }

    private static PointsApiClient.ApiException findApiException(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof PointsApiClient.ApiException apiError) return apiError;
        }
        return null;
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) current = current.getCause();
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (worker != null) worker.shutdownNow();
        if (api != null) api.close();
    }

    public record QueueStatus(boolean remoteEnabled, int pending, int dead, int discarded, long oldestActiveAt,
                              long storedEvents, long storedBytes, long maxEvents, long maxBytes,
                              long auditEntries, long auditBytes, long maxAuditEntries, long maxAuditBytes,
                              String lastError, List<DeadLetter> deadLetters, boolean countersRepaired,
                              String lastCapacityChangeBy, String lastCapacityChangeReason, long lastCapacityChangeAt) {}
    public record DeadLetter(String eventId, String path, String lastError, long createdAt) {}
    public record ResolutionResult(UUID eventId, String action) {}
    public record CapacityLimits(long maxEvents, long maxBytes, long maxAuditEntries, long maxAuditBytes) {}
    private record ApiRequest(String eventId, String path, String idempotencyKey, String payload) {}
    private record Dependency(String subjectType, String subjectId) {}
    private record OutboxItem(long sequenceId, String eventId, String path, String idempotencyKey, String payload,
                              String status, int attempts, long nextAttemptAt) {}
    private record Acknowledgement(boolean queueEmpty, List<PointsApiClient.Balance> balances) {}
    private record SnapshotBatch(String currentSeason, List<PointsApiClient.Balance> balances) {}
    private record SeasonMetadata(String eventSeason, String currentSeason) {}
    private static final class SnapshotAggregate {
        private final List<PointsApiClient.Balance> balances = new ArrayList<>();
        private boolean seasonKnown;
        private String currentSeason;
    }
    private record UsageState(long outboxEvents, long outboxBytes, long auditEntries, long auditBytes,
                              long maxOutboxEvents, long maxOutboxBytes, long maxAuditEntries, long maxAuditBytes,
                              String lastCapacityChangeBy, String lastCapacityChangeReason, long lastCapacityChangeAt,
                              long revision, boolean countersRepaired) {
        private boolean matches(ActualUsage actual) {
            return outboxEvents == actual.outboxEvents() && outboxBytes == actual.outboxBytes()
                && auditEntries == actual.auditEntries() && auditBytes == actual.auditBytes();
        }
    }
    private record ActualUsage(long outboxEvents, long outboxBytes, long auditEntries, long auditBytes) {}
    private static final class OutboxCapacityException extends SQLException {
        private OutboxCapacityException(String message) { super(message); }
    }
}
