package cerberooz.cerberooz.strafeSMPCore.team;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountService;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsApiClient;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class TeamService implements Listener {
    private final JavaPlugin plugin;
    private final Database database;
    private final WarpPasswords warpPasswords = new WarpPasswords();
    private final BlacklistWordsConfig blacklistWords;
    private final Map<UUID, Team> teams = new LinkedHashMap<>();
    private final Map<String, Team> byName = new HashMap<>();
    private final Map<UUID, Team> byPlayer = new HashMap<>();
    private volatile List<Team> rankedTeams = List.of();
    private int rankedTeamsTick = Integer.MIN_VALUE;
    private boolean teamRankingRefreshQueued;
    private final Map<UUID, SoloStats> soloStats = new ConcurrentHashMap<>();
    private final Map<UUID, String> playerNames = new ConcurrentHashMap<>();
    private volatile List<Map.Entry<UUID, SoloStats>> soloRanking = List.of();
    private List<Map.Entry<UUID, SoloStats>> visibleSoloRanking = List.of(), visibleRankingSource = List.of();
    private long visibleRankingRevision = -1, visibleRankingUntil;
    private final AtomicBoolean tierRankingRefreshInFlight = new AtomicBoolean();
    private final AtomicBoolean rosterPushInFlight = new AtomicBoolean();
    private final AtomicLong rosterPublicationTime = new AtomicLong();
    private final Set<UUID> pendingSoloResults = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingTeamResults = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Inventory> storageInventories = new HashMap<>();
    private final Map<UUID, StorageSave> storageSaves = new HashMap<>();
    private final Set<UUID> storageEvictionRequested = new HashSet<>();
    private final Set<UUID> quarantinedStorageTeams = new HashSet<>();
    private volatile boolean storageStopping;
    private final Set<UUID> pendingMemberRemovals = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingMemberAdditions = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> pendingRosterAdditions = new ConcurrentHashMap<>();
    private final Set<UUID> pendingDisbands = ConcurrentHashMap.newKeySet();
    private final Object teamMutationLock = new Object();
    private final Set<UUID> pendingTeamMutations = new HashSet<>();
    private final Set<UUID> pendingTeamRoleChanges = ConcurrentHashMap.newKeySet();
    private final Set<CompletableFuture<Void>> pendingTeamProfileMutations = ConcurrentHashMap.newKeySet();
    private final Set<MainCompletion<?>> pendingMainCompletions = ConcurrentHashMap.newKeySet();
    private volatile boolean operationsStopping;
    private final ConcurrentLinkedQueue<PointsApiClient.Balance> remoteBalanceUpdates = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean remoteBalanceUpdateScheduled = new AtomicBoolean();
    private final AtomicBoolean remoteRankingRefreshScheduled = new AtomicBoolean();
    private final AtomicLong soloRankingRevision = new AtomicLong();
    private final Map<UUID, Map<UUID, Invitation>> invitations = new ConcurrentHashMap<>();
    private final Set<String> reservedNames = ConcurrentHashMap.newKeySet();
    private final Set<String> reservedPrefixes = ConcurrentHashMap.newKeySet();
    private final int startPoints;
    private final TeamAllianceService alliances;
    private final Set<UUID> pendingRankPurchases = new HashSet<>();

    public TeamService(JavaPlugin plugin, Database database, BlacklistWordsConfig blacklistWords) {
        this.plugin = plugin;
        this.database = database;
        this.blacklistWords = blacklistWords;
        this.startPoints = plugin.getConfig().getInt("competitive.starting-points", 1000);
        this.alliances = new TeamAllianceService(plugin, database, this);
        this.database.points().setBalanceListener(this::applyRemoteBalances);
    }

    public void load() throws Exception {
        recoverStorage();
        List<TeamRecord> loaded = database.submit(connection -> {
            Map<UUID, TeamRecord> result = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT * FROM teams ORDER BY created_at,id")) {
                while (rs.next()) {
                    UUID id = UUID.fromString(rs.getString("id"));
                    Team team = new Team(id, rs.getString("name"), rs.getString("prefix"), UUID.fromString(rs.getString("owner_uuid")), rs.getInt("points"), rs.getInt("wins"), rs.getInt("losses"), rs.getBoolean("pvp_enabled"));
                    String savedRank = rs.getString("team_rank");
                    if (savedRank != null) team.setRank(TeamRank.valueOf(savedRank));
                    String worldId = rs.getString("home_world");
                    TeamRecord record = new TeamRecord(team, worldId, rs.getDouble("home_x"), rs.getDouble("home_y"), rs.getDouble("home_z"), rs.getFloat("home_yaw"), rs.getFloat("home_pitch"));
                    record.legacyRank = savedRank == null;
                    record.banner = rs.getString("banner");
                    result.put(id, record);
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT player_uuid,team_id,role FROM team_members ORDER BY joined_at,player_uuid")) {
                while (rs.next()) {
                    TeamRecord record = result.get(UUID.fromString(rs.getString("team_id")));
                    if (record == null) continue;
                    UUID player = UUID.fromString(rs.getString("player_uuid"));
                    Team.Role role = Team.Role.valueOf(rs.getString("role"));
                    record.team.addMember(player, role);
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT team_id,name,world_uuid,x,y,z,yaw,pitch,password_hash FROM team_warps")) {
                while (rs.next()) {
                    TeamRecord record = result.get(UUID.fromString(rs.getString("team_id")));
                    if (record != null) record.warps.add(new WarpRecord(rs.getString("name"), UUID.fromString(rs.getString("world_uuid")), rs.getDouble("x"), rs.getDouble("y"), rs.getDouble("z"), rs.getFloat("yaw"), rs.getFloat("pitch"), rs.getString("password_hash")));
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT team_id,contents FROM team_storage")) {
                while (rs.next()) {
                    TeamRecord record = result.get(UUID.fromString(rs.getString("team_id")));
                    if (record != null) record.storage = rs.getString("contents");
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(
                "SELECT team_id,purchase_id,actor_uuid,amount,provider FROM team_rank_purchases WHERE status='CHARGING'")) {
                while (rs.next()) plugin.getLogger().severe("Team rank purchase needs staff review: purchase=" + rs.getString("purchase_id")
                    + ", team=" + rs.getString("team_id") + ", payer=" + rs.getString("actor_uuid")
                    + ", amount=" + rs.getDouble("amount") + ", economy=" + rs.getString("provider")
                    + ". Payment outcome is unknown; this purchase will not be charged again automatically.");
            }
            return new ArrayList<>(result.values());
        }).get(30, TimeUnit.SECONDS);
        Set<String> loadedNames = new HashSet<>();
        for (TeamRecord record : loaded) loadedNames.add(TeamFormatting.key(record.team.name()));
        for (TeamRecord record : loaded) {
            Team team = record.team;
            String nameKey = TeamFormatting.key(team.name());
            String prefixKey = TeamFormatting.key(team.prefix());
            if (!keyAvailable(prefixKey, team) || loadedNames.contains(prefixKey) && !prefixKey.equals(nameKey)) {
                int maximumLength = Math.min(64, Math.max(1, plugin.getConfig().getInt("teams.team-prefix-length", 4)));
                String replacement = availablePrefix(TeamFormatting.plain(team.prefix()), maximumLength, loadedNames, nameKey);
                if (replacement == null) throw new IllegalStateException("Could not resolve duplicate team prefix for " + team.id());
                database.<Void>submit(connection -> {
                    try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET prefix=? WHERE id=?")) {
                        update.setString(1, replacement);
                        update.setString(2, team.id().toString());
                        update.executeUpdate();
                    }
                    return null;
                }).get(30, TimeUnit.SECONDS);
                plugin.getLogger().warning("Changed duplicate or ambiguous prefix for team " + team.id() + " to " + replacement);
                team.setPrefix(replacement);
            }
            if (record.homeWorld != null) {
                World world = Bukkit.getWorld(UUID.fromString(record.homeWorld));
                if (world != null) team.setHome(new Location(world, record.homeX, record.homeY, record.homeZ, record.homeYaw, record.homePitch));
            }
            for (WarpRecord warp : record.warps) {
                World world = Bukkit.getWorld(warp.worldId);
                if (world != null) team.setWarp(warp.name, new Location(world, warp.x, warp.y, warp.z, warp.yaw, warp.pitch), warp.passwordHash);
            }
            if (record.storage != null) loadStorage(team, record.storage);
            try { team.setBanner(TeamBanners.decode(record.banner)); }
            catch (RuntimeException invalidBanner) {
                plugin.getLogger().log(Level.WARNING, "Could not read team banner " + team.id()
                    + "; showing a plain banner and preserving the stored value until an editor saves a replacement", invalidBanner);
            }
            if (record.legacyRank) {
                TeamRank chosen = TeamRank.NETHERITE;
                int occupiedRows = occupiedStorageRows(team.storage());
                for (TeamRank rank : TeamRank.values()) {
                    if (rank.members(plugin.getConfig()) >= team.members().size()
                        && rank.warps(plugin.getConfig()) >= team.warps().size()
                        && rank.rows(plugin.getConfig()) >= occupiedRows) { chosen = rank; break; }
                }
                team.setRank(chosen);
                String rankName = chosen.name();
                database.<Void>submit(connection -> {
                    try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET team_rank=? WHERE id=? AND team_rank IS NULL")) {
                        update.setString(1, rankName); update.setString(2, team.id().toString()); update.executeUpdate();
                    }
                    return null;
                }).get(30, TimeUnit.SECONDS);
            }
            resizeStorage(team);
            register(team);
        }
        alliances.load();
        List<SoloRecord> ratings = database.submit(connection -> {
            List<SoloRecord> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT player_uuid,points,wins,losses FROM player_points")) {
                while (rs.next()) rows.add(new SoloRecord(UUID.fromString(rs.getString("player_uuid")), new SoloStats(rs.getInt("points"), rs.getInt("wins"), rs.getInt("losses"))));
            } return rows;
        }).get(30, TimeUnit.SECONDS);
        for (SoloRecord rating : ratings) soloStats.put(rating.playerId, rating.stats);
        List<Map.Entry<UUID, String>> loadedPlayerNames = database.submit(connection -> {
            List<Map.Entry<UUID, String>> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT player_uuid,last_name FROM player_names")) {
                while (rs.next()) rows.add(Map.entry(UUID.fromString(rs.getString(1)), rs.getString(2)));
            }
            return rows;
        }).get(30, TimeUnit.SECONDS);
        for (Map.Entry<UUID, String> entry : loadedPlayerNames) playerNames.put(entry.getKey(), entry.getValue());
        for (Team team : teams.values()) {
            for (UUID memberId : team.members().keySet()) {
                if (playerNames.containsKey(memberId)) continue;
                String cachedName = Bukkit.getOfflinePlayer(memberId).getName();
                if (cachedName != null) rememberPlayerName(memberId, cachedName);
            }
        }
        for (SoloRecord rating : ratings) {
            if (playerNames.containsKey(rating.playerId)) continue;
            String cachedName = Bukkit.getOfflinePlayer(rating.playerId).getName();
            if (cachedName != null) rememberPlayerName(rating.playerId, cachedName);
        }
        refreshSoloRankingAsync();
        List<PointsApiClient.Balance> initialBalances = new ArrayList<>(teams.size() + soloStats.size());
        for (Team team : teams.values()) {
            initialBalances.add(new PointsApiClient.Balance("team", team.id(), team.points(), team.wins(), team.losses(), team.name(), team.prefix(), reportedMemberCount(team)));
        }
        for (Map.Entry<UUID, SoloStats> entry : soloStats.entrySet()) {
            initialBalances.add(new PointsApiClient.Balance("player", entry.getKey(), entry.getValue().points(), entry.getValue().wins(), entry.getValue().losses(),
                playerNames.getOrDefault(entry.getKey(), "Unknown"), null, null));
        }
        database.points().start(initialBalances);
        ranked(); // Publish an initial snapshot before asynchronous placeholder requests.
    }

    public boolean isLoaded() { return true; }

    public CompletableFuture<Void> syncLeaderboardProfiles() {
        if (operationsStopping || !plugin.isEnabled())
            return CompletableFuture.failedFuture(new IllegalStateException("Plugin is shutting down"));
        return awaitTeamProfileMutations().thenCompose(ignored -> {
            if (operationsStopping || !plugin.isEnabled())
                return CompletableFuture.failedFuture(new IllegalStateException("Plugin is shutting down"));
            List<PointsApiClient.Balance> profiles = new ArrayList<>(teams.size() + soloStats.size());
            for (Team team : teams.values()) {
                profiles.add(new PointsApiClient.Balance("team", team.id(), team.points(), team.wins(), team.losses(),
                    team.name(), team.prefix(), reportedMemberCount(team)));
            }
            for (Map.Entry<UUID, SoloStats> entry : soloStats.entrySet()) {
                profiles.add(new PointsApiClient.Balance("player", entry.getKey(), entry.getValue().points(), entry.getValue().wins(), entry.getValue().losses(),
                    playerNames.getOrDefault(entry.getKey(), "Unknown"), null, null));
            }
            return database.points().enqueueProfileSnapshot(profiles);
        });
    }

    private CompletableFuture<Void> awaitTeamProfileMutations() {
        Set<CompletableFuture<Void>> pending = new HashSet<>(pendingTeamProfileMutations);
        pending.removeIf(CompletableFuture::isDone);
        pendingTeamProfileMutations.removeIf(CompletableFuture::isDone);
        if (pending.isEmpty()) return CompletableFuture.completedFuture(null);
        return CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new))
            .thenCompose(ignored -> awaitTeamProfileMutations());
    }

    private CompletableFuture<Void> trackTeamProfileMutation(CompletableFuture<Void> mutation) {
        pendingTeamProfileMutations.add(mutation);
        mutation.whenComplete((ignored, error) -> pendingTeamProfileMutations.remove(mutation));
        return mutation;
    }

    public Collection<Team> all() { return Collections.unmodifiableCollection(teams.values()); }
    public Team byId(UUID id) { return teams.get(id); }
    public Team byPlayer(UUID player) { return byPlayer.get(player); }
    public TeamAllianceService alliances() { return alliances; }

    public boolean membershipChangePending(UUID player) {
        return pendingMemberAdditions.contains(player) || pendingMemberRemovals.contains(player);
    }

    public boolean rosterChangePending(Team team) {
        return teamWideChangePending(team) || pendingRosterAdditions.containsKey(team.id())
            || pendingTeamRoleChanges.contains(team.id())
            || team.members().keySet().stream().anyMatch(this::membershipChangePending);
    }

    public boolean teamWideChangePending(Team team) {
        return pendingDisbands.contains(team.id()) || alliances.changePending(team);
    }

    private void finishRosterAddition(UUID teamId, UUID playerId) {
        pendingMemberAdditions.remove(playerId);
        pendingRosterAdditions.computeIfPresent(teamId, (ignored, count) -> count <= 1 ? null : count - 1);
    }

    private boolean beginTeamMutation(Team team, boolean changesRoster) {
        if (team == null) return false;
        synchronized (teamMutationLock) {
            UUID id = team.id();
            if (teams.get(id) != team || pendingDisbands.contains(id) || !pendingTeamMutations.add(id)) return false;
            if (changesRoster) pendingTeamRoleChanges.add(id);
            return true;
        }
    }

    private boolean beginDisband(Team team) {
        if (team == null) return false;
        synchronized (teamMutationLock) {
            UUID id = team.id();
            if (teams.get(id) != team || pendingDisbands.contains(id) || pendingTeamMutations.contains(id)
                || rosterChangePending(team)) return false;
            pendingTeamMutations.add(id);
            pendingDisbands.add(id);
            return true;
        }
    }

    private void finishTeamMutation(UUID teamId) {
        synchronized (teamMutationLock) {
            pendingTeamMutations.remove(teamId);
            pendingTeamRoleChanges.remove(teamId);
        }
    }

    private void finishDisband(UUID teamId) {
        synchronized (teamMutationLock) {
            pendingDisbands.remove(teamId);
            pendingTeamMutations.remove(teamId);
        }
    }
    public Team find(String nameOrPrefix) {
        if (nameOrPrefix == null) return null;
        try { Team identified = byId(UUID.fromString(nameOrPrefix)); if (identified != null) return identified; }
        catch (IllegalArgumentException ignored) { }
        String key = TeamFormatting.key(nameOrPrefix.replace("[", "").replace("]", ""));
        Team exact = byName.get(key);
        if (exact != null) return exact;
        return teams.values().stream().filter(t -> TeamFormatting.key(t.prefix()).equals(key)).findFirst().orElse(null);
    }
    public List<Team> ranked() {
        if (!Bukkit.isPrimaryThread()) return rankedTeams;
        int tick = Bukkit.getCurrentTick();
        if (rankedTeamsTick != tick) {
            rankedTeams = teams.values().stream()
                .filter(team -> team.wins() > 0 || team.losses() > 0)
                .filter(team -> team.points() != startPoints)
                .sorted(Comparator.comparingInt(Team::points).reversed()
                .thenComparing(team -> team.id().toString())).toList();
            rankedTeamsTick = tick;
        }
        return rankedTeams;
    }

    /** Publish mutations even when every leaderboard consumer requests placeholders asynchronously. */
    private void invalidateTeamRanking() {
        rankedTeamsTick = Integer.MIN_VALUE;
        if (teamRankingRefreshQueued || !plugin.isEnabled()) return;
        teamRankingRefreshQueued = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            teamRankingRefreshQueued = false;
            ranked();
        });
    }
    public SoloStats soloStats(UUID player) { return soloStats.getOrDefault(player, new SoloStats(startPoints, 0, 0)); }
    public boolean soloResultPending(UUID player) { return pendingSoloResults.contains(player); }
    public boolean teamResultPending(UUID teamId) { return pendingTeamResults.contains(teamId); }
    public synchronized List<Map.Entry<UUID, SoloStats>> soloRanked() {
        AccountService accounts = ((StrafeSMPCore) plugin).getAccountService();
        if (accounts == null || !accounts.enabled()) return soloRanking;
        long now = System.currentTimeMillis(), revision = accounts.tierStatusRevision();
        if (visibleRankingSource != soloRanking || visibleRankingRevision != revision || now >= visibleRankingUntil) {
            visibleSoloRanking = soloRanking.stream().filter(entry -> accounts.rankingVisible(entry.getKey())).toList();
            visibleRankingSource = soloRanking;
            visibleRankingRevision = revision;
            visibleRankingUntil = now + 1000;
        }
        return visibleSoloRanking;
    }
    public boolean rankingVisible(UUID playerId) {
        AccountService accounts = ((StrafeSMPCore) plugin).getAccountService();
        return accounts == null || accounts.rankingVisible(playerId);
    }
    public void startTierRankingRefresh() {
        AccountService accounts = ((StrafeSMPCore) plugin).getAccountService();
        if (accounts == null || !accounts.enabled()) return;
        refreshTierRankings();
        Bukkit.getScheduler().runTaskTimer(plugin, this::refreshTierRankings, 300L, 300L);
    }
    public CompletableFuture<Void> refreshTierRankings() {
        AccountService accounts = ((StrafeSMPCore) plugin).getAccountService();
        if (accounts == null || !accounts.enabled()) return CompletableFuture.completedFuture(null);
        if (!tierRankingRefreshInFlight.compareAndSet(false, true)) return CompletableFuture.completedFuture(null);
        Set<UUID> ids = new HashSet<>(soloStats.keySet());
        for (Team team : teams.values()) ids.addAll(team.members().keySet());
        return accounts.getTierBanned(ids).thenAccept(ignored -> { })
            .whenComplete((ignored, error) -> tierRankingRefreshInFlight.set(false));
    }
    public String soloPlayerName(UUID playerId) {
        return playerNames.getOrDefault(playerId, "None");
    }
    public String teamPlayerName(UUID playerId) {
        return playerNames.getOrDefault(playerId, playerId.toString().substring(0, 8));
    }

    /** Returns a cached player name, or null when no name is known, without loading a profile. */
    public String cachedPlayerName(UUID playerId) {
        return playerNames.get(playerId);
    }

    public UUID knownPlayerId(String nameOrUuid) {
        try {
            UUID id = UUID.fromString(nameOrUuid);
            if (playerNames.containsKey(id) || soloStats.containsKey(id)) return id;
        } catch (IllegalArgumentException ignored) {
            // A player name was supplied instead of a UUID.
        }
        return playerNames.entrySet().stream()
            .filter(entry -> entry.getValue().equalsIgnoreCase(nameOrUuid))
            .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    public List<String> knownPlayerNames() {
        return playerNames.values().stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private void refreshSoloRankingAsync() {
        long revision = soloRankingRevision.incrementAndGet();
        List<Map.Entry<UUID, SoloStats>> snapshot = new ArrayList<>(soloStats.entrySet());
        CompletableFuture.supplyAsync(() -> sortedSoloRanking(snapshot)).thenAccept(sorted -> runMain(() -> {
            if (soloRankingRevision.get() == revision) soloRanking = sorted;
        }));
    }

    private List<Map.Entry<UUID, SoloStats>> sortedSoloRanking(List<Map.Entry<UUID, SoloStats>> entries) {
        return entries.stream()
            // Imported/registered balances can use a different baseline without any games played.
            .filter(entry -> entry.getValue().wins() > 0 || entry.getValue().losses() > 0)
            .filter(entry -> entry.getValue().points() != startPoints)
            .map(entry -> Map.entry(entry.getKey(), entry.getValue()))
            .sorted(Comparator.<Map.Entry<UUID, SoloStats>>comparingInt(entry -> entry.getValue().points()).reversed()
                .thenComparing(entry -> entry.getKey().toString()))
            .toList();
    }

    /** Reload saved point balances, pulling the API mirror first when central points are enabled. */
    public CompletableFuture<Void> refreshPoints(String selector) {
        Set<String> subjectTypes = switch (selector.toLowerCase(Locale.ROOT)) {
            case "solo" -> Set.of("player");
            case "team" -> Set.of("team");
            case "all" -> Set.of("team", "player");
            default -> Set.of();
        };
        if (subjectTypes.isEmpty()) return CompletableFuture.failedFuture(new IllegalArgumentException("Refresh type must be solo, team, or all"));
        CompletableFuture<Void> authoritative = database.points().remoteEnabled()
            ? database.points().refreshNow(subjectTypes)
            : CompletableFuture.completedFuture(null);
        return authoritative.thenCompose(ignored -> database.submit(connection -> {
            List<LocalPointBalance> balances = new ArrayList<>();
            if (subjectTypes.contains("team")) {
                try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                    "SELECT id,points,wins,losses,name FROM teams")) {
                    while (rows.next()) balances.add(new LocalPointBalance(true, UUID.fromString(rows.getString(1)),
                        rows.getInt(2), rows.getInt(3), rows.getInt(4), rows.getString(5)));
                }
            }
            if (subjectTypes.contains("player")) {
                try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                    "SELECT player_points.player_uuid,player_points.points,player_points.wins,player_points.losses,player_names.last_name "
                        + "FROM player_points LEFT JOIN player_names ON player_names.player_uuid=player_points.player_uuid")) {
                    while (rows.next()) balances.add(new LocalPointBalance(false, UUID.fromString(rows.getString(1)),
                        rows.getInt(2), rows.getInt(3), rows.getInt(4), rows.getString(5)));
                }
            }
            return List.copyOf(balances);
        })).thenCompose(balances -> runMainFuture(() -> {
            if (subjectTypes.contains("player")) soloStats.clear();
            for (LocalPointBalance balance : balances) {
                if (balance.team()) {
                    Team team = teams.get(balance.id());
                    if (team != null) {
                        team.setPoints(balance.points());
                        team.setRecord(balance.wins(), balance.losses());
                        invalidateTeamRanking();
                    }
                } else {
                    soloStats.put(balance.id(), new SoloStats(balance.points(), balance.wins(), balance.losses()));
                    if (usablePlayerName(balance.displayName())) playerNames.put(balance.id(), balance.displayName());
                }
            }
        })).thenCompose(ignored -> subjectTypes.contains("player") ? refreshSoloRankingAndWait() : CompletableFuture.completedFuture(null));
    }

    private CompletableFuture<Void> refreshSoloRankingAndWait() {
        long revision = soloRankingRevision.incrementAndGet();
        List<Map.Entry<UUID, SoloStats>> snapshot = new ArrayList<>(soloStats.entrySet());
        return CompletableFuture.supplyAsync(() -> sortedSoloRanking(snapshot)).thenCompose(sorted -> runMainFuture(() -> {
            if (soloRankingRevision.get() == revision) soloRanking = sorted;
        }));
    }

    private CompletableFuture<Void> runMainFuture(Runnable task) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        Runnable apply = () -> {
            try { task.run(); result.complete(null); }
            catch (Throwable error) { result.completeExceptionally(error); }
        };
        if (Bukkit.isPrimaryThread()) apply.run();
        else if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, apply);
        else result.completeExceptionally(new IllegalStateException("Plugin is disabled"));
        return result;
    }

    private void applyRemoteBalances(List<PointsApiClient.Balance> balances) {
        remoteBalanceUpdates.addAll(balances);
        if (remoteBalanceUpdateScheduled.compareAndSet(false, true)) runMain(this::applyRemoteBalanceBatch);
    }

    private void applyRemoteBalanceBatch() {
        int processed = 0;
        PointsApiClient.Balance balance;
        while (processed++ < 1000 && (balance = remoteBalanceUpdates.poll()) != null) {
            if (balance.subjectType().equals("team")) {
                Team team = teams.get(balance.subjectId());
                if (team != null) {
                    team.setPoints(balance.points());
                    team.setRecord(balance.wins(), balance.losses());
                    invalidateTeamRanking();
                }
            } else if (balance.subjectType().equals("player")) {
                soloStats.put(balance.subjectId(), new SoloStats(balance.points(), balance.wins(), balance.losses()));
                if (usablePlayerName(balance.displayName())) playerNames.put(balance.subjectId(), balance.displayName());
            }
        }
        if (!remoteBalanceUpdates.isEmpty()) {
            Bukkit.getScheduler().runTaskLater(plugin, this::applyRemoteBalanceBatch, 1L);
            return;
        }
        remoteBalanceUpdateScheduled.set(false);
        scheduleRemoteRankingRefresh();
        if (!remoteBalanceUpdates.isEmpty() && remoteBalanceUpdateScheduled.compareAndSet(false, true)) runMain(this::applyRemoteBalanceBatch);
    }

    private void scheduleRemoteRankingRefresh() {
        if (!remoteRankingRefreshScheduled.compareAndSet(false, true)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            remoteRankingRefreshScheduled.set(false);
            refreshSoloRankingAsync();
        }, 20L);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        rememberPlayerName(event.getPlayer().getUniqueId(), event.getPlayer().getName());
    }

    public void rememberPlayerName(UUID playerId, String name) {
        if (name == null || name.isBlank()) return;
        String previous = playerNames.put(playerId, name);
        if (name.equals(previous)) return;
        database.submit(connection -> {
            connection.setAutoCommit(false);
            try (PreparedStatement rated = connection.prepareStatement("SELECT 1 FROM player_points WHERE player_uuid=?")) {
                rated.setString(1, playerId.toString());
                try (ResultSet rows = rated.executeQuery()) {
                    if (rows.next()) database.points().enqueueProfile(connection, "player", playerId, name, null, null);
                }
            }
            try (PreparedStatement update = connection.prepareStatement("UPDATE player_names SET last_name=? WHERE player_uuid=?")) {
                update.setString(1, name);
                update.setString(2, playerId.toString());
                if (update.executeUpdate() > 0) { connection.commit(); return null; }
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO player_names(player_uuid,last_name) VALUES(?,?)")) {
                insert.setString(1, playerId.toString());
                insert.setString(2, name);
                insert.executeUpdate();
            }
            connection.commit();
            return null;
        }).exceptionally(error -> {
            plugin.getLogger().warning("Could not save player name for solo leaderboard: " + error.getMessage());
            return null;
        });
    }
    /** Returns the same live inventory to every viewer of a team's shared chest. Call on the server thread. */
    public Inventory storageInventory(Team team, String title) {
        if (quarantinedStorageTeams.contains(team.id()))
            throw new IllegalStateException("Team chest data is quarantined for " + team.id());
        refreshStorageCapacity(team);
        return storageInventories.computeIfAbsent(team.id(), ignored -> {
            Inventory inventory = Bukkit.createInventory(new SharedStorageHolder(team.id()), storageSize(team), title);
            inventory.setContents(Arrays.copyOf(team.storage(), inventory.getSize()));
            return inventory;
        });
    }

    /** Current shared instance, or null when no chest is cached. Server thread only. */
    public Inventory currentStorageInventory(UUID teamId) {
        return storageInventories.get(teamId);
    }

    public void forgetStorageInventory(UUID teamId, Inventory inventory) {
        if (!Bukkit.isPrimaryThread()) {
            runMain(() -> forgetStorageInventory(teamId, inventory));
            return;
        }
        if (storageInventories.get(teamId) != inventory || !inventory.getViewers().isEmpty()) return;
        Team team = teams.get(teamId);
        if (team != null && !storageStopping) {
            // A database callback can run before the deferred click/close task.
            // Capture the live contents before considering this inventory clean.
            saveStorage(team, inventory.getContents());
        }
        StorageSave save = storageSaves.get(teamId);
        if (save != null && (save.writing || !Arrays.equals(save.latest, save.persisted))) storageEvictionRequested.add(teamId);
        else {
            storageEvictionRequested.remove(teamId);
            storageInventories.remove(teamId, inventory);
            storageSaves.remove(teamId);
        }
    }

    public static boolean isSharedStorage(Inventory inventory) {
        return inventory.getHolder() instanceof SharedStorageHolder;
    }

    public static UUID sharedStorageTeamId(Inventory inventory) {
        return inventory.getHolder() instanceof SharedStorageHolder holder ? holder.teamId : null;
    }

    /** A viewer must still belong to this active team, unless explicitly using admin access. */
    public boolean canAccessStorage(org.bukkit.entity.Player viewer, UUID teamId) {
        Team team = teams.get(teamId);
        return team != null && !quarantinedStorageTeams.contains(teamId) && !pendingDisbands.contains(teamId)
            && !pendingMemberRemovals.contains(viewer.getUniqueId())
            && (team.role(viewer.getUniqueId()) != null || viewer.hasPermission("strafesmpcore.admin"));
    }

    public boolean storageQuarantined(UUID teamId) { return quarantinedStorageTeams.contains(teamId); }

    private void loadStorage(Team team, String encoded) {
        try {
            team.setStorage(decodeItems(encoded));
        } catch (RuntimeException error) {
            quarantinedStorageTeams.add(team.id());
            plugin.getLogger().log(Level.SEVERE,
                "Team chest data for " + team.id() + " is invalid; chest access is disabled and the stored database value is preserved.", error);
        }
    }

    private void closeStorageViewer(UUID playerId, UUID teamId) {
        org.bukkit.entity.Player player = Bukkit.getPlayer(playerId);
        if (player != null && teamId.equals(sharedStorageTeamId(player.getOpenInventory().getTopInventory()))) {
            player.closeInventory();
        }
    }

    private void closeStorageViewers(UUID teamId) {
        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) closeStorageViewer(player.getUniqueId(), teamId);
    }

    public CompletableFuture<Team> create(UUID owner, String rawName) {
        String name;
        try { name = TeamFormatting.name(rawName, plugin.getConfig().getInt("teams.team-name-length", 32)); }
        catch (IllegalArgumentException ignored) { return CompletableFuture.failedFuture(new IllegalArgumentException("invalid-name")); }
        if (TeamBlacklist.blocks(name, blacklistWords.names())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("blacklisted-name"));
        }
        String nameKey = TeamFormatting.key(name);
        if (byPlayer.containsKey(owner) || pendingMemberAdditions.contains(owner)) return CompletableFuture.failedFuture(new IllegalArgumentException("already"));
        if (!pendingMemberAdditions.add(owner)) return CompletableFuture.failedFuture(new IllegalArgumentException("already"));
        if (!keyAvailable(nameKey, null)) {
            pendingMemberAdditions.remove(owner);
            return CompletableFuture.failedFuture(new IllegalArgumentException("exists"));
        }
        int prefixLen = Math.min(64, Math.max(1, plugin.getConfig().getInt("teams.team-prefix-length", 4)));
        String prefix = availablePrefix(TeamFormatting.plain(name), prefixLen, Set.of(), nameKey);
        if (prefix == null) {
            pendingMemberAdditions.remove(owner);
            return CompletableFuture.failedFuture(new IllegalArgumentException("no-prefix-available"));
        }
        String prefixKey = TeamFormatting.key(prefix);
        reservedNames.add(nameKey);
        reservedPrefixes.add(prefixKey);
        Team team = new Team(UUID.randomUUID(), name, prefix, owner, startPoints, 0, 0, false);
        long now = System.currentTimeMillis();
        CompletableFuture<Team> transaction = database.submit(connection -> {
            connection.setAutoCommit(false);
            if (hasTeamMembership(connection, owner)) throw new IllegalArgumentException("already");
            database.points().enqueueTeamSeed(connection, new PointsApiClient.Balance("team", team.id(), startPoints, 0, 0, name, prefix, 1));
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO teams(id,name,prefix,owner_uuid,points,created_at,team_rank) VALUES(?,?,?,?,?,?,'COPPER')")) {
                insert.setString(1, team.id().toString()); insert.setString(2, team.name()); insert.setString(3, team.prefix()); insert.setString(4, owner.toString()); insert.setInt(5, startPoints); insert.setLong(6, now); insert.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_members(player_uuid,team_id,role,joined_at) VALUES(?,?,?,?)")) {
                insert.setString(1, owner.toString()); insert.setString(2, team.id().toString()); insert.setString(3, Team.Role.OWNER.name()); insert.setLong(4, now); insert.executeUpdate();
            }
            enqueueTeamProfile(connection, team.id());
            connection.commit();
            return team;
        });
        return onMainCompletion(transaction, value -> register(team), () -> {
            pendingMemberAdditions.remove(owner);
            reservedNames.remove(nameKey);
            reservedPrefixes.remove(prefixKey);
        });
    }

    public void invite(UUID inviter, UUID target) {
        Team team = byPlayer.get(inviter);
        if (team == null || !team.hasPermission(inviter)) throw new IllegalArgumentException("permission");
        invite(team, target);
    }

    public void invite(Team team, UUID target) {
        if (byPlayer.containsKey(target)) throw new IllegalArgumentException("already");
        if (team.members().size() >= memberCap(team)) throw new IllegalArgumentException("full");
        invitedTeams(target);
        invitations.computeIfAbsent(target, ignored -> new ConcurrentHashMap<>())
                .put(team.id(), new Invitation(team.id(), System.currentTimeMillis() + 120_000));
    }

    public List<Team> invitedTeams(UUID player) {
        Map<UUID, Invitation> pending = invitations.get(player);
        if (pending == null) return List.of();
        long now = System.currentTimeMillis();
        pending.values().removeIf(invite -> invite.expiresAt < now || !teams.containsKey(invite.teamId) || pendingDisbands.contains(invite.teamId));
        if (pending.isEmpty()) { invitations.remove(player, pending); return List.of(); }
        return pending.keySet().stream().map(teams::get).filter(Objects::nonNull)
                .sorted(Comparator.comparing(team -> TeamFormatting.plain(team.name()), String.CASE_INSENSITIVE_ORDER)).toList();
    }

    public Team invitationTeam(UUID player) {
        List<Team> pending = invitedTeams(player);
        return pending.size() == 1 ? pending.getFirst() : null;
    }

    public CompletableFuture<HistoryClear> clearHistory(HistoryScope scope, UUID target) {
        return database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                int teamBattles = 0;
                int soloBattles = 0;
                if (scope == HistoryScope.TEAM || scope == HistoryScope.ALL) {
                    try (PreparedStatement delete = connection.prepareStatement(target == null
                        ? "DELETE FROM team_battles" : "DELETE FROM team_battles WHERE team_a=? OR team_b=?")) {
                        if (target != null) {
                            delete.setString(1, target.toString());
                            delete.setString(2, target.toString());
                        }
                        teamBattles = delete.executeUpdate();
                    }
                }
                if (scope == HistoryScope.PLAYER || scope == HistoryScope.ALL) {
                    try (PreparedStatement delete = connection.prepareStatement(target == null
                        ? "DELETE FROM solo_battles" : "DELETE FROM solo_battles WHERE player_a=? OR player_b=?")) {
                        if (target != null) {
                            delete.setString(1, target.toString());
                            delete.setString(2, target.toString());
                        }
                        soloBattles = delete.executeUpdate();
                    }
                }
                connection.commit();
                return new HistoryClear(teamBattles, soloBattles);
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
    }

    public CompletableFuture<Team> accept(UUID player) {
        List<Team> pending = invitedTeams(player);
        if (pending.size() > 1) return CompletableFuture.failedFuture(new IllegalArgumentException("invite-select"));
        if (pending.isEmpty()) return CompletableFuture.failedFuture(new IllegalArgumentException("expired"));
        return accept(player, pending.getFirst().id());
    }

    public CompletableFuture<Team> accept(UUID player, UUID teamId) {
        invitedTeams(player);
        Map<UUID, Invitation> pending = invitations.get(player);
        Invitation invitation = pending == null ? null : pending.get(teamId);
        if (invitation == null || invitation.expiresAt < System.currentTimeMillis()) return CompletableFuture.failedFuture(new IllegalArgumentException("expired"));
        Team team = teams.get(invitation.teamId);
        if (team == null || byPlayer.containsKey(player) || pendingDisbands.contains(invitation.teamId)) return CompletableFuture.failedFuture(new IllegalArgumentException("invalid"));
        if (!pendingMemberAdditions.add(player)) return CompletableFuture.failedFuture(new IllegalArgumentException("already"));
        pendingRosterAdditions.merge(team.id(), 1, Integer::sum);
        int memberLimit = memberCap(team);
        return onMainCompletion(database.submit(connection -> {
            connection.setAutoCommit(false);
            lockTeamRow(connection, team.id());
            if (hasTeamMembership(connection, player)) throw new IllegalArgumentException("already");
            if (countTeamMembers(connection, team.id()) >= memberLimit) throw new IllegalArgumentException("full");
            try (PreparedStatement statement = connection.prepareStatement("INSERT INTO team_members(player_uuid,team_id,role,joined_at) VALUES(?,?,?,?)")) {
                statement.setString(1, player.toString()); statement.setString(2, team.id().toString()); statement.setString(3, Team.Role.MEMBER.name()); statement.setLong(4, System.currentTimeMillis()); statement.executeUpdate();
            }
            enqueueTeamProfile(connection, team.id());
            connection.commit();
            return team;
        }), joined -> {
            team.addMember(player, Team.Role.MEMBER); byPlayer.put(player, team); invitations.remove(player);
            notifyChatMembershipChanged(player);
        }, () -> finishRosterAddition(team.id(), player));
    }

    /** Adds a player to the selected team for a server administrator, bypassing only the configured member cap. */
    public CompletableFuture<Team> forceJoin(UUID player, Team team) {
        if (team == null || teams.get(team.id()) != team || pendingDisbands.contains(team.id()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid"));
        if (byPlayer.containsKey(player) || pendingMemberRemovals.contains(player) || !pendingMemberAdditions.add(player))
            return CompletableFuture.failedFuture(new IllegalArgumentException("already"));
        pendingRosterAdditions.merge(team.id(), 1, Integer::sum);
        CompletableFuture<Team> transaction = database.submit(connection -> {
            connection.setAutoCommit(false);
            lockTeamRow(connection, team.id());
            if (hasTeamMembership(connection, player)) throw new IllegalArgumentException("already");
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_members(player_uuid,team_id,role,joined_at) VALUES(?,?,?,?)")) {
                insert.setString(1, player.toString());
                insert.setString(2, team.id().toString());
                insert.setString(3, Team.Role.MEMBER.name());
                insert.setLong(4, System.currentTimeMillis());
                insert.executeUpdate();
            }
            enqueueTeamProfile(connection, team.id());
            connection.commit();
            return team;
        });
        return onMainCompletion(transaction, joined -> {
            team.addMember(player, Team.Role.MEMBER); byPlayer.put(player, team); invitations.remove(player);
            notifyChatMembershipChanged(player);
        }, () -> finishRosterAddition(team.id(), player));
    }

    public void decline(UUID player) {
        List<Team> pending = invitedTeams(player);
        if (pending.size() > 1) throw new IllegalArgumentException("invite-select");
        if (pending.isEmpty()) throw new IllegalArgumentException("expired");
        decline(player, pending.getFirst().id());
    }

    public void decline(UUID player, UUID teamId) {
        invitedTeams(player);
        Map<UUID, Invitation> pending = invitations.get(player);
        if (pending == null || pending.remove(teamId) == null) throw new IllegalArgumentException("expired");
        if (pending.isEmpty()) invitations.remove(player, pending);
    }

    public CompletableFuture<LeaveOutcome> leave(UUID player) {
        return leave(player, true);
    }

    /** An administrator must explicitly confirm deletion of a player's last-member team. */
    public CompletableFuture<LeaveOutcome> adminRemovePlayer(UUID player, boolean allowDisband) {
        return leave(player, allowDisband);
    }

    private CompletableFuture<LeaveOutcome> leave(UUID player, boolean allowDisband) {
        Team team = byPlayer.get(player);
        if (team == null) return CompletableFuture.failedFuture(new IllegalArgumentException("no-team"));
        if (pendingRankPurchases.contains(team.id())) return CompletableFuture.failedFuture(new IllegalStateException("upgrade-pending"));
        if (!pendingMemberRemovals.add(player)) return CompletableFuture.failedFuture(new IllegalStateException("removal-pending"));
        closeStorageViewer(player, team.id());
        CompletableFuture<LeaveOutcome> transaction = database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                UUID ownerId;
                try (PreparedStatement query = connection.prepareStatement("SELECT owner_uuid FROM teams WHERE id=?")) {
                    query.setString(1, team.id().toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new IllegalArgumentException("no-team");
                        ownerId = UUID.fromString(rows.getString(1));
                    }
                }
                List<MemberRecord> members = readTeamMembers(connection, team.id());
                if (members.stream().noneMatch(member -> member.playerId().equals(ownerId)))
                    throw new IllegalStateException("Team owner has no membership row: " + team.id());
                if (members.stream().noneMatch(member -> member.playerId().equals(player)))
                    throw new IllegalArgumentException("no-team");

                if (ownerId.equals(player) && members.size() == 1) {
                    if (!allowDisband) throw new IllegalArgumentException("last-member");
                    database.points().enqueueDelete(connection, UUID.randomUUID(), "team", team.id(), "team-owner-left");
                    try (PreparedStatement delete = connection.prepareStatement("DELETE FROM teams WHERE id=? AND owner_uuid=?")) {
                        delete.setString(1, team.id().toString());
                        delete.setString(2, ownerId.toString());
                        if (delete.executeUpdate() != 1) throw new IllegalStateException("Team changed while owner was leaving: " + team.id());
                    }
                    connection.commit();
                    return new LeaveOutcome(true, false, null, Map.of());
                }

                UUID committedOwner = ownerId;
                boolean transferred = ownerId.equals(player);
                if (transferred) {
                    Comparator<MemberRecord> successorOrder = Comparator
                        .comparingInt((MemberRecord member) -> member.role() == Team.Role.MANAGER ? 0 : 1)
                        .thenComparingLong(MemberRecord::joinedAt)
                        .thenComparing(member -> member.playerId().toString());
                    MemberRecord successor = members.stream().filter(member -> !member.playerId().equals(player))
                        .min(successorOrder).orElseThrow(() -> new IllegalStateException("Team has no eligible owner successor: " + team.id()));
                    committedOwner = successor.playerId();
                    try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET owner_uuid=? WHERE id=? AND owner_uuid=?")) {
                        update.setString(1, committedOwner.toString());
                        update.setString(2, team.id().toString());
                        update.setString(3, ownerId.toString());
                        if (update.executeUpdate() != 1) throw new IllegalStateException("Team owner changed while leaving: " + team.id());
                    }
                }
                normalizeOwnerRole(connection, team.id(), committedOwner);
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM team_members WHERE team_id=? AND player_uuid=?")) {
                    delete.setString(1, team.id().toString());
                    delete.setString(2, player.toString());
                    if (delete.executeUpdate() != 1) throw new IllegalArgumentException("no-team");
                }
                enqueueTeamProfile(connection, team.id());
                Map<UUID, Team.Role> committedMembers = readMemberRoles(connection, team.id());
                if (committedMembers.get(committedOwner) != Team.Role.OWNER)
                    throw new IllegalStateException("Team owner role did not persist: " + team.id());
                connection.commit();
                return new LeaveOutcome(false, transferred, committedOwner, committedMembers);
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, outcome -> {
            closeStorageViewer(player, team.id());
            if (outcome.teamDeleted()) unregister(team);
            else applyMembershipSnapshot(team, outcome.ownerId(), outcome.members());
        }, () -> pendingMemberRemovals.remove(player));
    }

    /** Administrator removal is transactionally restricted to a current non-owner member. */
    public CompletableFuture<Void> adminRemoveMember(Team team, UUID target) {
        if (team == null || teams.get(team.id()) != team || pendingDisbands.contains(team.id()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid"));
        if (!pendingMemberRemovals.add(target)) return CompletableFuture.failedFuture(new IllegalStateException("removal-pending"));
        closeStorageViewer(target, team.id());
        CompletableFuture<MembershipSnapshot> transaction = database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                UUID ownerId;
                try (PreparedStatement query = connection.prepareStatement("SELECT owner_uuid FROM teams WHERE id=?")) {
                    query.setString(1, team.id().toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new IllegalArgumentException("invalid");
                        ownerId = UUID.fromString(rows.getString(1));
                    }
                }
                if (target.equals(ownerId)) throw new IllegalArgumentException("owner-target");
                normalizeOwnerRole(connection, team.id(), ownerId);
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM team_members WHERE team_id=? AND player_uuid=? AND player_uuid<>? AND role<>'OWNER'")) {
                    delete.setString(1, team.id().toString());
                    delete.setString(2, target.toString());
                    delete.setString(3, ownerId.toString());
                    if (delete.executeUpdate() != 1) throw new IllegalArgumentException("not-a-member");
                }
                enqueueTeamProfile(connection, team.id());
                Map<UUID, Team.Role> members = readMemberRoles(connection, team.id());
                if (members.get(ownerId) != Team.Role.OWNER)
                    throw new IllegalStateException("Team owner role did not persist: " + team.id());
                connection.commit();
                return new MembershipSnapshot(ownerId, members);
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, snapshot -> {
            closeStorageViewer(target, team.id());
            applyMembershipSnapshot(team, snapshot.ownerId(), snapshot.members());
        }, () -> pendingMemberRemovals.remove(target)).thenApply(ignored -> null);
    }

    /** Removes a non-owner member only when the caller remains the team's owner in the database. */
    public CompletableFuture<Void> kick(UUID owner, UUID target) {
        Team team = byPlayer.get(owner);
        if (team == null || !team.owner().equals(owner)) return CompletableFuture.failedFuture(new IllegalArgumentException("permission"));
        if (owner.equals(target) || byPlayer.get(target) != team || pendingDisbands.contains(team.id()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid"));
        if (!pendingMemberRemovals.add(target)) return CompletableFuture.failedFuture(new IllegalStateException("removal-pending"));
        closeStorageViewer(target, team.id());
        CompletableFuture<Void> transaction = database.submit(connection -> {
            connection.setAutoCommit(false);
            lockTeamRow(connection, team.id());
            String storedOwner;
            try (PreparedStatement query = connection.prepareStatement("SELECT owner_uuid FROM teams WHERE id=?")) {
                query.setString(1, team.id().toString());
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new IllegalArgumentException("invalid");
                    storedOwner = rows.getString(1);
                }
            }
            if (!owner.toString().equalsIgnoreCase(storedOwner)) throw new IllegalArgumentException("permission");
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM team_members WHERE team_id=? AND player_uuid=? AND role<>'OWNER'")) {
                delete.setString(1, team.id().toString());
                delete.setString(2, target.toString());
                if (delete.executeUpdate() != 1) throw new IllegalArgumentException("invalid");
            }
            enqueueTeamProfile(connection, team.id());
            connection.commit();
            return null;
        });
        return onMainCompletion(transaction, unused -> {
            closeStorageViewer(target, team.id()); team.removeMember(target); byPlayer.remove(target, team);
            notifyChatMembershipChanged(target);
        }, () -> pendingMemberRemovals.remove(target));
    }

    public CompletableFuture<Void> disband(Team team) {
        if (!beginDisband(team)) return CompletableFuture.failedFuture(new IllegalStateException("change-pending"));
        closeStorageViewers(team.id());
        CompletableFuture<Void> transaction = database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                database.points().enqueueDelete(connection, UUID.randomUUID(), "team", team.id(), "team-disband");
                try (PreparedStatement statement = connection.prepareStatement("DELETE FROM teams WHERE id=?")) {
                    statement.setString(1, team.id().toString());
                    if (statement.executeUpdate() != 1) throw new IllegalArgumentException("invalid");
                }
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, unused -> unregister(team), () -> finishDisband(team.id()));
    }

    public CompletableFuture<Void> setRole(UUID actor, Team team, UUID target, Team.Role role) {
        return updateRole(actor, false, team, target, role);
    }

    /** Administrative role changes are called only after the command's server-admin permission check. */
    public CompletableFuture<Void> adminSetRole(Team team, UUID target, Team.Role role) {
        return updateRole(null, true, team, target, role);
    }

    private CompletableFuture<Void> updateRole(UUID actor, boolean adminOverride, Team team, UUID target, Team.Role role) {
        if (target == null || role == null)
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid-role"));
        if (!beginTeamMutation(team, true))
            return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        CompletableFuture<MembershipSnapshot> transaction = database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                UUID ownerId;
                try (PreparedStatement query = connection.prepareStatement("SELECT owner_uuid FROM teams WHERE id=?")) {
                    query.setString(1, team.id().toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new IllegalArgumentException("invalid");
                        ownerId = UUID.fromString(rows.getString(1));
                    }
                }
                if (!adminOverride && (actor == null || !actor.equals(ownerId)))
                    throw new IllegalArgumentException("permission");
                if (target.equals(ownerId)) throw new IllegalArgumentException("owner-target");
                normalizeOwnerRole(connection, team.id(), ownerId);
                Team.Role expectedRole = role == Team.Role.MANAGER ? Team.Role.MEMBER : Team.Role.MANAGER;
                try (PreparedStatement member = connection.prepareStatement("SELECT role FROM team_members WHERE team_id=? AND player_uuid=? AND player_uuid<>? AND role<>'OWNER'")) {
                    member.setString(1, team.id().toString());
                    member.setString(2, target.toString());
                    member.setString(3, ownerId.toString());
                    try (ResultSet rows = member.executeQuery()) {
                        if (!rows.next()) throw new IllegalArgumentException("not-a-member");
                        if (!expectedRole.name().equals(rows.getString("role")))
                            throw new IllegalArgumentException("invalid-role");
                    }
                }
                UUID committedOwner = ownerId;
                if (role == Team.Role.OWNER) {
                    try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET owner_uuid=? WHERE id=? AND owner_uuid=?")) {
                        update.setString(1, target.toString());
                        update.setString(2, team.id().toString());
                        update.setString(3, ownerId.toString());
                        if (update.executeUpdate() != 1) throw new IllegalStateException("Team owner changed during promotion: " + team.id());
                    }
                    committedOwner = target;
                    normalizeOwnerRole(connection, team.id(), committedOwner);
                } else {
                    try (PreparedStatement update = connection.prepareStatement("UPDATE team_members SET role=? WHERE team_id=? AND player_uuid=? AND role=?")) {
                        update.setString(1, role.name());
                        update.setString(2, team.id().toString());
                        update.setString(3, target.toString());
                        update.setString(4, expectedRole.name());
                        if (update.executeUpdate() != 1) throw new IllegalStateException("Team role changed during update: " + team.id());
                    }
                }
                Map<UUID, Team.Role> members = readMemberRoles(connection, team.id());
                if (members.get(committedOwner) != Team.Role.OWNER || members.get(target) != role
                    || members.values().stream().filter(value -> value == Team.Role.OWNER).count() != 1
                    || role == Team.Role.OWNER && members.get(ownerId) != Team.Role.MANAGER)
                    throw new IllegalStateException("Team role update did not persist: " + team.id());
                enqueueTeamProfile(connection, team.id());
                connection.commit();
                return new MembershipSnapshot(committedOwner, members);
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, snapshot -> applyMembershipSnapshot(team, snapshot.ownerId(), snapshot.members()),
            () -> finishTeamMutation(team.id())).thenApply(ignored -> null);
    }

    public CompletableFuture<Void> setPrefix(Team team, String prefix) {
        String formatted;
        try { formatted = TeamFormatting.prefix(prefix, plugin.getConfig().getInt("teams.team-prefix-length", 4)); }
        catch (IllegalArgumentException error) { return CompletableFuture.failedFuture(error); }
        if (TeamBlacklist.blocks(formatted, blacklistWords.prefixes())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("blacklisted-prefix"));
        }
        if (!beginTeamMutation(team, false)) return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        String key = TeamFormatting.key(formatted);
        if (!keyAvailable(key, team)) {
            finishTeamMutation(team.id());
            return CompletableFuture.failedFuture(new IllegalArgumentException("prefix-exists"));
        }
        if (!reservedPrefixes.add(key)) {
            finishTeamMutation(team.id());
            return CompletableFuture.failedFuture(new IllegalArgumentException("prefix-exists"));
        }
        CompletableFuture<Void> transaction = database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET prefix=? WHERE id=?")) {
                    statement.setString(1, formatted);
                    statement.setString(2, team.id().toString());
                    statement.executeUpdate();
                }
                enqueueTeamProfile(connection, team.id());
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return trackTeamProfileMutation(onMainCompletion(transaction, unused -> {
            if (teams.get(team.id()) == team) team.setPrefix(formatted);
        }, () -> {
            reservedPrefixes.remove(key);
            finishTeamMutation(team.id());
        }));
    }

    public CompletableFuture<Void> setName(Team team, String rawName) {
        String name;
        try { name = TeamFormatting.name(rawName, plugin.getConfig().getInt("teams.team-name-length", 32)); }
        catch (IllegalArgumentException ignored) { return CompletableFuture.failedFuture(new IllegalArgumentException("invalid-name")); }
        if (TeamBlacklist.blocks(name, blacklistWords.names())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("blacklisted-name"));
        }
        if (!beginTeamMutation(team, false)) return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        String newKey = TeamFormatting.key(name);
        if (!keyAvailable(newKey, team)) {
            finishTeamMutation(team.id());
            return CompletableFuture.failedFuture(new IllegalArgumentException("exists"));
        }
        if (!reservedNames.add(newKey)) {
            finishTeamMutation(team.id());
            return CompletableFuture.failedFuture(new IllegalArgumentException("exists"));
        }
        CompletableFuture<Void> transaction = database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET name=? WHERE id=?")) {
                    statement.setString(1, name);
                    statement.setString(2, team.id().toString());
                    statement.executeUpdate();
                }
                enqueueTeamProfile(connection, team.id());
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return trackTeamProfileMutation(onMainCompletion(transaction, ignored -> {
            if (teams.get(team.id()) == team) {
                byName.entrySet().removeIf(entry -> entry.getValue() == team);
                team.setName(name);
                byName.put(newKey, team);
                invalidateTeamRanking();
            }
        }, () -> {
            reservedNames.remove(newKey);
            finishTeamMutation(team.id());
        }));
    }

    public CompletableFuture<Void> setFriendlyFire(Team team, boolean enabled) {
        if (!beginTeamMutation(team, false)) return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        CompletableFuture<Void> transaction = database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET pvp_enabled=? WHERE id=?")) {
                    statement.setBoolean(1, enabled);
                    statement.setString(2, team.id().toString());
                    statement.executeUpdate();
                }
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, unused -> {
            if (teams.get(team.id()) == team) team.setFriendlyFire(enabled);
        }, () -> finishTeamMutation(team.id()));
    }

    public CompletableFuture<Void> setHome(Team team, Location location) {
        if (location == null || location.getWorld() == null)
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid-location"));
        if (!beginTeamMutation(team, false)) return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        Location snapshot = location.clone();
        CompletableFuture<Void> transaction = database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET home_world=?,home_x=?,home_y=?,home_z=?,home_yaw=?,home_pitch=? WHERE id=?")) {
                    statement.setString(1, snapshot.getWorld().getUID().toString()); statement.setDouble(2, snapshot.getX()); statement.setDouble(3, snapshot.getY()); statement.setDouble(4, snapshot.getZ()); statement.setFloat(5, snapshot.getYaw()); statement.setFloat(6, snapshot.getPitch()); statement.setString(7, team.id().toString());
                    statement.executeUpdate();
                }
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, unused -> {
            if (teams.get(team.id()) == team) team.setHome(snapshot);
        }, () -> finishTeamMutation(team.id()));
    }

    public CompletableFuture<Void> clearHome(Team team) {
        if (!beginTeamMutation(team, false)) return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        CompletableFuture<Void> transaction = database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET home_world=NULL,home_x=NULL,home_y=NULL,home_z=NULL,home_yaw=NULL,home_pitch=NULL WHERE id=?")) {
                    statement.setString(1, team.id().toString());
                    statement.executeUpdate();
                }
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, unused -> {
            if (teams.get(team.id()) == team) team.setHome(null);
        }, () -> finishTeamMutation(team.id()));
    }

    public int memberCap(Team team) { return team.rank().members(plugin.getConfig()); }
    public int warpCap(Team team) { return team.rank().warps(plugin.getConfig()); }
    public int storageRows(Team team) { return team.rank().rows(plugin.getConfig()); }
    // Compatibility for integrations which previously requested the fleet-wide cap.
    public int warpCap() { return TeamRank.NETHERITE.warps(plugin.getConfig()); }

    private static int occupiedStorageRows(ItemStack[] contents) {
        for (int index = contents.length - 1; index >= 0; index--)
            if (contents[index] != null && !contents[index].getType().isAir()) return index / 9 + 1;
        return 1;
    }
    private int storageSize(Team team) { return Math.max(storageRows(team), occupiedStorageRows(team.storage())) * 9; }
    private void resizeStorage(Team team) { team.setStorage(Arrays.copyOf(team.storage(), storageSize(team))); }

    public void refreshStorageCapacity(Team team) {
        Inventory old = storageInventories.get(team.id());
        if (old == null) { resizeStorage(team); return; }
        ItemStack[] contents = old.getContents();
        int desired = Math.max(storageRows(team), occupiedStorageRows(contents)) * 9;
        if (old.getSize() == desired) return;
        team.setStorage(storageSnapshot(contents));
        resizeStorage(team);
        Inventory next = Bukkit.createInventory(new SharedStorageHolder(team.id()), storageSize(team), "Team Enderchest");
        next.setContents(team.storage());
        storageInventories.put(team.id(), next);
        saveStorage(team, next.getContents());
        for (var viewer : new ArrayList<>(old.getViewers())) viewer.openInventory(next);
    }

    public CompletableFuture<Void> setBanner(UUID actor, Team team, ItemStack banner) {
        if (team == null || !team.hasPermission(actor) || !beginTeamMutation(team, false))
            return CompletableFuture.failedFuture(new IllegalArgumentException("permission"));
        String encoded;
        try { encoded = TeamBanners.encode(banner); }
        catch (RuntimeException error) { finishTeamMutation(team.id()); return CompletableFuture.failedFuture(error); }
        ItemStack snapshot = banner.clone();
        CompletableFuture<Void> operation = database.submit(connection -> {
            try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET banner=? WHERE id=? AND EXISTS (SELECT 1 FROM team_members WHERE team_id=? AND player_uuid=? AND role IN ('OWNER','MANAGER'))")) {
                update.setString(1, encoded); update.setString(2, team.id().toString());
                update.setString(3, team.id().toString()); update.setString(4, actor.toString());
                if (update.executeUpdate() != 1) throw new IllegalArgumentException("permission");
            }
            return null;
        });
        return onMainCompletion(operation, ignored -> team.setBanner(snapshot), () -> finishTeamMutation(team.id()));
    }

    /** Sets any tier without charging; unresolved paid purchases must be reconciled first. */
    public CompletableFuture<Void> adminSetTier(Team team, TeamRank target) {
        if (target == null || !beginTeamMutation(team, false))
            return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        CompletableFuture<Void> operation = database.submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement query = connection.prepareStatement("SELECT status FROM team_rank_purchases WHERE team_id=?")) {
                    query.setString(1, team.id().toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (rows.next() && !Set.of("COMPLETED", "CANCELLED").contains(rows.getString(1)))
                            throw new IllegalArgumentException("purchase-pending");
                    }
                }
                try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET team_rank=? WHERE id=?")) {
                    update.setString(1, target.name()); update.setString(2, team.id().toString());
                    if (update.executeUpdate() != 1) throw new IllegalArgumentException("invalid");
                }
                connection.commit(); return null;
            } catch (Exception error) { connection.rollback(); throw error; }
        });
        return onMainCompletion(operation, ignored -> {
            if (teams.get(team.id()) == team) { team.setRank(target); refreshStorageCapacity(team); }
        }, () -> finishTeamMutation(team.id()));
    }

    public CompletableFuture<Void> upgradeRank(org.bukkit.entity.Player buyer, Team team, TeamRank target) {
        if (team == null || !team.owner().equals(buyer.getUniqueId()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Only the owner can upgrade"));
        if (target.ordinal() != team.rank().ordinal() + 1)
            return CompletableFuture.failedFuture(new IllegalArgumentException("Unlock the previous rank first"));
        if (!beginTeamMutation(team, false))
            return CompletableFuture.failedFuture(new IllegalArgumentException("A team change is pending"));
        pendingRankPurchases.add(team.id());
        CompletableFuture<Void> finished = new CompletableFuture<>();
        TeamRank from = team.rank();
        double cost = target.price(plugin.getConfig());
        UUID purchase = UUID.randomUUID(), actor = buyer.getUniqueId();
        TeamEconomy economy;
        String provider;
        try {
            economy = TeamEconomy.resolve(plugin.getConfig());
            provider = economy.name();
            double balance = economy.balance(buyer);
            if (!Double.isFinite(balance) || balance < cost) throw new IllegalArgumentException("Not enough money");
        } catch (Exception error) {
            pendingRankPurchases.remove(team.id()); finishTeamMutation(team.id());
            return CompletableFuture.failedFuture(error);
        }
        finished.whenComplete((ignored, error) -> runMain(() -> {
            pendingRankPurchases.remove(team.id()); finishTeamMutation(team.id());
        }));
        // A durable journal precedes the external economy call. Never repeat a charge
        // after an ambiguous crash; unresolved CHARGING rows require staff review.
        database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement query = connection.prepareStatement("SELECT owner_uuid,team_rank FROM teams WHERE id=?")) {
                    query.setString(1, team.id().toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next() || !actor.toString().equals(rows.getString(1)) || !from.name().equals(rows.getString(2)))
                            throw new IllegalArgumentException("Team ownership or rank changed");
                    }
                }
                try (PreparedStatement query = connection.prepareStatement("SELECT status FROM team_rank_purchases WHERE team_id=?")) {
                    query.setString(1, team.id().toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (rows.next() && !Set.of("COMPLETED", "CANCELLED").contains(rows.getString(1)))
                            throw new IllegalArgumentException("A previous purchase needs staff review");
                    }
                }
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM team_rank_purchases WHERE team_id=?")) {
                    delete.setString(1, team.id().toString()); delete.executeUpdate();
                }
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_rank_purchases(team_id,purchase_id,actor_uuid,rank_from,rank_to,amount,provider,status,created_at) VALUES(?,?,?,?,?,?,?,'CHARGING',?)")) {
                    insert.setString(1, team.id().toString()); insert.setString(2, purchase.toString());
                    insert.setString(3, actor.toString()); insert.setString(4, from.name()); insert.setString(5, target.name());
                    insert.setDouble(6, cost); insert.setString(7, provider); insert.setLong(8, System.currentTimeMillis()); insert.executeUpdate();
                }
                connection.commit();
                return null;
            } catch (Exception error) { connection.rollback(); throw error; }
        }).whenComplete((ignored, error) -> runMain(() -> {
            if (error != null) { finished.completeExceptionally(error); return; }
            try {
                if (!buyer.isOnline() || operationsStopping || teams.get(team.id()) != team
                    || !team.owner().equals(actor) || team.rank() != from) {
                    cancelRankPurchase(purchase);
                    finished.completeExceptionally(new IllegalArgumentException("Purchase cancelled"));
                    return;
                }
                if (cost > 0 && !economy.withdraw(buyer, cost)) {
                    cancelRankPurchase(purchase);
                    finished.completeExceptionally(new IllegalArgumentException("Payment declined"));
                    return;
                }
            } catch (Exception failure) {
                plugin.getLogger().log(Level.SEVERE, "Team rank payment " + purchase + " needs staff review before retrying", failure);
                finished.completeExceptionally(new IllegalStateException("Payment needs staff review", failure));
                return;
            }
            commitPaidRank(team, from, target, purchase, finished, 0);
        }));
        return finished;
    }

    private void cancelRankPurchase(UUID purchase) {
        database.submit(connection -> {
            try (PreparedStatement update = connection.prepareStatement("UPDATE team_rank_purchases SET status='CANCELLED' WHERE purchase_id=? AND status='CHARGING'")) {
                update.setString(1, purchase.toString()); update.executeUpdate();
            }
            return null;
        }).exceptionally(error -> { plugin.getLogger().log(Level.SEVERE, "Could not cancel unpaid team rank purchase " + purchase, error); return null; });
    }

    private void commitPaidRank(Team team, TeamRank from, TeamRank target, UUID purchase, CompletableFuture<Void> finished, int failures) {
        database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement query = connection.prepareStatement("SELECT status FROM team_rank_purchases WHERE team_id=? AND purchase_id=?")) {
                    query.setString(1, team.id().toString()); query.setString(2, purchase.toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new IllegalStateException("Missing rank purchase journal");
                        if (rows.getString(1).equals("COMPLETED")) { connection.commit(); return null; }
                    }
                }
                try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET team_rank=? WHERE id=? AND team_rank=?")) {
                    update.setString(1, target.name()); update.setString(2, team.id().toString()); update.setString(3, from.name());
                    if (update.executeUpdate() != 1) throw new IllegalStateException("Paid team rank changed");
                }
                try (PreparedStatement update = connection.prepareStatement("UPDATE team_rank_purchases SET status='COMPLETED' WHERE purchase_id=?")) {
                    update.setString(1, purchase.toString()); update.executeUpdate();
                }
                connection.commit(); return null;
            } catch (Exception error) { connection.rollback(); throw error; }
        }).whenComplete((ignored, error) -> runMain(() -> {
            if (error == null) {
                try {
                    if (teams.get(team.id()) == team) { team.setRank(target); refreshStorageCapacity(team); }
                    finished.complete(null);
                } catch (RuntimeException refreshFailure) {
                    plugin.getLogger().log(Level.SEVERE, "Team rank " + purchase + " was saved but its chest could not refresh", refreshFailure);
                    finished.completeExceptionally(refreshFailure);
                }
            } else if (!operationsStopping && plugin.isEnabled()) {
                plugin.getLogger().log(Level.WARNING, "Retrying paid team rank " + purchase + "; the player will not be charged again", error);
                Bukkit.getScheduler().runTaskLater(plugin, () -> commitPaidRank(team, from, target, purchase, finished, failures + 1),
                    Math.min(600L, 20L << Math.min(5, failures)));
            } else {
                plugin.getLogger().log(Level.SEVERE, "Paid team rank " + purchase + " needs recovery", error);
                finished.completeExceptionally(error);
            }
        }));
    }

    public CompletableFuture<Boolean> checkWarpPassword(String encoded, String password) {
        return warpPasswords.submit(() -> WarpPasswords.matches(encoded, password));
    }

    public CompletableFuture<Void> setWarp(Team team, String name, Location location) {
        return setWarp(team, name, location, null);
    }

    public CompletableFuture<Void> setWarp(Team team, String name, Location location, String password) {
        if (password != null && password.length() > 64)
            return CompletableFuture.failedFuture(new IllegalArgumentException("password-length"));
        if (name == null || location == null || location.getWorld() == null)
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid"));
        String key = name.toLowerCase(Locale.ROOT);
        if (!key.matches("[a-z0-9_-]{1,32}"))
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid-warp"));
        if (!beginTeamMutation(team, false)) return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        int cap = warpCap(team);
        Location snapshot = location.clone();
        UUID worldId = snapshot.getWorld().getUID();
        CompletableFuture<String> hashed = password == null || password.isEmpty()
                ? CompletableFuture.completedFuture("") : warpPasswords.submit(() -> WarpPasswords.hash(password));
        CompletableFuture<Void> saved = hashed.thenCompose(passwordHash -> database.<String>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement count = connection.prepareStatement("SELECT COUNT(*), MAX(CASE WHEN name=? THEN 1 ELSE 0 END) FROM team_warps WHERE team_id=?")) {
                    count.setString(1, key); count.setString(2, team.id().toString());
                    try (ResultSet rows = count.executeQuery()) {
                        if (rows.next()) {
                            if (rows.getInt(2) != 0) {
                                connection.commit();
                                return "warp-exists";
                            }
                            if (rows.getInt(1) >= cap) {
                                connection.commit();
                                return "warp-limit";
                            }
                        }
                    }
                }
                String sql = "INSERT INTO team_warps(team_id,name,world_uuid,x,y,z,yaw,pitch,password_hash) VALUES(?,?,?,?,?,?,?,?,?)";
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, team.id().toString()); statement.setString(2, key); statement.setString(3, worldId.toString()); statement.setDouble(4, snapshot.getX()); statement.setDouble(5, snapshot.getY()); statement.setDouble(6, snapshot.getZ()); statement.setFloat(7, snapshot.getYaw()); statement.setFloat(8, snapshot.getPitch()); statement.setString(9, passwordHash); statement.executeUpdate();
                }
                connection.commit();
                return null;
            } catch (SQLException | RuntimeException error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }).thenCompose(error -> error == null ? CompletableFuture.<Void>completedFuture(null)
                : CompletableFuture.<Void>failedFuture(new IllegalArgumentException(error))));
        return onMainCompletion(saved, unused -> { if (teams.get(team.id()) == team) team.setWarp(key, snapshot, hashed.getNow("")); },
            () -> finishTeamMutation(team.id()));
    }

    public CompletableFuture<Void> deleteWarp(Team team, String name) {
        if (name == null) return CompletableFuture.failedFuture(new IllegalArgumentException("invalid"));
        if (!beginTeamMutation(team, false)) return CompletableFuture.failedFuture(new IllegalArgumentException("change-pending"));
        String key = name.toLowerCase(Locale.ROOT);
        CompletableFuture<Void> transaction = database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                lockTeamRow(connection, team.id());
                try (PreparedStatement statement = connection.prepareStatement("DELETE FROM team_warps WHERE team_id=? AND name=?")) {
                    statement.setString(1, team.id().toString());
                    statement.setString(2, key);
                    if (statement.executeUpdate() != 1) throw new IllegalArgumentException("warp-missing");
                }
                connection.commit();
                return null;
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        });
        return onMainCompletion(transaction, unused -> {
            if (teams.get(team.id()) == team) team.removeWarp(key);
        }, () -> finishTeamMutation(team.id()));
    }

    public CompletableFuture<Void> saveStorage(Team team, ItemStack[] contents) {
        if (!Bukkit.isPrimaryThread()) return CompletableFuture.failedFuture(new IllegalStateException("Team storage must be saved on the server thread"));
        if (quarantinedStorageTeams.contains(team.id()))
            return CompletableFuture.failedFuture(new IllegalStateException("Team chest data is quarantined for " + team.id()));
        if (storageStopping || pendingDisbands.contains(team.id()) || teams.get(team.id()) != team) return CompletableFuture.completedFuture(null);
        StorageSave save = storageSaves.computeIfAbsent(team.id(), ignored -> new StorageSave(team));
        if (!Arrays.equals(contents, save.latest)) save.latest = storageSnapshot(contents);
        if (!save.writing && Arrays.equals(save.latest, save.persisted)) return CompletableFuture.completedFuture(null);
        if (save.settled.isDone()) save.settled = new CompletableFuture<>();
        CompletableFuture<Void> result = save.settled;
        if (!save.writing && save.retry == null) writeStorage(save);
        return result;
    }

    private void writeStorage(StorageSave save) {
        if (storageStopping || storageSaves.get(save.team.id()) != save) return;
        save.writing = true;
        // Snapshots are private and never mutated, even while more changes arrive.
        ItemStack[] snapshot = save.latest;
        CompletableFuture<Void> write;
        try {
            String encoded = encodeItems(snapshot);
            write = database.submit(connection -> { persistStorage(connection, save.team.id(), encoded); return null; });
        } catch (Exception error) {
            write = CompletableFuture.failedFuture(error);
        }
        write.whenComplete((unused, error) -> {
            if (storageStopping || !plugin.isEnabled()) return;
            runMain(() -> storageWriteCompleted(save, snapshot, error));
        });
    }

    private void storageWriteCompleted(StorageSave save, ItemStack[] snapshot, Throwable error) {
        if (storageStopping || storageSaves.get(save.team.id()) != save) return;
        save.writing = false;
        if (error == null) {
            save.persisted = snapshot;
            save.failures = 0;
            if (teams.get(save.team.id()) == save.team) save.team.setStorage(snapshot);
            if (!Arrays.equals(save.latest, save.persisted)) { writeStorage(save); return; }
            // Update state before completing callers: a close callback can evict it immediately.
            save.settled.complete(null);
            if (storageEvictionRequested.contains(save.team.id())) {
                Inventory inventory = storageInventories.get(save.team.id());
                if (inventory != null) forgetStorageInventory(save.team.id(), inventory);
            }
            return;
        }
        // Commit failures can be ambiguous. Force the latest snapshot to be rewritten,
        // even if the player has since changed the contents back to the earlier value.
        save.persisted = null;
        long delay = Math.min(600L, 20L << Math.min(save.failures++, 5));
        plugin.getLogger().log(Level.WARNING, "Could not save team chest " + save.team.id()
            + "; retaining its contents and retrying in " + (delay / 20) + " seconds", error);
        save.retry = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            save.retry = null;
            if (save.settled.isDone()) save.settled = new CompletableFuture<>();
            writeStorage(save);
        }, delay);
        save.settled.completeExceptionally(error);
    }

    private static ItemStack[] storageSnapshot(ItemStack[] contents) {
        ItemStack[] snapshot = new ItemStack[Math.max(9, Math.min(54, ((contents.length + 8) / 9) * 9))];
        for (int i = 0; i < Math.min(snapshot.length, contents.length); i++) snapshot[i] = contents[i] == null ? null : contents[i].clone();
        return snapshot;
    }

    private static void persistStorage(Connection connection, UUID teamId, String encoded) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        try {
            connection.setAutoCommit(false);
            try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM teams WHERE id=?")) {
                exists.setString(1, teamId.toString());
                try (ResultSet rows = exists.executeQuery()) {
                    if (!rows.next()) { connection.commit(); return; }
                }
            }
            try (PreparedStatement update = connection.prepareStatement("UPDATE team_storage SET contents=? WHERE team_id=?")) {
                update.setString(1, encoded); update.setString(2, teamId.toString());
                if (update.executeUpdate() == 0) {
                    boolean stored;
                    try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM team_storage WHERE team_id=?")) {
                        exists.setString(1, teamId.toString());
                        try (ResultSet rows = exists.executeQuery()) { stored = rows.next(); }
                    }
                    if (!stored) {
                        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_storage(team_id,contents) VALUES(?,?)")) {
                            insert.setString(1, teamId.toString()); insert.setString(2, encoded); insert.executeUpdate();
                        }
                    }
                }
            }
            connection.commit();
        } catch (SQLException error) {
            try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
            throw error;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    /** Capture on the server thread; database completion must not depend on server ticks. */
    public void flushStorageOnShutdown() {
        storageStopping = true;
        stopPendingOperations();
        for (StorageSave save : storageSaves.values()) if (save.retry != null) save.retry.cancel();
        Map<UUID, ItemStack[]> pending = new LinkedHashMap<>();
        for (StorageSave save : storageSaves.values()) {
            if (save.writing || !Arrays.equals(save.latest, save.persisted)) pending.put(save.team.id(), save.latest);
        }
        // Includes changes whose one-tick event task has not run yet.
        for (Map.Entry<UUID, Inventory> entry : storageInventories.entrySet()) {
            Team team = teams.get(entry.getKey());
            if (team == null) continue;
            ItemStack[] contents = storageSnapshot(entry.getValue().getContents());
            if (pending.containsKey(team.id()) || !Arrays.equals(contents, team.storage())) pending.put(team.id(), contents);
        }
        List<CompletableFuture<Void>> writes = new ArrayList<>();
        for (Map.Entry<UUID, ItemStack[]> entry : pending.entrySet()) {
            try {
                UUID teamId = entry.getKey();
                String encoded = encodeItems(entry.getValue());
                Path recovery = storageRecoveryDirectory().resolve(teamId + ".dat");
                try { writeStorageRecovery(recovery, encoded); }
                catch (IOException error) {
                    plugin.getLogger().log(Level.SEVERE, "Could not create team chest shutdown recovery file for " + teamId, error);
                }
                writes.add(database.submit(connection -> {
                    persistStorage(connection, teamId, encoded);
                    Files.deleteIfExists(recovery);
                    return null;
                }));
            } catch (Exception error) {
                plugin.getLogger().log(Level.SEVERE, "Could not prepare final team chest save for " + entry.getKey(), error);
            }
        }
        try {
            CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            plugin.getLogger().log(Level.SEVERE, "Team chest shutdown saves did not all finish; remaining recovery files will be replayed on startup", error);
        }
    }

    private Path storageRecoveryDirectory() {
        return plugin.getDataFolder().toPath().resolve("team-storage-recovery");
    }

    private static void writeStorageRecovery(Path target, String encoded) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(encoded);
            while (bytes.hasRemaining()) file.write(bytes);
            file.force(true);
        }
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
    }

    private void recoverStorage() throws Exception {
        Path directory = storageRecoveryDirectory();
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.newDirectoryStream(directory, "*.dat")) {
            for (Path file : files) {
                String filename = file.getFileName().toString();
                UUID teamId = UUID.fromString(filename.substring(0, filename.length() - 4));
                String encoded = Files.readString(file, StandardCharsets.UTF_8);
                // A malformed recovery file must fail startup, never silently produce an empty chest.
                try (BukkitObjectInputStream input = new BukkitObjectInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
                    if (!(input.readObject() instanceof ItemStack[] items) || (items.length < 9 || items.length > 54 || items.length % 9 != 0)) throw new IOException("Invalid team chest recovery file: " + file);
                }
                database.<Void>submit(connection -> { persistStorage(connection, teamId, encoded); return null; }).get(30, TimeUnit.SECONDS);
                Files.delete(file);
                plugin.getLogger().info("Recovered pending team chest save for " + teamId);
            }
        }
    }

    private static final class StorageSave {
        private final Team team;
        private ItemStack[] latest, persisted;
        private boolean writing;
        private int failures;
        private org.bukkit.scheduler.BukkitTask retry;
        private CompletableFuture<Void> settled = new CompletableFuture<>();
        private StorageSave(Team team) {
            this.team = team;
            this.latest = this.persisted = team.storage();
        }
    }

    public CompletableFuture<MatchRating.Points> updateMatchResult(Team teamA, Team teamB, Team winner, boolean ranked, MatchRating rating, int battleSize, long startedAt, long endedAt, UUID matchId) {
        String nameA = teamA.name(), prefixA = teamA.prefix();
        String nameB = teamB.name(), prefixB = teamB.prefix();
        Integer membersA = reportedMemberCount(teamA), membersB = reportedMemberCount(teamB);
        pendingTeamResults.add(teamA.id()); pendingTeamResults.add(teamB.id());
        return onMainCompletion(database.<RatedTeamResult>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement existing = connection.prepareStatement("SELECT points_a,points_b FROM team_battles WHERE id=?")) {
                    existing.setString(1, matchId.toString());
                    try (ResultSet rows = existing.executeQuery()) {
                        if (rows.next()) {
                            MatchRating.Points recorded = new MatchRating.Points(rows.getInt(1), rows.getInt(2));
                            connection.commit(); return new RatedTeamResult(recorded, null, null);
                        }
                    }
                }
                int repeats = rating.enabled() ? repeatedMatchCount(connection, false, teamA.id(), teamB.id(), rating.repeatSince()) : 0;
                MatchRating.Points rated = rating.calculate(repeats);
                int deltaA = rated.sideA(), deltaB = rated.sideB();
                Team[] pair = {teamA, teamB}; int[] delta = {deltaA, deltaB}; int[] updatedPoints = new int[2];
                for (int i = 0; i < pair.length; i++) {
                    Team team = pair[i];
                    int current;
                    try (PreparedStatement query = connection.prepareStatement("SELECT points FROM teams WHERE id=?")) {
                        query.setString(1, team.id().toString());
                        try (ResultSet rows = query.executeQuery()) {
                            if (!rows.next()) throw new SQLException("Battle team no longer exists: " + team.id());
                            current = rows.getInt(1);
                        }
                    }
                    int updated = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, (long) current + delta[i]));
                    updatedPoints[i] = updated;
                }
                database.points().enqueueMatch(connection, matchId, "team", teamA.id(), teamB.id(), winner == null ? null : winner.id(),
                    ranked, startedAt, endedAt, battleSize, deltaA, deltaB, nameA, prefixA, membersA, nameB, prefixB, membersB);
                for (int i = 0; i < pair.length; i++) {
                    Team team = pair[i];
                    boolean won = winner != null && team.id().equals(winner.id());
                    try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET points=?,wins=wins+?,losses=losses+? WHERE id=?")) {
                        update.setInt(1, updatedPoints[i]);
                        update.setInt(2, won ? 1 : 0);
                        update.setInt(3, winner != null && !won ? 1 : 0);
                        update.setString(4, team.id().toString());
                        update.executeUpdate();
                    }
                }
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_battles(id,ranked,team_a,team_b,winner_team,started_at,ended_at,duration_seconds,battle_size,points_a,points_b) VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                    insert.setString(1, matchId.toString()); insert.setBoolean(2, ranked); insert.setString(3, teamA.id().toString()); insert.setString(4, teamB.id().toString()); insert.setString(5, winner == null ? null : winner.id().toString()); insert.setLong(6, startedAt); insert.setLong(7, endedAt); insert.setInt(8, (int) ((endedAt - startedAt) / 1000)); insert.setInt(9, battleSize); insert.setInt(10, deltaA); insert.setInt(11, deltaB); insert.executeUpdate();
                }
                connection.commit();
                return new RatedTeamResult(rated, updatedPoints[0], updatedPoints[1]);
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }), result -> {
            if (result.pointsA != null) {
                teamA.setPoints(result.pointsA); teamB.setPoints(result.pointsB);
                invalidateTeamRanking();
                if (winner != null) { winner.record(true); (winner.id().equals(teamA.id()) ? teamB : teamA).record(false); }
            }
        }, () -> { pendingTeamResults.remove(teamA.id()); pendingTeamResults.remove(teamB.id()); }).thenApply(RatedTeamResult::deltas);
    }

    public CompletableFuture<List<BattleRow>> history(Team team, int offset, int limit) {
        return database.submit(connection -> {
            List<BattleRow> result = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM team_battles WHERE team_a=? OR team_b=? ORDER BY ended_at DESC LIMIT ? OFFSET ?")) {
                statement.setString(1, team.id().toString()); statement.setString(2, team.id().toString()); statement.setInt(3, limit); statement.setInt(4, offset);
                try (ResultSet rs = statement.executeQuery()) { while (rs.next()) result.add(new BattleRow(UUID.fromString(rs.getString("id")), rs.getBoolean("ranked"), rs.getString("team_a"), rs.getString("team_b"), rs.getString("winner_team"), rs.getInt("duration_seconds"), rs.getInt("battle_size"), rs.getInt("points_a"), rs.getInt("points_b"), rs.getLong("ended_at"))); }
            } return result;
        });
    }

    public CompletableFuture<Integer> repeatedMatches(UUID teamA, UUID teamB, long since) {
        return database.submit(connection -> repeatedMatchCount(connection, false, teamA, teamB, since));
    }

    public CompletableFuture<Integer> repeatedSoloMatches(UUID playerA, UUID playerB, long since) {
        return database.submit(connection -> repeatedMatchCount(connection, true, playerA, playerB, since));
    }

    private static int repeatedMatchCount(Connection connection, boolean solo, UUID sideA, UUID sideB, long since) throws SQLException {
        String table = solo ? "solo_battles" : "team_battles";
        String a = solo ? "player_a" : "team_a", b = solo ? "player_b" : "team_b";
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table
            + " WHERE ranked=TRUE AND ended_at>=? AND ((" + a + "=? AND " + b + "=?) OR (" + a + "=? AND " + b + "=?))")) {
            statement.setLong(1, since); statement.setString(2, sideA.toString()); statement.setString(3, sideB.toString());
            statement.setString(4, sideB.toString()); statement.setString(5, sideA.toString());
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getInt(1) : 0; }
        }
    }

    public CompletableFuture<MatchRating.Points> updateSoloMatchResult(UUID playerA, UUID playerB, UUID winner, MatchRating rating, boolean ranked, long startedAt, long endedAt, UUID matchId) {
        String displayA = playerNames.getOrDefault(playerA, "Unknown");
        String displayB = playerNames.getOrDefault(playerB, "Unknown");
        pendingSoloResults.add(playerA);
        pendingSoloResults.add(playerB);
        return onMainCompletion(database.<RatedSoloResult>submit(connection -> {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement existing = connection.prepareStatement("SELECT points_a,points_b FROM solo_battles WHERE id=?")) {
                    existing.setString(1, matchId.toString());
                    try (ResultSet rows = existing.executeQuery()) {
                        if (rows.next()) {
                            MatchRating.Points recorded = new MatchRating.Points(rows.getInt(1), rows.getInt(2));
                            connection.commit(); return new RatedSoloResult(recorded, null);
                        }
                    }
                }
                int repeats = rating.enabled() ? repeatedMatchCount(connection, true, playerA, playerB, rating.repeatSince()) : 0;
                MatchRating.Points rated = rating.calculate(repeats);
                int deltaA = rated.sideA(), deltaB = rated.sideB();
                SoloStats previousA = persistedSoloStats(connection, playerA);
                SoloStats previousB = persistedSoloStats(connection, playerB);
                if (previousA == null) {
                    previousA = new SoloStats(startPoints, 0, 0);
                    database.points().enqueueInitialBalance(connection, new PointsApiClient.Balance("player", playerA, startPoints, 0, 0, displayA, null, null));
                }
                if (previousB == null) {
                    previousB = new SoloStats(startPoints, 0, 0);
                    database.points().enqueueInitialBalance(connection, new PointsApiClient.Balance("player", playerB, startPoints, 0, 0, displayB, null, null));
                }
                SoloStats updatedA = new SoloStats(clampPoints((long) previousA.points() + deltaA),
                    previousA.wins() + (playerA.equals(winner) ? 1 : 0),
                    previousA.losses() + (winner != null && !playerA.equals(winner) ? 1 : 0));
                SoloStats updatedB = new SoloStats(clampPoints((long) previousB.points() + deltaB),
                    previousB.wins() + (playerB.equals(winner) ? 1 : 0),
                    previousB.losses() + (winner != null && !playerB.equals(winner) ? 1 : 0));
                database.points().enqueueMatch(connection, matchId, "player", playerA, playerB, winner, ranked, startedAt, endedAt, 0,
                    deltaA, deltaB, displayA, null, null, displayB, null, null);
                saveSoloStats(connection, playerA, updatedA.points(), updatedA.wins(), updatedA.losses());
                saveSoloStats(connection, playerB, updatedB.points(), updatedB.wins(), updatedB.losses());
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO solo_battles(id,player_a,player_b,winner_uuid,started_at,ended_at,duration_seconds,points_a,points_b,ranked) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
                    insert.setString(1, matchId.toString()); insert.setString(2, playerA.toString()); insert.setString(3, playerB.toString()); insert.setString(4, winner == null ? null : winner.toString()); insert.setLong(5, startedAt); insert.setLong(6, endedAt); insert.setInt(7, (int) ((endedAt - startedAt) / 1000)); insert.setInt(8, deltaA); insert.setInt(9, deltaB); insert.setBoolean(10, ranked); insert.executeUpdate();
                }
                connection.commit();
                return new RatedSoloResult(rated, new SoloResult(updatedA, updatedB));
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }), result -> {
            if (result.stats != null) {
                soloStats.put(playerA, result.stats.playerA());
                soloStats.put(playerB, result.stats.playerB());
                refreshSoloRankingAsync();
            }
        }, () -> {
            pendingSoloResults.remove(playerA);
            pendingSoloResults.remove(playerB);
        }).thenApply(RatedSoloResult::deltas);
    }

    private SoloStats persistedSoloStats(Connection connection, UUID player) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT points,wins,losses FROM player_points WHERE player_uuid=?")) {
            statement.setString(1, player.toString());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? new SoloStats(rows.getInt(1), rows.getInt(2), rows.getInt(3)) : null;
            }
        }
    }

    private static int clampPoints(long value) {
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, value));
    }

    private static int reportedMemberCount(Team team) {
        return Math.min(1000, team.members().size());
    }

    private static boolean usablePlayerName(String name) {
        return name != null && !name.isBlank() && name.length() <= 16 && !name.equalsIgnoreCase("Unknown");
    }

    private void saveSoloStats(Connection connection, UUID player, int points, int wins, int losses) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("UPDATE player_points SET points=?,wins=?,losses=? WHERE player_uuid=?")) {
            update.setInt(1, points); update.setInt(2, wins); update.setInt(3, losses); update.setString(4, player.toString());
            if (update.executeUpdate() > 0) return;
        }
        try (PreparedStatement check = connection.prepareStatement("SELECT 1 FROM player_points WHERE player_uuid=?")) {
            check.setString(1, player.toString());
            try (ResultSet rows = check.executeQuery()) { if (rows.next()) return; }
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO player_points(player_uuid,points,wins,losses) VALUES(?,?,?,?)")) {
            insert.setString(1, player.toString()); insert.setInt(2, points); insert.setInt(3, wins); insert.setInt(4, losses); insert.executeUpdate();
        }
    }

    public CompletableFuture<List<SoloBattleRow>> soloHistory(UUID player, int offset, int limit) {
        return database.submit(connection -> {
            List<SoloBattleRow> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM solo_battles WHERE player_a=? OR player_b=? ORDER BY ended_at DESC LIMIT ? OFFSET ?")) {
                statement.setString(1, player.toString()); statement.setString(2, player.toString()); statement.setInt(3, limit); statement.setInt(4, offset);
                try (ResultSet rs = statement.executeQuery()) { while (rs.next()) rows.add(new SoloBattleRow(UUID.fromString(rs.getString("id")), rs.getString("player_a"), rs.getString("player_b"), rs.getString("winner_uuid"), rs.getInt("duration_seconds"), rs.getInt("points_a"), rs.getInt("points_b"), rs.getLong("ended_at"), rs.getBoolean("ranked"))); }
            } return rows;
        });
    }

    public CompletableFuture<Void> recordArena(UUID reservationId, World world, double x, double z, ArenaChunks chunks) {
        String worldId = world.getUID().toString();
        return database.submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("INSERT INTO arena_history(id,world_uuid,x,z,used_at,min_chunk_x,max_chunk_x,min_chunk_z,max_chunk_z) VALUES(?,?,?,?,?,?,?,?,?)")) { statement.setString(1, reservationId.toString()); statement.setString(2, worldId); statement.setDouble(3, x); statement.setDouble(4, z); statement.setLong(5, System.currentTimeMillis()); statement.setInt(6, chunks.minX()); statement.setInt(7, chunks.maxX()); statement.setInt(8, chunks.minZ()); statement.setInt(9, chunks.maxZ()); statement.executeUpdate(); } return null; });
    }

    public record ArenaChunks(int minX, int maxX, int minZ, int maxZ) {}

    public CompletableFuture<List<ArenaChunks>> usedArenas(World world, double minX, double maxX, double minZ, double maxZ, int legacyRadius) {
        String worldId = world.getUID().toString();
        return database.submit(connection -> {
            List<ArenaChunks> rows = new ArrayList<>();
            String sql = "SELECT x,z,min_chunk_x,max_chunk_x,min_chunk_z,max_chunk_z FROM arena_history WHERE world_uuid=? AND "
                + "((min_chunk_x IS NOT NULL AND min_chunk_x<=? AND max_chunk_x>=? AND min_chunk_z<=? AND max_chunk_z>=?) "
                + "OR (min_chunk_x IS NULL AND x BETWEEN ? AND ? AND z BETWEEN ? AND ?))";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, worldId);
                statement.setInt(2, ((int) Math.floor(maxX) + legacyRadius) >> 4);
                statement.setInt(3, ((int) Math.floor(minX) - legacyRadius) >> 4);
                statement.setInt(4, ((int) Math.floor(maxZ) + legacyRadius) >> 4);
                statement.setInt(5, ((int) Math.floor(minZ) - legacyRadius) >> 4);
                statement.setDouble(6, minX); statement.setDouble(7, maxX);
                statement.setDouble(8, minZ); statement.setDouble(9, maxZ);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        if (rs.getObject(3) != null) rows.add(new ArenaChunks(rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6)));
                        else {
                            int x = (int) Math.floor(rs.getDouble(1)), z = (int) Math.floor(rs.getDouble(2));
                            rows.add(new ArenaChunks((x - legacyRadius) >> 4, (x + legacyRadius) >> 4,
                                (z - legacyRadius) >> 4, (z + legacyRadius) >> 4));
                        }
                    }
                }
            } return rows;
        });
    }

    private void register(Team team) {
        if (team.temporary()) throw new IllegalArgumentException("Solo match sides cannot enter the team registry");
        teams.put(team.id(), team);
        byName.entrySet().removeIf(entry -> entry.getValue() == team);
        byName.put(TeamFormatting.key(team.name()), team);
        invalidateTeamRanking();
        for (UUID member : team.members().keySet()) {
            Team previous = byPlayer.put(member, team);
            if (previous == null || !previous.id().equals(team.id())) notifyChatMembershipChanged(member);
        }
    }

    private static int countTeamMembers(Connection connection, UUID teamId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM team_members WHERE team_id=?")) {
            statement.setString(1, teamId.toString());
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getInt(1) : 0; }
        }
    }

    private void enqueueTeamProfile(Connection connection, UUID teamId) throws SQLException {
        if (!database.points().remoteEnabled()) return;
        String displayName;
        String prefix;
        try (PreparedStatement query = connection.prepareStatement("SELECT name,prefix FROM teams WHERE id=?")) {
            query.setString(1, teamId.toString());
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Team no longer exists while queuing its profile: " + teamId);
                displayName = rows.getString("name");
                prefix = rows.getString("prefix");
            }
        }
        database.points().enqueueProfile(connection, "team", teamId, displayName, prefix, countTeamMembers(connection, teamId));
    }

    /** Publish one durable snapshot of all local team rosters; ordinary saves never publish members. */
    public CompletableFuture<Integer> pushTeamRosters() {
        if (!database.points().remoteEnabled()) return CompletableFuture.failedFuture(new IllegalStateException("Configure the points API before pushing rosters."));
        if (!rosterPushInFlight.compareAndSet(false, true)) return CompletableFuture.failedFuture(new IllegalStateException("A team roster push is already being queued."));
        return database.submit(connection -> {
            String season = database.points().currentSeason();
            long publishedAt = rosterPublicationTime.updateAndGet(previous -> Math.max(previous + 1, System.currentTimeMillis()));
            connection.setAutoCommit(false);
            try {
                Map<UUID, String[]> profiles = new LinkedHashMap<>();
                Map<UUID, JsonArray> rosters = new LinkedHashMap<>();
                try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT id,name,prefix FROM teams ORDER BY id")) {
                    while (rows.next()) {
                        UUID teamId = UUID.fromString(rows.getString("id"));
                        profiles.put(teamId, new String[] { rows.getString("name"), rows.getString("prefix") });
                        rosters.put(teamId, new JsonArray());
                    }
                }
                String query = "SELECT tm.team_id,tm.player_uuid,pn.last_name,tm.role FROM team_members tm "
                    + "LEFT JOIN player_names pn ON pn.player_uuid=tm.player_uuid "
                    + "ORDER BY tm.team_id,CASE tm.role WHEN 'OWNER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END,tm.joined_at,tm.player_uuid";
                try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(query)) {
                    while (rows.next()) {
                        JsonArray roster = rosters.get(UUID.fromString(rows.getString("team_id")));
                        if (roster == null) continue;
                        if (roster.size() >= 1000) throw new IllegalStateException("A team has more than the API's 1000-member roster limit.");
                        JsonObject member = new JsonObject();
                        member.addProperty("playerId", rows.getString("player_uuid"));
                        String playerName = rows.getString("last_name");
                        member.addProperty("playerName", playerName == null || playerName.isBlank() ? "Unknown" : playerName);
                        member.addProperty("role", rows.getString("role"));
                        roster.add(member);
                    }
                }
                for (Map.Entry<UUID, JsonArray> entry : rosters.entrySet()) {
                    String[] profile = profiles.get(entry.getKey());
                    database.points().enqueueTeamRoster(connection, entry.getKey(), profile[0], profile[1], entry.getValue(), season, publishedAt);
                }
                connection.commit();
                return rosters.size();
            } catch (Exception error) {
                try { connection.rollback(); } catch (SQLException rollbackError) { error.addSuppressed(rollbackError); }
                throw error;
            }
        }).whenComplete((count, error) -> rosterPushInFlight.set(false));
    }

    private static List<MemberRecord> readTeamMembers(Connection connection, UUID teamId) throws SQLException {
        List<MemberRecord> members = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("SELECT player_uuid,role,joined_at FROM team_members WHERE team_id=? ORDER BY joined_at,player_uuid")) {
            query.setString(1, teamId.toString());
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) members.add(new MemberRecord(UUID.fromString(rows.getString(1)), Team.Role.valueOf(rows.getString(2)), rows.getLong(3)));
            }
        }
        return members;
    }

    private static Map<UUID, Team.Role> readMemberRoles(Connection connection, UUID teamId) throws SQLException {
        Map<UUID, Team.Role> members = new LinkedHashMap<>();
        for (MemberRecord member : readTeamMembers(connection, teamId)) members.put(member.playerId(), member.role());
        return members;
    }

    private static void normalizeOwnerRole(Connection connection, UUID teamId, UUID ownerId) throws SQLException {
        try (PreparedStatement demoteOtherOwners = connection.prepareStatement("UPDATE team_members SET role='MANAGER' WHERE team_id=? AND role='OWNER' AND player_uuid<>?")) {
            demoteOtherOwners.setString(1, teamId.toString());
            demoteOtherOwners.setString(2, ownerId.toString());
            demoteOtherOwners.executeUpdate();
        }
        try (PreparedStatement setOwnerRole = connection.prepareStatement("UPDATE team_members SET role='OWNER' WHERE team_id=? AND player_uuid=?")) {
            setOwnerRole.setString(1, teamId.toString());
            setOwnerRole.setString(2, ownerId.toString());
            setOwnerRole.executeUpdate();
        }
        try (PreparedStatement verifyOwnerRole = connection.prepareStatement("SELECT 1 FROM team_members WHERE team_id=? AND player_uuid=? AND role='OWNER'")) {
            verifyOwnerRole.setString(1, teamId.toString());
            verifyOwnerRole.setString(2, ownerId.toString());
            try (ResultSet rows = verifyOwnerRole.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("Team owner has no OWNER membership row: " + teamId);
            }
        }
    }

    private boolean keyAvailable(String key, Team self) {
        if (key.isEmpty() || reservedNames.contains(key) || reservedPrefixes.contains(key)) return false;
        Team named = byName.get(key);
        if (named != null && named != self) return false;
        return teams.values().stream().noneMatch(other -> other != self && TeamFormatting.key(other.prefix()).equals(key));
    }

    private String availablePrefix(String source, int maximumLength, Set<String> otherNameKeys, String ownNameKey) {
        String letters = source.replaceAll("[^A-Za-z0-9]", "");
        if (letters.isEmpty()) letters = "TEAM";
        String base = letters.substring(0, Math.min(letters.length(), maximumLength));
        if (prefixCandidateAvailable(base, otherNameKeys, ownNameKey)) return base;
        for (int number = 1; number <= 9999; number++) {
            String digits = Integer.toString(number);
            if (digits.length() > maximumLength) break;
            String candidate = letters.substring(0, Math.min(letters.length(), maximumLength - digits.length())) + digits;
            if (prefixCandidateAvailable(candidate, otherNameKeys, ownNameKey)) return candidate;
        }
        return null;
    }

    private boolean prefixCandidateAvailable(String candidate, Set<String> otherNameKeys, String ownNameKey) {
        String key = TeamFormatting.key(candidate);
        return !TeamBlacklist.blocks(candidate, blacklistWords.prefixes())
            && (!otherNameKeys.contains(key) || key.equals(ownNameKey))
            && keyAvailable(key, null);
    }
    private void unregister(Team team) {
        alliances.removeDeletedTeam(team.id());
        closeStorageViewers(team.id());
        storageInventories.remove(team.id());
        storageEvictionRequested.remove(team.id());
        quarantinedStorageTeams.remove(team.id());
        StorageSave storageSave = storageSaves.remove(team.id());
        if (storageSave != null) {
            if (storageSave.retry != null) storageSave.retry.cancel();
            storageSave.settled.complete(null);
        }
        teams.remove(team.id()); byName.entrySet().removeIf(entry -> entry.getValue() == team);
        invalidateTeamRanking();
        byPlayer.entrySet().removeIf(entry -> entry.getValue() == team);
        team.members().keySet().forEach(this::notifyChatMembershipChanged);
    }

    private static void lockTeamRow(Connection connection, UUID teamId) throws SQLException {
        // A no-op update takes a write lock in both SQLite and MySQL before team cap checks.
        try (PreparedStatement lock = connection.prepareStatement("UPDATE teams SET name=name WHERE id=?")) {
            lock.setString(1, teamId.toString());
            lock.executeUpdate();
        }
        try (PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM teams WHERE id=?")) {
            exists.setString(1, teamId.toString());
            try (ResultSet rows = exists.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("invalid");
            }
        }
    }

    private static boolean hasTeamMembership(Connection connection, UUID playerId) throws SQLException {
        try (PreparedStatement membership = connection.prepareStatement("SELECT 1 FROM team_members WHERE player_uuid=?")) {
            membership.setString(1, playerId.toString());
            try (ResultSet rows = membership.executeQuery()) { return rows.next(); }
        }
    }

    private void applyMembershipSnapshot(Team team, UUID ownerId, Map<UUID, Team.Role> members) {
        if (teams.get(team.id()) != team) return;
        Set<UUID> previousMembers = new HashSet<>(team.members().keySet());
        team.setOwner(ownerId);
        team.replaceMembers(members);
        byPlayer.entrySet().removeIf(entry -> entry.getValue() == team);
        for (UUID member : members.keySet()) byPlayer.put(member, team);
        for (UUID member : previousMembers) if (!members.containsKey(member)) notifyChatMembershipChanged(member);
        for (UUID member : members.keySet()) if (!previousMembers.contains(member)) notifyChatMembershipChanged(member);
    }

    private void notifyChatMembershipChanged(UUID playerId) {
        if (plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core && core.getTeamBenefits() != null)
            core.getTeamBenefits().membershipChanged(playerId);
        if (plugin instanceof StrafeSMPCore core && core.getTeamChat() != null) core.getTeamChat().onMembershipChanged(playerId);
    }

    private <T> CompletableFuture<T> onMainCompletion(CompletableFuture<T> source, Consumer<T> onSuccess, Runnable always) {
        MainCompletion<T> completion = new MainCompletion<>(onSuccess, always);
        pendingMainCompletions.add(completion);
        source.whenComplete((value, error) -> {
            Runnable apply = () -> completion.apply(value, error);
            if (Bukkit.isPrimaryThread() && !operationsStopping) {
                apply.run();
            } else if (operationsStopping || !plugin.isEnabled()) {
                completion.fail(error,
                    new IllegalStateException("Plugin was disabled before team persistence completion"));
            } else {
                try {
                    Bukkit.getScheduler().runTask(plugin, apply);
                } catch (Throwable schedulingError) {
                    completion.fail(error, schedulingError);
                }
            }
        });
        return completion.future;
    }

    private void stopPendingOperations() {
        operationsStopping = true;
        for (MainCompletion<?> completion : List.copyOf(pendingMainCompletions)) {
            completion.fail(null, new IllegalStateException("Plugin is shutting down"));
        }
        alliances.shutdown();
        warpPasswords.close();
    }

    private final class MainCompletion<T> {
        private final CompletableFuture<T> future = new CompletableFuture<>();
        private final Consumer<T> onSuccess;
        private final Runnable always;
        private final AtomicBoolean settled = new AtomicBoolean();

        private MainCompletion(Consumer<T> onSuccess, Runnable always) {
            this.onSuccess = onSuccess;
            this.always = always;
        }

        private void apply(T value, Throwable error) {
            if (!settled.compareAndSet(false, true)) return;
            Throwable failure = error;
            try {
                if (failure == null) onSuccess.accept(value);
            } catch (Throwable callbackError) {
                failure = callbackError;
            }
            try {
                always.run();
            } catch (Throwable cleanupError) {
                if (failure == null) failure = cleanupError;
                else failure.addSuppressed(cleanupError);
            } finally {
                pendingMainCompletions.remove(this);
            }
            if (failure == null) future.complete(value);
            else future.completeExceptionally(failure);
        }

        private void fail(Throwable sourceError, Throwable dispatchError) {
            if (!settled.compareAndSet(false, true)) return;
            Throwable failure = sourceError == null ? dispatchError : sourceError;
            if (sourceError != null && dispatchError != sourceError) failure.addSuppressed(dispatchError);
            try {
                always.run();
            } catch (Throwable cleanupError) {
                failure.addSuppressed(cleanupError);
            } finally {
                pendingMainCompletions.remove(this);
            }
            future.completeExceptionally(failure);
        }
    }

    private void runMain(Runnable task) {
        if (Bukkit.isPrimaryThread()) task.run();
        else if (plugin.isEnabled()) {
            try { Bukkit.getScheduler().runTask(plugin, task); }
            catch (RuntimeException ignored) { }
        }
    }

    private static String encodeItems(ItemStack[] contents) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); BukkitObjectOutputStream out = new BukkitObjectOutputStream(bytes)) {
            out.writeObject(storageSnapshot(contents));
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (IOException exception) { throw new IllegalStateException("Could not serialize team storage", exception); }
    }
    private static ItemStack[] decodeItems(String encoded) {
        try (ByteArrayInputStream bytes = new ByteArrayInputStream(Base64.getDecoder().decode(encoded)); BukkitObjectInputStream in = new BukkitObjectInputStream(bytes)) {
            Object value = in.readObject();
            if (!(value instanceof ItemStack[] items) || (items.length < 9 || items.length > 54 || items.length % 9 != 0))
                throw new IOException("Stored team chest must contain 1-6 rows");
            return storageSnapshot(items);
        } catch (Exception exception) {
            throw new IllegalStateException("Could not deserialize stored team chest", exception);
        }
    }

    private static final class SharedStorageHolder implements InventoryHolder {
        private final UUID teamId;
        private SharedStorageHolder(UUID teamId) { this.teamId = teamId; }
        @Override public Inventory getInventory() { return null; }
    }

    public record Invitation(UUID teamId, long expiresAt) {}
    public record LeaveOutcome(boolean teamDeleted, boolean ownershipTransferred, UUID ownerId, Map<UUID, Team.Role> members) {
        public LeaveOutcome { members = Collections.unmodifiableMap(new LinkedHashMap<>(members)); }
    }
    public record BattleRow(UUID id, boolean ranked, String teamA, String teamB, String winner, int duration, int size, int pointsA, int pointsB, long endedAt) {}
    public record SoloStats(int points, int wins, int losses) {}
    private record RatedTeamResult(MatchRating.Points deltas, Integer pointsA, Integer pointsB) {}
    private record RatedSoloResult(MatchRating.Points deltas, SoloResult stats) {}
    public enum HistoryScope { TEAM, PLAYER, ALL }
    public record HistoryClear(int teamBattles, int soloBattles) {}
    private record SoloResult(SoloStats playerA, SoloStats playerB) {}
    public record SoloBattleRow(UUID id, String playerA, String playerB, String winner, int duration, int pointsA, int pointsB, long endedAt, boolean ranked) {}
    private record SoloRecord(UUID playerId, SoloStats stats) {}
    private record MemberRecord(UUID playerId, Team.Role role, long joinedAt) {}
    private record MembershipSnapshot(UUID ownerId, Map<UUID, Team.Role> members) {
        private MembershipSnapshot { members = Collections.unmodifiableMap(new LinkedHashMap<>(members)); }
    }
    private record LocalPointBalance(boolean team, UUID id, int points, int wins, int losses, String displayName) {}
    private static final class TeamRecord {
        private final Team team;
        private final String homeWorld;
        private final double homeX, homeY, homeZ;
        private final float homeYaw, homePitch;
        private final List<WarpRecord> warps = new ArrayList<>();
        private String storage, banner;
        private boolean legacyRank;
        private TeamRecord(Team team, String homeWorld, double homeX, double homeY, double homeZ, float homeYaw, float homePitch) {
            this.team = team; this.homeWorld = homeWorld; this.homeX = homeX; this.homeY = homeY; this.homeZ = homeZ; this.homeYaw = homeYaw; this.homePitch = homePitch;
        }
    }
    private record WarpRecord(String name, UUID worldId, double x, double y, double z, float yaw, float pitch, String passwordHash) {}
}
