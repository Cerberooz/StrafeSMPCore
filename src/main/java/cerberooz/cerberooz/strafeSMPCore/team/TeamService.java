package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class TeamService {
    private final JavaPlugin plugin;
    private final Database database;
    private final BlacklistWordsConfig blacklistWords;
    private final Map<UUID, Team> teams = new LinkedHashMap<>();
    private final Map<String, Team> byName = new HashMap<>();
    private final Map<UUID, Team> byPlayer = new HashMap<>();
    private final Map<UUID, SoloStats> soloStats = new HashMap<>();
    private final Map<UUID, Inventory> storageInventories = new HashMap<>();
    private final Map<UUID, Invitation> invitations = new ConcurrentHashMap<>();
    private final Set<String> reservedNames = ConcurrentHashMap.newKeySet();
    private final Set<String> reservedPrefixes = ConcurrentHashMap.newKeySet();
    private final int startPoints;

    public TeamService(JavaPlugin plugin, Database database, BlacklistWordsConfig blacklistWords) {
        this.plugin = plugin;
        this.database = database;
        this.blacklistWords = blacklistWords;
        this.startPoints = plugin.getConfig().getInt("competitive.starting-points", 1000);
    }

    public void load() throws Exception {
        List<TeamRecord> loaded = database.submit(connection -> {
            Map<UUID, TeamRecord> result = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT * FROM teams ORDER BY created_at,id")) {
                while (rs.next()) {
                    UUID id = UUID.fromString(rs.getString("id"));
                    Team team = new Team(id, rs.getString("name"), rs.getString("prefix"), UUID.fromString(rs.getString("owner_uuid")), rs.getInt("points"), rs.getInt("wins"), rs.getInt("losses"), rs.getBoolean("pvp_enabled"));
                    String worldId = rs.getString("home_world");
                    result.put(id, new TeamRecord(team, worldId, rs.getDouble("home_x"), rs.getDouble("home_y"), rs.getDouble("home_z"), rs.getFloat("home_yaw"), rs.getFloat("home_pitch")));
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT player_uuid,team_id,role FROM team_members")) {
                while (rs.next()) {
                    TeamRecord record = result.get(UUID.fromString(rs.getString("team_id")));
                    if (record == null) continue;
                    UUID player = UUID.fromString(rs.getString("player_uuid"));
                    Team.Role role = Team.Role.valueOf(rs.getString("role"));
                    record.team.addMember(player, role);
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT team_id,name,world_uuid,x,y,z,yaw,pitch FROM team_warps")) {
                while (rs.next()) {
                    TeamRecord record = result.get(UUID.fromString(rs.getString("team_id")));
                    if (record != null) record.warps.add(new WarpRecord(rs.getString("name"), UUID.fromString(rs.getString("world_uuid")), rs.getDouble("x"), rs.getDouble("y"), rs.getDouble("z"), rs.getFloat("yaw"), rs.getFloat("pitch")));
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT team_id,contents FROM team_storage")) {
                while (rs.next()) {
                    TeamRecord record = result.get(UUID.fromString(rs.getString("team_id")));
                    if (record != null) record.storage = rs.getString("contents");
                }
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
                if (world != null) team.setWarp(warp.name, new Location(world, warp.x, warp.y, warp.z, warp.yaw, warp.pitch));
            }
            if (record.storage != null) team.setStorage(decodeItems(record.storage));
            register(team);
        }
        List<SoloRecord> ratings = database.submit(connection -> {
            List<SoloRecord> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT player_uuid,points,wins,losses FROM player_points")) {
                while (rs.next()) rows.add(new SoloRecord(UUID.fromString(rs.getString("player_uuid")), new SoloStats(rs.getInt("points"), rs.getInt("wins"), rs.getInt("losses"))));
            } return rows;
        }).get(30, TimeUnit.SECONDS);
        for (SoloRecord rating : ratings) soloStats.put(rating.playerId, rating.stats);
    }

    public boolean isLoaded() { return true; }
    public Collection<Team> all() { return Collections.unmodifiableCollection(teams.values()); }
    public Team byId(UUID id) { return teams.get(id); }
    public Team byPlayer(UUID player) { return byPlayer.get(player); }
    public Team find(String nameOrPrefix) {
        if (nameOrPrefix == null) return null;
        String key = TeamFormatting.key(nameOrPrefix.replace("[", "").replace("]", ""));
        Team exact = byName.get(key);
        if (exact != null) return exact;
        return teams.values().stream().filter(t -> TeamFormatting.key(t.prefix()).equals(key)).findFirst().orElse(null);
    }
    public List<Team> ranked() { return teams.values().stream().sorted(Comparator.comparingInt(Team::points).reversed().thenComparing(team -> TeamFormatting.plain(team.name()), String.CASE_INSENSITIVE_ORDER)).toList(); }
    public SoloStats soloStats(UUID player) { return soloStats.getOrDefault(player, new SoloStats(startPoints, 0, 0)); }
    public List<Map.Entry<UUID, SoloStats>> soloRanked() { return soloStats.entrySet().stream().sorted(Comparator.comparingInt((Map.Entry<UUID, SoloStats> e) -> e.getValue().points).reversed()).toList(); }
    /** Returns the same live inventory to every viewer of a team's shared chest. Call on the server thread. */
    public Inventory storageInventory(Team team, String title) {
        return storageInventories.computeIfAbsent(team.id(), ignored -> {
            Inventory inventory = Bukkit.createInventory(new SharedStorageHolder(team.id()), 27, title);
            inventory.setContents(team.storage());
            return inventory;
        });
    }

    public void forgetStorageInventory(UUID teamId, Inventory inventory) {
        if (inventory.getViewers().isEmpty()) storageInventories.remove(teamId, inventory);
    }

    public static boolean isSharedStorage(Inventory inventory) {
        return inventory.getHolder() instanceof SharedStorageHolder;
    }

    public static UUID sharedStorageTeamId(Inventory inventory) {
        return inventory.getHolder() instanceof SharedStorageHolder holder ? holder.teamId : null;
    }

    public CompletableFuture<Team> create(UUID owner, String rawName) {
        String name;
        try { name = TeamFormatting.name(rawName, plugin.getConfig().getInt("teams.team-name-length", 32)); }
        catch (IllegalArgumentException error) { return CompletableFuture.failedFuture(error); }
        if (TeamBlacklist.blocks(name, blacklistWords.names())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("blacklisted-name"));
        }
        String nameKey = TeamFormatting.key(name);
        if (byPlayer.containsKey(owner) || !keyAvailable(nameKey, null)) return CompletableFuture.failedFuture(new IllegalArgumentException("exists"));
        int prefixLen = Math.min(64, Math.max(1, plugin.getConfig().getInt("teams.team-prefix-length", 4)));
        String prefix = availablePrefix(TeamFormatting.plain(name), prefixLen, Set.of(), nameKey);
        if (prefix == null) return CompletableFuture.failedFuture(new IllegalArgumentException("no-prefix-available"));
        String prefixKey = TeamFormatting.key(prefix);
        reservedNames.add(nameKey);
        reservedPrefixes.add(prefixKey);
        Team team = new Team(UUID.randomUUID(), name, prefix, owner, startPoints, 0, 0, false);
        long now = System.currentTimeMillis();
        return database.submit(connection -> {
            connection.setAutoCommit(false);
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO teams(id,name,prefix,owner_uuid,points,created_at) VALUES(?,?,?,?,?,?)")) {
                insert.setString(1, team.id().toString()); insert.setString(2, team.name()); insert.setString(3, team.prefix()); insert.setString(4, owner.toString()); insert.setInt(5, startPoints); insert.setLong(6, now); insert.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_members(player_uuid,team_id,role,joined_at) VALUES(?,?,?,?)")) {
                insert.setString(1, owner.toString()); insert.setString(2, team.id().toString()); insert.setString(3, Team.Role.OWNER.name()); insert.setLong(4, now); insert.executeUpdate();
            }
            connection.commit();
            return team;
        }).whenComplete((value, error) -> {
            runMain(() -> {
                if (error == null) register(team);
                reservedNames.remove(nameKey);
                reservedPrefixes.remove(prefixKey);
            });
        });
    }

    public void invite(UUID inviter, UUID target) {
        Team team = byPlayer.get(inviter);
        if (team == null || !team.hasPermission(inviter)) throw new IllegalArgumentException("permission");
        invite(team, target);
    }

    public void invite(Team team, UUID target) {
        if (byPlayer.containsKey(target)) throw new IllegalArgumentException("already");
        if (team.members().size() >= plugin.getConfig().getInt("teams.team-limit", 5)) throw new IllegalArgumentException("full");
        invitations.put(target, new Invitation(team.id(), System.currentTimeMillis() + 120_000));
    }

    public Team invitationTeam(UUID player) {
        Invitation invitation = invitations.get(player);
        return invitation == null || invitation.expiresAt < System.currentTimeMillis() ? null : byId(invitation.teamId);
    }

    public CompletableFuture<Void> setPoints(Team team, int points) {
        return database.<Void>submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET points=? WHERE id=?")) { statement.setInt(1, Math.max(0, points)); statement.setString(2, team.id().toString()); statement.executeUpdate(); } return null; })
            .whenComplete((v, e) -> { if (e == null) runMain(() -> team.setPoints(Math.max(0, points))); });
    }

    public CompletableFuture<Team> accept(UUID player) {
        Invitation invitation = invitations.get(player);
        if (invitation == null || invitation.expiresAt < System.currentTimeMillis()) return CompletableFuture.failedFuture(new IllegalArgumentException("expired"));
        Team team = teams.get(invitation.teamId);
        if (team == null || byPlayer.containsKey(player)) return CompletableFuture.failedFuture(new IllegalArgumentException("invalid"));
        if (team.members().size() >= plugin.getConfig().getInt("teams.team-limit", 5)) return CompletableFuture.failedFuture(new IllegalArgumentException("full"));
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("INSERT INTO team_members(player_uuid,team_id,role,joined_at) VALUES(?,?,?,?)")) {
                statement.setString(1, player.toString()); statement.setString(2, team.id().toString()); statement.setString(3, Team.Role.MEMBER.name()); statement.setLong(4, System.currentTimeMillis()); statement.executeUpdate();
            }
            return team;
        }).whenComplete((t, error) -> {
            if (error == null) runMain(() -> { team.addMember(player, Team.Role.MEMBER); byPlayer.put(player, team); invitations.remove(player); });
        });
    }

    public void decline(UUID player) { invitations.remove(player); }

    public CompletableFuture<Void> leave(UUID player) {
        Team team = byPlayer.get(player);
        if (team == null) return CompletableFuture.failedFuture(new IllegalArgumentException("no-team"));
        UUID newOwner = null;
        if (team.owner().equals(player) && team.members().size() > 1) {
            newOwner = team.members().entrySet().stream().filter(e -> !e.getKey().equals(player)).sorted(Comparator.comparingInt(e -> e.getValue() == Team.Role.MANAGER ? 0 : 1)).map(Map.Entry::getKey).findFirst().orElse(null);
        }
        UUID transfer = newOwner;
        return database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            if (transfer == null && team.owner().equals(player)) {
                try (PreparedStatement statement = connection.prepareStatement("DELETE FROM teams WHERE id=?")) { statement.setString(1, team.id().toString()); statement.executeUpdate(); }
            } else {
                try (PreparedStatement statement = connection.prepareStatement("DELETE FROM team_members WHERE player_uuid=?")) { statement.setString(1, player.toString()); statement.executeUpdate(); }
                if (transfer != null) {
                    try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET owner_uuid=? WHERE id=?")) { update.setString(1, transfer.toString()); update.setString(2, team.id().toString()); update.executeUpdate(); }
                    try (PreparedStatement update = connection.prepareStatement("UPDATE team_members SET role='MANAGER' WHERE team_id=? AND role='OWNER'")) { update.setString(1, team.id().toString()); update.executeUpdate(); }
                    try (PreparedStatement update = connection.prepareStatement("UPDATE team_members SET role='OWNER' WHERE player_uuid=?")) { update.setString(1, transfer.toString()); update.executeUpdate(); }
                }
            }
            connection.commit(); return null;
        }).whenComplete((v, error) -> {
            if (error == null) runMain(() -> {
                if (transfer == null && team.owner().equals(player)) unregister(team);
                else { team.removeMember(player); byPlayer.remove(player); if (transfer != null) team.setOwner(transfer); }
            });
        });
    }

    public CompletableFuture<Void> disband(Team team) {
        return database.<Void>submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("DELETE FROM teams WHERE id=?")) { statement.setString(1, team.id().toString()); statement.executeUpdate(); } return null; })
            .whenComplete((v, e) -> { if (e == null) runMain(() -> unregister(team)); });
    }

    public CompletableFuture<Void> setRole(Team team, UUID target, Team.Role role) {
        return database.<Void>submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("UPDATE team_members SET role=? WHERE team_id=? AND player_uuid=?")) { statement.setString(1, role.name()); statement.setString(2, team.id().toString()); statement.setString(3, target.toString()); statement.executeUpdate(); } return null; })
            .whenComplete((v, e) -> { if (e == null) runMain(() -> team.setRole(target, role)); });
    }

    public CompletableFuture<Void> setPrefix(Team team, String prefix) {
        String formatted;
        try { formatted = TeamFormatting.prefix(prefix, plugin.getConfig().getInt("teams.team-prefix-length", 4)); }
        catch (IllegalArgumentException error) { return CompletableFuture.failedFuture(error); }
        if (TeamBlacklist.blocks(formatted, blacklistWords.prefixes())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("blacklisted-prefix"));
        }
        String key = TeamFormatting.key(formatted);
        if (!keyAvailable(key, team)) return CompletableFuture.failedFuture(new IllegalArgumentException("prefix-exists"));
        reservedPrefixes.add(key);
        return database.<Void>submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET prefix=? WHERE id=?")) { statement.setString(1, formatted); statement.setString(2, team.id().toString()); statement.executeUpdate(); } return null; })
            .whenComplete((v, e) -> runMain(() -> {
                if (e == null) team.setPrefix(formatted);
                reservedPrefixes.remove(key);
            }));
    }

    public CompletableFuture<Void> setName(Team team, String rawName) {
        String name;
        try { name = TeamFormatting.name(rawName, plugin.getConfig().getInt("teams.team-name-length", 32)); }
        catch (IllegalArgumentException error) { return CompletableFuture.failedFuture(error); }
        if (TeamBlacklist.blocks(name, blacklistWords.names())) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("blacklisted-name"));
        }
        String newKey = TeamFormatting.key(name);
        String oldKey = TeamFormatting.key(team.name());
        if (!keyAvailable(newKey, team)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("exists"));
        }
        if (!reservedNames.add(newKey)) return CompletableFuture.failedFuture(new IllegalArgumentException("exists"));
        return database.<Void>submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET name=? WHERE id=?")) {
                statement.setString(1, name);
                statement.setString(2, team.id().toString());
                statement.executeUpdate();
            }
            return null;
        }).whenComplete((ignored, error) -> runMain(() -> {
            if (error == null) {
                byName.remove(oldKey, team);
                team.setName(name);
                byName.put(newKey, team);
            }
            reservedNames.remove(newKey);
        }));
    }

    public CompletableFuture<Void> setFriendlyFire(Team team, boolean enabled) {
        return database.<Void>submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET pvp_enabled=? WHERE id=?")) { statement.setBoolean(1, enabled); statement.setString(2, team.id().toString()); statement.executeUpdate(); } return null; })
            .whenComplete((v, e) -> { if (e == null) runMain(() -> team.setFriendlyFire(enabled)); });
    }

    public CompletableFuture<Void> setHome(Team team, Location location) {
        return database.<Void>submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET home_world=?,home_x=?,home_y=?,home_z=?,home_yaw=?,home_pitch=? WHERE id=?")) {
                statement.setString(1, location.getWorld().getUID().toString()); statement.setDouble(2, location.getX()); statement.setDouble(3, location.getY()); statement.setDouble(4, location.getZ()); statement.setFloat(5, location.getYaw()); statement.setFloat(6, location.getPitch()); statement.setString(7, team.id().toString()); statement.executeUpdate();
            } return null;
        }).whenComplete((v, e) -> { if (e == null) runMain(() -> team.setHome(location)); });
    }

    public CompletableFuture<Void> clearHome(Team team) {
        return database.<Void>submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("UPDATE teams SET home_world=NULL,home_x=NULL,home_y=NULL,home_z=NULL,home_yaw=NULL,home_pitch=NULL WHERE id=?")) { statement.setString(1, team.id().toString()); statement.executeUpdate(); } return null; })
            .whenComplete((v, e) -> { if (e == null) runMain(() -> team.setHome(null)); });
    }

    public CompletableFuture<Void> setWarp(Team team, String name, Location location) {
        return database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            String sql = "INSERT INTO team_warps(team_id,name,world_uuid,x,y,z,yaw,pitch) VALUES(?,?,?,?,?,?,?,?)";
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM team_warps WHERE team_id=? AND name=?")) { delete.setString(1, team.id().toString()); delete.setString(2, name.toLowerCase(Locale.ROOT)); delete.executeUpdate(); }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, team.id().toString()); statement.setString(2, name.toLowerCase(Locale.ROOT)); statement.setString(3, location.getWorld().getUID().toString()); statement.setDouble(4, location.getX()); statement.setDouble(5, location.getY()); statement.setDouble(6, location.getZ()); statement.setFloat(7, location.getYaw()); statement.setFloat(8, location.getPitch()); statement.executeUpdate();
            }
            connection.commit();
            return null;
        }).whenComplete((v, e) -> { if (e == null) runMain(() -> team.setWarp(name, location)); });
    }

    public CompletableFuture<Void> deleteWarp(Team team, String name) {
        return database.<Void>submit(connection -> { try (PreparedStatement statement = connection.prepareStatement("DELETE FROM team_warps WHERE team_id=? AND name=?")) { statement.setString(1, team.id().toString()); statement.setString(2, name.toLowerCase(Locale.ROOT)); statement.executeUpdate(); } return null; })
            .whenComplete((v, e) -> { if (e == null) runMain(() -> team.removeWarp(name)); });
    }

    public CompletableFuture<Void> saveStorage(Team team, ItemStack[] contents) {
        ItemStack[] snapshot = new ItemStack[27];
        for (int i = 0; i < Math.min(snapshot.length, contents.length); i++) snapshot[i] = contents[i] == null ? null : contents[i].clone();
        String encoded = encodeItems(snapshot);
        return database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try (PreparedStatement update = connection.prepareStatement("UPDATE team_storage SET contents=? WHERE team_id=?")) {
                update.setString(1, encoded); update.setString(2, team.id().toString());
                if (update.executeUpdate() == 0) {
                    try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_storage(team_id,contents) VALUES(?,?)")) {
                        insert.setString(1, team.id().toString()); insert.setString(2, encoded); insert.executeUpdate();
                    }
                }
            }
            connection.commit();
            return null;
        }).whenComplete((v, e) -> { if (e == null) runMain(() -> team.setStorage(snapshot)); });
    }

    public CompletableFuture<Void> updateMatchResult(Team teamA, Team teamB, Team winner, boolean ranked, int deltaA, int deltaB, int battleSize, long startedAt, long endedAt, UUID matchId) {
        return database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            try (PreparedStatement update = connection.prepareStatement("UPDATE teams SET points=?,wins=?,losses=? WHERE id=?")) {
                Team[] pair = {teamA, teamB}; int[] delta = {deltaA, deltaB};
                for (int i = 0; i < pair.length; i++) { Team t = pair[i]; boolean won = winner != null && t.id().equals(winner.id()); update.setInt(1, t.points() + delta[i]); update.setInt(2, t.wins() + (won ? 1 : 0)); update.setInt(3, t.losses() + (winner != null && !won ? 1 : 0)); update.setString(4, t.id().toString()); update.addBatch(); }
                update.executeBatch();
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO team_battles(id,ranked,team_a,team_b,winner_team,started_at,ended_at,duration_seconds,battle_size,points_a,points_b) VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, matchId.toString()); insert.setBoolean(2, ranked); insert.setString(3, teamA.id().toString()); insert.setString(4, teamB.id().toString()); insert.setString(5, winner == null ? null : winner.id().toString()); insert.setLong(6, startedAt); insert.setLong(7, endedAt); insert.setInt(8, (int) ((endedAt - startedAt) / 1000)); insert.setInt(9, battleSize); insert.setInt(10, deltaA); insert.setInt(11, deltaB); insert.executeUpdate();
            }
            connection.commit(); return null;
        }).whenComplete((v, e) -> { if (e == null) runMain(() -> { teamA.setPoints(teamA.points() + deltaA); teamB.setPoints(teamB.points() + deltaB); if (winner != null) { winner.record(true); (winner.id().equals(teamA.id()) ? teamB : teamA).record(false); } }); });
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
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM team_battles WHERE ranked=TRUE AND ended_at>=? AND ((team_a=? AND team_b=?) OR (team_a=? AND team_b=?))")) {
                statement.setLong(1, since); statement.setString(2, teamA.toString()); statement.setString(3, teamB.toString()); statement.setString(4, teamB.toString()); statement.setString(5, teamA.toString());
                try (ResultSet rs = statement.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
            }
        });
    }

    public CompletableFuture<Integer> repeatedSoloMatches(UUID playerA, UUID playerB, long since) {
        return database.submit(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM solo_battles WHERE ended_at>=? AND ((player_a=? AND player_b=?) OR (player_a=? AND player_b=?))")) {
                statement.setLong(1, since); statement.setString(2, playerA.toString()); statement.setString(3, playerB.toString()); statement.setString(4, playerB.toString()); statement.setString(5, playerA.toString());
                try (ResultSet rs = statement.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
            }
        });
    }

    public CompletableFuture<Void> updateSoloMatchResult(UUID playerA, UUID playerB, UUID winner, int deltaA, int deltaB, boolean ranked, long startedAt, long endedAt, UUID matchId) {
        SoloStats statsA = soloStats(playerA), statsB = soloStats(playerB);
        int pointsA = Math.max(0, statsA.points + deltaA), pointsB = Math.max(0, statsB.points + deltaB);
        int winsA = statsA.wins + (playerA.equals(winner) ? 1 : 0), lossesA = statsA.losses + (winner != null && !playerA.equals(winner) ? 1 : 0);
        int winsB = statsB.wins + (playerB.equals(winner) ? 1 : 0), lossesB = statsB.losses + (winner != null && !playerB.equals(winner) ? 1 : 0);
        return database.<Void>submit(connection -> {
            connection.setAutoCommit(false);
            saveSoloStats(connection, playerA, pointsA, winsA, lossesA);
            saveSoloStats(connection, playerB, pointsB, winsB, lossesB);
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO solo_battles(id,player_a,player_b,winner_uuid,started_at,ended_at,duration_seconds,points_a,points_b,ranked) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, matchId.toString()); insert.setString(2, playerA.toString()); insert.setString(3, playerB.toString()); insert.setString(4, winner == null ? null : winner.toString()); insert.setLong(5, startedAt); insert.setLong(6, endedAt); insert.setInt(7, (int) ((endedAt - startedAt) / 1000)); insert.setInt(8, deltaA); insert.setInt(9, deltaB); insert.setBoolean(10, ranked); insert.executeUpdate();
            }
            connection.commit(); return null;
        }).whenComplete((v, e) -> { if (e == null) runMain(() -> { soloStats.put(playerA, new SoloStats(pointsA, winsA, lossesA)); soloStats.put(playerB, new SoloStats(pointsB, winsB, lossesB)); }); });
    }

    private void saveSoloStats(Connection connection, UUID player, int points, int wins, int losses) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("UPDATE player_points SET points=?,wins=?,losses=? WHERE player_uuid=?")) {
            update.setInt(1, points); update.setInt(2, wins); update.setInt(3, losses); update.setString(4, player.toString());
            if (update.executeUpdate() > 0) return;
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
        teams.put(team.id(), team); byName.put(TeamFormatting.key(team.name()), team);
        for (UUID member : team.members().keySet()) byPlayer.put(member, team);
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
        teams.remove(team.id()); byName.remove(TeamFormatting.key(team.name()));
        for (UUID member : team.members().keySet()) byPlayer.remove(member);
    }
    private void runMain(Runnable task) { if (Bukkit.isPrimaryThread()) task.run(); else Bukkit.getScheduler().runTask(plugin, task); }

    private static String encodeItems(ItemStack[] contents) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); BukkitObjectOutputStream out = new BukkitObjectOutputStream(bytes)) {
            out.writeObject(Arrays.copyOf(contents, 27));
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (IOException exception) { throw new IllegalStateException("Could not serialize team storage", exception); }
    }
    private static ItemStack[] decodeItems(String encoded) {
        try (ByteArrayInputStream bytes = new ByteArrayInputStream(Base64.getDecoder().decode(encoded)); BukkitObjectInputStream in = new BukkitObjectInputStream(bytes)) {
            return (ItemStack[]) in.readObject();
        } catch (Exception exception) { return new ItemStack[27]; }
    }

    private static final class SharedStorageHolder implements InventoryHolder {
        private final UUID teamId;
        private SharedStorageHolder(UUID teamId) { this.teamId = teamId; }
        @Override public Inventory getInventory() { return null; }
    }

    public record Invitation(UUID teamId, long expiresAt) {}
    public record BattleRow(UUID id, boolean ranked, String teamA, String teamB, String winner, int duration, int size, int pointsA, int pointsB, long endedAt) {}
    public record SoloStats(int points, int wins, int losses) {}
    public record SoloBattleRow(UUID id, String playerA, String playerB, String winner, int duration, int pointsA, int pointsB, long endedAt, boolean ranked) {}
    private record SoloRecord(UUID playerId, SoloStats stats) {}
    private static final class TeamRecord {
        private final Team team;
        private final String homeWorld;
        private final double homeX, homeY, homeZ;
        private final float homeYaw, homePitch;
        private final List<WarpRecord> warps = new ArrayList<>();
        private String storage;
        private TeamRecord(Team team, String homeWorld, double homeX, double homeY, double homeZ, float homeYaw, float homePitch) {
            this.team = team; this.homeWorld = homeWorld; this.homeX = homeX; this.homeY = homeY; this.homeZ = homeZ; this.homeYaw = homeYaw; this.homePitch = homePitch;
        }
    }
    private record WarpRecord(String name, UUID worldId, double x, double y, double z, float yaw, float pitch) {}
}
