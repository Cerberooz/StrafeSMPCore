package cerberooz.cerberooz.strafeSMPCore.team;

import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.bukkit.Location;
import static org.mockito.Mockito.*;

public final class TeamWarpFeaturesVerification {
    public static void run() throws Exception {
        try (var passwords = new WarpPasswords()) {
            String hash = passwords.submit(() -> WarpPasswords.hash("s3cret")).get(5, TimeUnit.SECONDS);
            require(!hash.contains("s3cret") && !hash.equals(WarpPasswords.hash("s3cret")), "Passwords use independent salts");
            require(WarpPasswords.matches(hash, "s3cret") && !WarpPasswords.matches(hash, "wrong")
                    && !WarpPasswords.matches(hash, null) && !WarpPasswords.matches("bad-hash", "s3cret"), "Protected warps reject missing, wrong and malformed passwords");
            require(WarpPasswords.matches("", null), "Existing unprotected warps stay open");
            require(passwords.submit(() -> Thread.currentThread().getName()).get().equals("Strafe-WarpPasswords"), "Hashing runs on a dedicated worker");
            Team team = new Team(UUID.randomUUID(), "Team", "TAG", UUID.randomUUID(), 1000, 0, 0, false);
            team.setWarp("Base", new Location(null, 0, 70, 0), hash);
            require(team.warpPassword("BASE").equals(hash), "Password and warp names use the same case normalization");
            team.removeWarp("base");
            team.setWarp("base", new Location(null, 0, 70, 0));
            require(team.warpPassword("base").isEmpty(), "Deleting and recreating a warp cannot leave its old password behind");
            var bypass = Class.forName("cerberooz.cerberooz.strafeSMPCore.command.TeamCommand")
                    .getDeclaredMethod("canBypassWarpPassword", org.bukkit.entity.Player.class, Team.class);
            bypass.setAccessible(true);
            var player = mock(org.bukkit.entity.Player.class);
            UUID member = UUID.randomUUID();
            when(player.getUniqueId()).thenReturn(member);
            team.addMember(member, Team.Role.MEMBER);
            require(!(boolean) bypass.invoke(null, player, team), "Regular members must verify passwords");
            team.setRole(member, Team.Role.MANAGER);
            require((boolean) bypass.invoke(null, player, team), "Managers bypass passwords");
            team.setRole(member, Team.Role.OWNER);
            require((boolean) bypass.invoke(null, player, team), "Owners bypass passwords");
            team.setRole(member, Team.Role.MEMBER);
            when(player.hasPermission("strafesmpcore.admin")).thenReturn(true);
            require((boolean) bypass.invoke(null, player, team), "Administrators bypass passwords");
            try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:"); var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE team_warps(name TEXT PRIMARY KEY)");
                statement.execute("INSERT INTO team_warps(name) VALUES('old')");
                var migrate = cerberooz.cerberooz.strafeSMPCore.storage.Database.class.getDeclaredMethod("ensureTableColumn",
                        java.sql.Statement.class, String.class, String.class, String.class);
                migrate.setAccessible(true);
                migrate.invoke(null, statement, "team_warps", "password_hash", "VARCHAR(160) NOT NULL DEFAULT ''");
                migrate.invoke(null, statement, "team_warps", "password_hash", "VARCHAR(160) NOT NULL DEFAULT ''");
                try (var row = statement.executeQuery("SELECT password_hash FROM team_warps WHERE name='old'")) {
                    require(row.next() && row.getString(1).isEmpty(), "Schema upgrades preserve existing open warps and are idempotent");
                }
                try (var update = connection.prepareStatement("UPDATE team_warps SET password_hash=? WHERE name='old'")) {
                    update.setString(1, hash); update.executeUpdate();
                }
                try (var row = statement.executeQuery("SELECT password_hash FROM team_warps WHERE name='old'")) {
                    require(row.next() && WarpPasswords.matches(row.getString(1), "s3cret"), "Persisted hashes survive a database round trip");
                }
            }
            verifyCall(team, member);
        }
    }

    private static void verifyCall(Team team, UUID member) throws Exception {
        var commandType = cerberooz.cerberooz.strafeSMPCore.command.TeamCommand.class;
        var command = mock(commandType, CALLS_REAL_METHODS);
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(new org.bukkit.configuration.file.YamlConfiguration());
        var messages = mock(cerberooz.cerberooz.strafeSMPCore.message.Messages.class);
        for (var entry : java.util.Map.of("plugin", plugin, "messages", messages, "teamCalls", new java.util.HashMap<>()).entrySet()) {
            var field = commandType.getDeclaredField(entry.getKey()); field.setAccessible(true); field.set(command, entry.getValue());
        }
        var caller = mock(org.bukkit.entity.Player.class);
        when(caller.getUniqueId()).thenReturn(member);
        when(caller.getName()).thenReturn("Caller");
        var world = mock(org.bukkit.World.class);
        when(world.getName()).thenReturn("world");
        when(caller.getLocation()).thenReturn(new Location(world, 120.5, 64, -34.2));
        var teammate = mock(org.bukkit.entity.Player.class);
        var outsider = mock(org.bukkit.entity.Player.class);
        var message = net.kyori.adventure.text.Component.text("Caller needs help!");
        when(messages.componentWithoutPrefix(eq("team.call-message"), anyMap())).thenAnswer(call -> {
            java.util.Map<String, Object> values = call.getArgument(1);
            require(values.get("player").equals("Caller") && values.get("z").equals(-35)
                    && values.get("world").equals("world"), "Call uses live block coordinates, including negative coordinates");
            return message;
        });
        var call = commandType.getDeclaredMethod("call", org.bukkit.entity.Player.class, Team.class);
        call.setAccessible(true);
        try (var bukkit = mockStatic(org.bukkit.Bukkit.class)) {
            bukkit.when(() -> org.bukkit.Bukkit.getPlayer(member)).thenReturn(caller);
            bukkit.when(() -> org.bukkit.Bukkit.getPlayer(team.owner())).thenReturn(teammate);
            call.invoke(command, caller, team);
            call.invoke(command, caller, team);
            verify(caller, times(1)).sendMessage(message);
            verify(teammate, times(1)).sendMessage(message);
            verify(messages).send(eq(caller), eq("team.call-cooldown"), argThat(values -> ((Number) values.get("seconds")).longValue() > 0));
            verifyNoInteractions(outsider);
        }
    }

    private static void require(boolean success, String reason) { if (!success) throw new AssertionError(reason); }
}
