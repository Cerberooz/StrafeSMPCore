package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;
import java.util.logging.Logger;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public final class LunarTeamViewVerification {
    private static int assertions;
    static void expect(boolean value, String message) { assertions++; if (!value) throw new AssertionError(message); }
    public static void main(String[] args) throws Exception {
        JavaPlugin plugin = mock(JavaPlugin.class); BattleService battles = mock(BattleService.class);
        YamlConfiguration config = new YamlConfiguration(); when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("LunarVerification"));
        World world = mock(World.class), otherWorld = mock(World.class); when(world.getName()).thenReturn("world");
        Player viewer = player("Viewer", world), member = player("Member", world);
        LunarTeamView.Transport transport = mock(LunarTeamView.Transport.class);
        Object recipient = new Object(); when(transport.player(viewer.getUniqueId())).thenReturn(recipient);
        UUID memberId = member.getUniqueId();
        when(battles.teamViewMembers(viewer)).thenReturn(List.of(memberId));
        when(viewer.canSee(member)).thenReturn(true);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(viewer, member));
            bukkit.when(() -> Bukkit.getPlayer(member.getUniqueId())).thenReturn(member);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            expect(LunarTeamView.start(plugin, battles) == null, "Apollo absent leaves integration disabled");
            LunarTeamView bridge = new LunarTeamView(plugin, battles, transport);
            expect(bridge.members(viewer).size() == 1, "same world teammate included");
            bridge.tick(); verify(transport).update(eq(recipient), argThat(m -> m.size() == 1 && m.getFirst().id().equals(member.getUniqueId()))); assertions++;
            bridge.tick(); bridge.tick(); verify(transport, times(1)).update(eq(recipient), anyList()); assertions++;
            when(member.getLocation()).thenReturn(new Location(world, 11, 64, 20));
            bridge.tick(); verify(transport, times(2)).update(eq(recipient), anyList()); assertions++;
            when(member.getWorld()).thenReturn(otherWorld); expect(bridge.members(viewer).isEmpty(), "cross world excluded");
            bridge.tick(); bridge.tick(); verify(transport, times(1)).reset(recipient); assertions++;
            when(member.getWorld()).thenReturn(world); when(member.isDead()).thenReturn(true);
            expect(bridge.members(viewer).isEmpty(), "dead member excluded"); when(member.isDead()).thenReturn(false);
            when(member.getGameMode()).thenReturn(GameMode.SPECTATOR); expect(bridge.members(viewer).isEmpty(), "spectator member excluded");
            when(member.getGameMode()).thenReturn(GameMode.SURVIVAL); when(viewer.canSee(member)).thenReturn(false);
            expect(bridge.members(viewer).isEmpty(), "vanished member excluded"); when(viewer.canSee(member)).thenReturn(true);
            bridge.tick(); config.set("teams.lunar-team-view.enabled", false); bridge.tick();
            verify(transport, times(2)).reset(recipient); assertions++;
            config.set("teams.lunar-team-view.enabled", true); bridge.tick();
            when(battles.teamViewMembers(viewer)).thenReturn(List.of()); bridge.tick();
            verify(transport, times(3)).reset(recipient); assertions++;
            bridge.close(); verify(transport, times(4)).reset(recipient); assertions++;
        }
        if (Boolean.getBoolean("verify.apollo.native")) nativeApi();
        System.out.println("Lunar Team View verification passed: " + assertions + " assertions");
    }
    static Player player(String name, World world) {
        Player player = mock(Player.class); when(player.getUniqueId()).thenReturn(UUID.randomUUID()); when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(true); when(player.getWorld()).thenReturn(world);
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL); when(player.getLocation()).thenReturn(new Location(world, 10, 64, 20)); return player;
    }
    static void nativeApi() throws Exception {
        Class<?> apollo = Class.forName("com.lunarclient.apollo.Apollo");
        Class<?> pm = Class.forName("com.lunarclient.apollo.player.ApolloPlayerManager");
        Class<?> mm = Class.forName("com.lunarclient.apollo.module.ApolloModuleManager");
        Class<?> tm = Class.forName("com.lunarclient.apollo.module.team.TeamModule");
        Object players = mock(pm), modules = mock(mm), team = mock(tm);
        when(mm.getMethod("getModule", Class.class).invoke(modules, tm)).thenReturn(team);
        var pf = apollo.getDeclaredField("playerManager"); pf.setAccessible(true); pf.set(null, players);
        var mf = apollo.getDeclaredField("moduleManager"); mf.setAccessible(true); mf.set(null, modules);
        try {
            org.bukkit.plugin.Plugin dependency = mock(org.bukkit.plugin.Plugin.class); when(dependency.isEnabled()).thenReturn(true);
            ApolloTeamTransport transport = new ApolloTeamTransport(dependency);
            UUID id = UUID.randomUUID(); Object value = transport.member(new LunarTeamView.Member(id, "Player", "world", 1, 2, 3));
            expect(value.getClass().getMethod("getPlayerUuid").invoke(value).equals(id), "real Apollo UUID builder");
            Object location = value.getClass().getMethod("getLocation").invoke(value);
            expect(location.getClass().getMethod("getWorld").invoke(location).equals("world"), "real Apollo location builder");
            Object recipient = mock(Class.forName("com.lunarclient.apollo.player.ApolloPlayer"));
            when(pm.getMethod("getPlayer", UUID.class).invoke(players, id)).thenReturn(Optional.of(recipient));
            expect(transport.player(id) == recipient, "real Apollo supported player lookup");
            transport.update(recipient, List.of(new LunarTeamView.Member(id,"Player","world",1,2,3))); transport.reset(recipient);
            expect(mockingDetails(team).getInvocations().size() == 2, "real Apollo update and reset signatures");
        } finally { pf.set(null, null); mf.set(null, null); }
    }
}
