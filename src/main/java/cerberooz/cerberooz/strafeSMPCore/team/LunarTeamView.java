package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.util.*;
import java.util.logging.Level;

/** Optional Apollo bridge. All Bukkit reads and sends run on the server thread, twice per second. */
public final class LunarTeamView implements Listener, AutoCloseable {
    interface Transport {
        Object player(UUID id) throws Exception;
        void update(Object viewer, List<Member> members) throws Exception;
        void reset(Object viewer) throws Exception;
    }
    record Member(UUID id, String name, String world, double x, double y, double z) {}
    private final JavaPlugin plugin;
    private final BattleService battles;
    private final Transport transport;
    // UUID only: never retain disconnected Player objects or stale world references.
    private final Set<UUID> cleared = new HashSet<>();
    private final Map<UUID, Sent> sent = new HashMap<>();
    private record Sent(Object recipient, List<Member> members) {}
    private BukkitTask task;
    private boolean warned;

    LunarTeamView(JavaPlugin plugin, BattleService battles, Transport transport) {
        this.plugin = plugin; this.battles = battles; this.transport = transport;
    }
    public static LunarTeamView start(JavaPlugin plugin, BattleService battles) {
        Plugin apollo = Bukkit.getPluginManager().getPlugin("Apollo-Bukkit");
        if (apollo == null || !apollo.isEnabled()) return null;
        try {
            LunarTeamView bridge = new LunarTeamView(plugin, battles, new ApolloTeamTransport(apollo));
            Bukkit.getPluginManager().registerEvents(bridge, plugin);
            bridge.task = Bukkit.getScheduler().runTaskTimer(plugin, bridge::tick, 1L, 10L);
            plugin.getLogger().info("Enabled Lunar Team View integration.");
            return bridge;
        } catch (Exception | LinkageError error) {
            plugin.getLogger().log(Level.WARNING, "Lunar Team View could not start; teams remain available.", error);
            return null;
        }
    }
    void tick() {
        boolean enabled = plugin.getConfig().getBoolean("teams.enabled", true)
            && plugin.getConfig().getBoolean("teams.lunar-team-view.enabled", true);
        Set<UUID> online = new HashSet<>();
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            UUID id = viewer.getUniqueId(); online.add(id);
            try {
                Object recipient = transport.player(id);
                if (recipient == null) { cleared.remove(id); sent.remove(id); continue; }
                Sent previous = sent.get(id);
                if (previous != null && previous.recipient != recipient) { sent.remove(id); cleared.remove(id); previous = null; }
                List<Member> members = enabled ? members(viewer) : List.of();
                if (members.isEmpty()) {
                    // Reset once even on initial Apollo handshake, clearing any old server list.
                    if (!cleared.contains(id)) { transport.reset(recipient); cleared.add(id); }
                    sent.put(id, new Sent(recipient, List.of()));
                    continue;
                }
                if (previous != null && previous.members.equals(members)) continue;
                transport.update(recipient, members);
                sent.put(id, new Sent(recipient, List.copyOf(members)));
                // Next empty tick must issue a reset, even if the last update failed halfway.
                cleared.remove(id);
            } catch (Exception | LinkageError error) {
                if (!warned) {
                    warned = true;
                    plugin.getLogger().log(Level.WARNING, "Lunar Team View update failed; check Apollo compatibility.", error);
                }
                // Best-effort clear rather than leaving stale team locations on the client.
                try { Object recipient = transport.player(id); if (recipient != null) transport.reset(recipient); }
                catch (Exception | LinkageError ignored) { }
                cleared.remove(id);
                sent.remove(id);
            }
        }
        cleared.retainAll(online);
        sent.keySet().retainAll(online);
    }
    List<Member> members(Player viewer) {
        List<Member> result = new ArrayList<>();
        for (UUID id : battles.teamViewMembers(viewer)) {
            Player member = Bukkit.getPlayer(id);
            if (member == null || !member.isOnline() || member.isDead() || member.getGameMode() == GameMode.SPECTATOR
                || !viewer.canSee(member) || !viewer.getWorld().equals(member.getWorld())) continue;
            Location at = member.getLocation();
            result.add(new Member(id, member.getName(), member.getWorld().getName(), at.getX(), at.getY(), at.getZ()));
        }
        result.sort(Comparator.comparing(Member::id));
        return result;
    }
    @EventHandler public void onQuit(PlayerQuitEvent event) { cleared.remove(event.getPlayer().getUniqueId()); sent.remove(event.getPlayer().getUniqueId()); }
    @Override public void close() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        for (Player player : Bukkit.getOnlinePlayers()) {
            try { Object recipient = transport.player(player.getUniqueId()); if (recipient != null) transport.reset(recipient); }
            catch (Exception | LinkageError ignored) { }
        }
        cleared.clear();
        sent.clear();
    }
}
