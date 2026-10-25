package cerberooz.cerberooz.strafeSMPCore.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Durable, asynchronous vote streak progress and reward claim state. */
public final class VoteStreakStore {
    private final Database database;

    public VoteStreakStore(Database database) {
        this.database = database;
    }

    public CompletableFuture<Progress> progress(UUID playerId, LocalDate today) {
        return database.submit(connection -> retry(connection, () -> {
            connection.setAutoCommit(false);
            try {
                StoredProgress stored = select(connection, playerId);
                Progress normalized = normalizeForToday(stored.progress(), today);
                if (!normalized.equals(stored.progress())) save(connection, playerId, normalized, stored.exists(), stored.rewardSequence());
                connection.commit();
                return normalized;
            } catch (Exception error) {
                rollback(connection, error);
                throw error;
            } finally {
                connection.setAutoCommit(true);
            }
        }));
    }

    /** Counts each accepted VotingPlugin vote event once, including multiple accepted votes on one day. */
    public CompletableFuture<Progress> recordVote(UUID playerId, UUID voteId, LocalDate voteDate) {
        return database.submit(connection -> retry(connection, () -> {
            connection.setAutoCommit(false);
            try {
                ensureProgressRow(connection, playerId);
                if (hasVote(connection, voteId)) {
                    StoredProgress stored = select(connection, playerId);
                    Progress normalized = normalizeForToday(stored.progress(), voteDate);
                    if (!normalized.equals(stored.progress())) save(connection, playerId, normalized, stored.exists(), stored.rewardSequence());
                    connection.commit();
                    return normalized;
                }

                try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO vote_streak_events(vote_id,player_uuid,processed_at) VALUES(?,?,?)")) {
                    insert.setString(1, voteId.toString());
                    insert.setString(2, playerId.toString());
                    insert.setLong(3, System.currentTimeMillis());
                    insert.executeUpdate();
                } catch (SQLException duplicate) {
                    if (!isConstraintViolation(duplicate)) throw duplicate;
                    connection.rollback();
                    StoredProgress stored = select(connection, playerId);
                    Progress normalized = normalizeForToday(stored.progress(), voteDate);
                    if (!normalized.equals(stored.progress())) save(connection, playerId, normalized, stored.exists(), stored.rewardSequence());
                    connection.commit();
                    return normalized;
                }

                StoredProgress stored = select(connection, playerId);
                Progress previous = normalizeForToday(stored.progress(), voteDate);
                int votes = previous.votes();
                LocalDate lastDate = previous.lastVoteDate();
                Set<Integer> claimed = new LinkedHashSet<>(previous.claimedStages());

                if (lastDate == null) {
                    votes = 1;
                    lastDate = voteDate;
                } else if (voteDate.isAfter(lastDate)) {
                    votes = lastDate.plusDays(1).equals(voteDate) ? votes + 1 : 1;
                    lastDate = voteDate;
                    if (votes == 1) claimed.clear();
                } else if (voteDate.equals(lastDate)) {
                    votes++;
                }
                Progress updated = new Progress(votes, lastDate, claimed);
                save(connection, playerId, updated, stored.exists(), stored.rewardSequence());
                connection.commit();
                return updated;
            } catch (Exception error) {
                rollback(connection, error);
                throw error;
            } finally {
                connection.setAutoCommit(true);
            }
        }));
    }

    /** Atomically verifies that this is the next unlocked stage and consumes its reward claim. */
    public CompletableFuture<ClaimResult> claimStage(UUID playerId, LocalDate today, int stageIndex,
                                                      int requiredVotes, int stageCount, String playerName,
                                                      List<String> rewardCommands) {
        return database.submit(connection -> retry(connection, () -> {
            connection.setAutoCommit(false);
            try {
                StoredProgress stored = select(connection, playerId);
                Progress progress = normalizeForToday(stored.progress(), today);
                if (!progress.equals(stored.progress())) save(connection, playerId, progress, stored.exists(), stored.rewardSequence());
                if (stageIndex < 0 || stageIndex >= stageCount) {
                    connection.commit();
                return new ClaimResult(ClaimStatus.LOCKED, progress, false, progress.votes());
                }
                if (progress.claimedStages().contains(stageIndex + 1)) {
                    connection.commit();
                    return new ClaimResult(ClaimStatus.ALREADY_CLAIMED, progress, false, progress.votes());
                }
                int nextStage = firstUnclaimed(progress.claimedStages(), stageCount);
                if (stageIndex != nextStage) {
                    connection.commit();
                    return new ClaimResult(ClaimStatus.LOCKED, progress, false, progress.votes());
                }
                if (progress.votes() < requiredVotes) {
                    connection.commit();
                    return new ClaimResult(ClaimStatus.NOT_READY, progress, false, progress.votes());
                }

                Set<Integer> claimed = new LinkedHashSet<>(progress.claimedStages());
                claimed.add(stageIndex + 1);
                boolean cycleCompleted = stageIndex == stageCount - 1;
                Progress updated = cycleCompleted
                    ? new Progress(0, progress.lastVoteDate(), Set.of())
                    : new Progress(progress.votes(), progress.lastVoteDate(), claimed);
                long claimSequence = stored.rewardSequence() + 1;
                save(connection, playerId, updated, stored.exists(), claimSequence);
                enqueueRewards(connection, playerId, playerName, progress.votes(), claimSequence, rewardCommands);
                connection.commit();
                return new ClaimResult(ClaimStatus.CLAIMED, updated, cycleCompleted, progress.votes());
            } catch (Exception error) {
                rollback(connection, error);
                throw error;
            } finally {
                connection.setAutoCommit(true);
            }
        }));
    }

    /** Leases one persisted reward command, or reports that an earlier command blocks the queue. */
    public CompletableFuture<RewardClaim> claimNextReward(UUID playerId) {
        return database.submit(connection -> retry(connection, () -> {
            connection.setAutoCommit(false);
            try {
                boolean mysql = isMySql(connection);
                String sql = "SELECT claim_id,command_index,player_name,command_text,status,lease_until FROM vote_streak_rewards "
                    + "WHERE player_uuid=? AND status IN ('pending','running','quarantined') "
                    + "ORDER BY claim_sequence,created_at,claim_id,command_index LIMIT 1" + (mysql ? " FOR UPDATE" : "");
                RewardTask task = null;
                RewardClaimStatus status = RewardClaimStatus.EMPTY;
                String blockedClaimId = null;
                int blockedCommandIndex = -1;
                try (PreparedStatement query = connection.prepareStatement(sql)) {
                    query.setString(1, playerId.toString());
                    try (ResultSet row = query.executeQuery()) {
                        if (row.next()) {
                            String rowStatus = row.getString("status");
                            String claimId = row.getString("claim_id");
                            int commandIndex = row.getInt("command_index");
                            long now = System.currentTimeMillis();
                            if (rowStatus.equals("quarantined")) {
                                status = RewardClaimStatus.QUARANTINED;
                                blockedClaimId = claimId;
                                blockedCommandIndex = commandIndex;
                            } else if (rowStatus.equals("running") && row.getLong("lease_until") >= now) {
                                status = RewardClaimStatus.WAITING;
                                blockedClaimId = claimId;
                                blockedCommandIndex = commandIndex;
                            } else if (rowStatus.equals("running")) {
                                try (PreparedStatement quarantine = connection.prepareStatement(
                                    "UPDATE vote_streak_rewards SET status='quarantined',lease_until=0,last_error=? "
                                        + "WHERE claim_id=? AND command_index=? AND status='running'")) {
                                    quarantine.setString(1, "uncertain delivery: lease expired before acknowledgment; operator review required");
                                    quarantine.setString(2, claimId);
                                    quarantine.setInt(3, commandIndex);
                                    if (quarantine.executeUpdate() != 1) throw new SQLException("Expired reward lease could not be quarantined");
                                }
                                status = RewardClaimStatus.QUARANTINED;
                                blockedClaimId = claimId;
                                blockedCommandIndex = commandIndex;
                            } else if (rowStatus.equals("pending")) {
                                task = new RewardTask(claimId, commandIndex, UUID.randomUUID().toString(), playerId,
                                    row.getString("player_name"), row.getString("command_text"));
                                status = RewardClaimStatus.CLAIMED;
                            } else {
                                throw new SQLException("Unknown vote reward status");
                            }
                        }
                    }
                }
                if (task == null) {
                    connection.commit();
                    return new RewardClaim(status, null, blockedClaimId, blockedCommandIndex);
                }
                try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE vote_streak_rewards SET status='running',attempts=attempts+1,lease_until=?,lease_token=? WHERE claim_id=? AND command_index=? AND status='pending'")) {
                    update.setLong(1, System.currentTimeMillis() + 120_000L);
                    update.setString(2, task.leaseToken());
                    update.setString(3, task.claimId());
                    update.setInt(4, task.commandIndex());
                    if (update.executeUpdate() != 1) throw new SQLException("Vote reward lease was not acquired");
                }
                connection.commit();
                return new RewardClaim(RewardClaimStatus.CLAIMED, task, task.claimId(), task.commandIndex());
            } catch (Exception error) {
                rollback(connection, error);
                throw error;
            } finally {
                connection.setAutoCommit(true);
            }
        }));
    }

    /** A non-successful dispatch has ambiguous side effects and is quarantined, never retried automatically. */
    public CompletableFuture<Void> finishReward(RewardTask task, boolean delivered, String error) {
        return database.submit(connection -> {
            String sql = delivered
                ? "DELETE FROM vote_streak_rewards WHERE claim_id=? AND command_index=? AND lease_token=? AND status='running'"
                : "UPDATE vote_streak_rewards SET status='quarantined',lease_until=0,last_error=? WHERE claim_id=? AND command_index=? AND lease_token=? AND status='running'";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                if (delivered) {
                    statement.setString(1, task.claimId());
                    statement.setInt(2, task.commandIndex());
                    statement.setString(3, task.leaseToken());
                } else {
                    statement.setString(1, truncate("uncertain delivery: " + (error == null ? "command was not confirmed" : error), 255));
                    statement.setString(2, task.claimId());
                    statement.setInt(3, task.commandIndex());
                    statement.setString(4, task.leaseToken());
                }
                if (statement.executeUpdate() != 1) throw new IllegalStateException("Vote reward lease was fenced before its outcome was saved");
            }
            return null;
        });
    }

    private static void ensureProgressRow(Connection connection, UUID playerId) throws Exception {
        String sql = isMySql(connection)
            ? "INSERT IGNORE INTO vote_streak_progress(player_uuid,votes,last_vote_date,claimed_stages) VALUES(?,0,NULL,'')"
            : "INSERT OR IGNORE INTO vote_streak_progress(player_uuid,votes,last_vote_date,claimed_stages) VALUES(?,0,NULL,'')";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, playerId.toString());
            statement.executeUpdate();
        }
    }

    private static void enqueueRewards(Connection connection, UUID playerId, String playerName, int votesAtClaim,
                                       long claimSequence, List<String> commands) throws Exception {
        if (commands == null || commands.isEmpty()) return;
        String claimId = UUID.randomUUID().toString();
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT INTO vote_streak_rewards(claim_id,command_index,player_uuid,player_name,command_text,status,claim_sequence,created_at) VALUES(?,?,?,?,?,'pending',?,?)")) {
            for (int index = 0; index < commands.size(); index++) {
                insert.setString(1, claimId);
                insert.setInt(2, index);
                insert.setString(3, playerId.toString());
                insert.setString(4, playerName);
                insert.setString(5, commands.get(index).replace("%streak%", Integer.toString(votesAtClaim)));
                insert.setLong(6, claimSequence);
                insert.setLong(7, System.currentTimeMillis());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static Progress normalizeForToday(Progress progress, LocalDate today) {
        if (progress.lastVoteDate() != null && progress.lastVoteDate().isBefore(today.minusDays(1))) {
            return new Progress(0, progress.lastVoteDate(), Set.of());
        }
        return progress;
    }

    private static int firstUnclaimed(Set<Integer> claimed, int count) {
        for (int stage = 1; stage <= count; stage++) if (!claimed.contains(stage)) return stage - 1;
        return count;
    }

    private static boolean hasVote(Connection connection, UUID voteId) throws Exception {
        try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM vote_streak_events WHERE vote_id=?")) {
            query.setString(1, voteId.toString());
            try (ResultSet row = query.executeQuery()) { return row.next(); }
        }
    }

    private static StoredProgress select(Connection connection, UUID playerId) throws Exception {
        String lock = isMySql(connection) ? " FOR UPDATE" : "";
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT votes,last_vote_date,claimed_stages,reward_sequence FROM vote_streak_progress WHERE player_uuid=?" + lock)) {
            query.setString(1, playerId.toString());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return new StoredProgress(Progress.empty(), false, 0);
                String lastDate = row.getString("last_vote_date");
                LocalDate parsed = null;
                if (lastDate != null && !lastDate.isBlank()) {
                    try { parsed = LocalDate.parse(lastDate); }
                    catch (RuntimeException ignored) { /* Reset malformed legacy state on the next vote. */ }
                }
                return new StoredProgress(new Progress(Math.max(0, row.getInt("votes")), parsed,
                    parseClaimed(row.getString("claimed_stages"))), true, Math.max(0, row.getLong("reward_sequence")));
            }
        }
    }

    private static Set<Integer> parseClaimed(String value) {
        Set<Integer> stages = new LinkedHashSet<>();
        if (value == null || value.isBlank()) return stages;
        for (String token : value.split(",")) {
            try {
                int stage = Integer.parseInt(token.trim());
                if (stage > 0) stages.add(stage);
            } catch (NumberFormatException ignored) { /* Ignore malformed entries while keeping other claims. */ }
        }
        return stages;
    }

    private static String serializeClaimed(Set<Integer> stages) {
        return stages.stream().filter(stage -> stage > 0).sorted().map(String::valueOf)
            .collect(java.util.stream.Collectors.joining(","));
    }

    private static void save(Connection connection, UUID playerId, Progress progress, boolean exists, long rewardSequence) throws Exception {
        String sql = exists
            ? "UPDATE vote_streak_progress SET votes=?,last_vote_date=?,claimed_stages=?,reward_sequence=? WHERE player_uuid=?"
            : "INSERT INTO vote_streak_progress(votes,last_vote_date,claimed_stages,reward_sequence,player_uuid) VALUES(?,?,?,?,?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, progress.votes());
            statement.setString(2, progress.lastVoteDate() == null ? null : progress.lastVoteDate().toString());
            statement.setString(3, serializeClaimed(progress.claimedStages()));
            statement.setLong(4, rewardSequence);
            statement.setString(5, playerId.toString());
            statement.executeUpdate();
        }
    }

    private static void rollback(Connection connection, Exception error) {
        try { connection.rollback(); }
        catch (Exception rollbackError) { error.addSuppressed(rollbackError); }
    }

    private static boolean isConstraintViolation(SQLException error) {
        String state = error.getSQLState();
        return state != null && state.startsWith("23") || error.getErrorCode() == 1062;
    }

    private static boolean isMySql(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        return product != null && (product.toLowerCase(java.util.Locale.ROOT).contains("mysql")
            || product.toLowerCase(java.util.Locale.ROOT).contains("mariadb"));
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) return null;
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static <T> T retry(Connection connection, ConnectionTask<T> task) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try { return task.run(); }
            catch (SQLException error) {
                if (attempt >= 2 || !isRetryable(error)) throw error;
                try { Thread.sleep(20L << attempt); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
            }
        }
    }

    @FunctionalInterface
    private interface ConnectionTask<T> {
        T run() throws Exception;
    }

    private static boolean isRetryable(SQLException error) {
        String state = error.getSQLState();
        int code = error.getErrorCode();
        return state != null && (state.startsWith("40") || state.startsWith("23"))
            || code == 5 || code == 6 || code == 1205 || code == 1213;
    }

    private record StoredProgress(Progress progress, boolean exists, long rewardSequence) { }

    public record Progress(int votes, LocalDate lastVoteDate, Set<Integer> claimedStages) {
        public Progress {
            votes = Math.max(0, votes);
            claimedStages = Set.copyOf(claimedStages);
        }
        public static Progress empty() { return new Progress(0, null, Set.of()); }
    }

    public enum ClaimStatus { CLAIMED, ALREADY_CLAIMED, LOCKED, NOT_READY }

    public enum RewardClaimStatus { EMPTY, WAITING, CLAIMED, QUARANTINED }

    public record RewardClaim(RewardClaimStatus status, RewardTask task, String claimId, int commandIndex) { }

    public record ClaimResult(ClaimStatus status, Progress progress, boolean cycleCompleted, int votesAtClaim) { }

    public record RewardTask(String claimId, int commandIndex, String leaseToken, UUID playerId, String playerName, String command) { }
}
