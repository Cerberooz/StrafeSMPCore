package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.SoundCategory;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Async callbacks only capture/cancel chat. Team/alliance reads and delivery belong to the main thread. */
public final class TeamChatService implements Listener, AutoCloseable {
    public enum Channel { TEAM, ALLIES }
    private record Selection(UUID team, Channel channel) { }
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Messages messages;
    private final Map<UUID, Selection> selected = new ConcurrentHashMap<>();
    // Event keys are weak: privacy tracking cannot retain chat events or their Player objects.
    private final Map<Event, Boolean> privateEvents = Collections.synchronizedMap(new WeakHashMap<>());
    private volatile boolean closed;

    public TeamChatService(JavaPlugin plugin, TeamService teams, Messages messages) {
        this.plugin = plugin; this.teams = teams; this.messages = messages;
    }

    public boolean privateChat(Player player, Event event) {
        return event != null && privateEvents.containsKey(event)
            || !closed && player != null && selected.containsKey(player.getUniqueId());
    }

    public void reload() {
        if (plugin.getConfig().getBoolean("teams.enabled", true)) return;
        Set<UUID> active = Set.copyOf(selected.keySet()); selected.clear();
        for (UUID id : active) {
            Player player = Bukkit.getPlayer(id);
            if (player != null && player.isOnline()) messages.sendWithoutPrefix(player, "team.chat.disabled");
        }
    }

    /** Called after a committed roster change, including leave/rejoin of the same team UUID. */
    public void onMembershipChanged(UUID playerId) {
        if (selected.remove(playerId) == null) return;
        Player player = Bukkit.getPlayer(playerId);
        if (!closed && player != null && player.isOnline()) messages.sendWithoutPrefix(player, "team.chat.mode-reset");
    }

    public void command(Player player, Channel channel, String[] args) {
        if (closed || !plugin.getConfig().getBoolean("teams.enabled", true)) {
            selected.remove(player.getUniqueId()); messages.send(player, "module-disabled"); return;
        }
        UUID id = player.getUniqueId();
        Team team = teams.byPlayer(id);
        if (team == null) { selected.remove(id); messages.send(player, "team.no-team"); return; }
        Selection previous = selected.get(id);
        if (previous != null && !previous.team().equals(team.id())) { selected.remove(id, previous); previous = null; }
        String action = args.length == 1 ? "toggle" : args.length == 2 ? args[1].toLowerCase(Locale.ROOT) : "";
        if (Set.of("toggle", "on", "off").contains(action)) {
            boolean on = action.equals("on") || action.equals("toggle") && (previous == null || previous.channel() != channel);
            if (on) selected.put(id, new Selection(team.id(), channel));
            else if (previous != null && previous.channel() == channel) selected.remove(id, previous);
            messages.sendWithoutPrefix(player, "team.chat." + (channel == Channel.TEAM ? "team-" : "ally-") + (on ? "on" : "off"));
        } else {
            deliver(player, new Selection(team.id(), channel), String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLegacyChat(AsyncPlayerChatEvent event) {
        if (event.isCancelled() || closed) return;
        Selection selection = selected.get(event.getPlayer().getUniqueId());
        if (selection == null) return;
        privateEvents.put(event, true); event.setCancelled(true); event.getRecipients().clear();
        route(event.getPlayer(), selection, event.getMessage());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPaperChat(AsyncChatEvent event) {
        if (event.isCancelled() || closed) return;
        Selection selection = selected.get(event.getPlayer().getUniqueId());
        if (selection == null) return;
        privateEvents.put(event, true); event.setCancelled(true); event.viewers().clear();
        route(event.getPlayer(), selection, PlainTextComponentSerializer.plainText().serialize(event.originalMessage()));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void keepLegacyPrivate(AsyncPlayerChatEvent event) {
        if (privateEvents.containsKey(event)) { event.setCancelled(true); event.getRecipients().clear(); }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void keepPaperPrivate(AsyncChatEvent event) {
        if (privateEvents.containsKey(event)) { event.setCancelled(true); event.viewers().clear(); }
    }

    private void route(Player player, Selection selection, String text) {
        Runnable delivery = () -> {
            if (closed || !plugin.isEnabled() || !player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player
                    || selected.get(player.getUniqueId()) != selection) return;
            deliver(player, selection, text);
        };
        if (Bukkit.isPrimaryThread()) delivery.run();
        else try { Bukkit.getScheduler().runTask(plugin, delivery); }
        catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { /* Shutdown: keep the captured message private. */ }
    }

    private void deliver(Player sender, Selection selection, String text) {
        if (closed || !plugin.getConfig().getBoolean("teams.enabled", true)) {
            selected.remove(sender.getUniqueId(), selection); messages.send(sender, "module-disabled"); return;
        }
        Team team = teams.byPlayer(sender.getUniqueId());
        if (team == null || !team.id().equals(selection.team())) {
            selected.remove(sender.getUniqueId(), selection);
            messages.send(sender, "team.chat.team-changed"); return;
        }
        if (text == null || text.isBlank()) return;
        if (text.length() > 256) { messages.sendWithoutPrefix(sender, "team.chat.too-long"); return; }
        if (plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core && core.getChatFilter() != null)
            text = core.getChatFilter().filter(text);
        Set<UUID> recipients = new LinkedHashSet<>();
        addMembers(team, recipients);
        if (selection.channel() == Channel.ALLIES) for (Team ally : teams.alliances().allies(team)) addMembers(ally, recipients);
        Component body = Component.text(text);
        Component prefix = LegacyComponentSerializer.legacyAmpersand().deserialize(TeamFormatting.withDefaultGold(team.prefix())).colorIfAbsent(NamedTextColor.GOLD);
        String key = selection.channel() == Channel.TEAM ? "team.chat.format" : "team.chat.ally-format";
        Component teamView = messages.componentWithoutPrefix(key, Map.of("player", Component.text("<" + sender.getName() + ">", NamedTextColor.GREEN),
            "message", body, "prefix", prefix));
        Component allyView = selection.channel() == Channel.ALLIES
            ? messages.componentWithoutPrefix(key, Map.of("player", Component.text("<" + sender.getName() + ">", NamedTextColor.AQUA), "message", body, "prefix", prefix))
            : teamView;
        for (UUID recipient : recipients) {
            Player online = Bukkit.getPlayer(recipient);
            if (online == null || !online.isOnline()) continue;
            Team viewerTeam = teams.byPlayer(recipient);
            online.sendMessage(viewerTeam != null && viewerTeam.id().equals(team.id()) ? teamView : allyView);
            if (!recipient.equals(sender.getUniqueId())) {
                boolean ownChannel = selection.channel() == Channel.TEAM;
                online.playSound(online.getLocation(), ownChannel ? "minecraft:entity.experience_orb.pickup" : "minecraft:block.note_block.pling",
                    SoundCategory.PLAYERS, 0.45f, ownChannel ? 1.2f : 1.4f);
            }
        }
    }

    private void addMembers(Team team, Set<UUID> recipients) {
        for (UUID id : team.members().keySet()) {
            Team current = teams.byPlayer(id);
            if (current != null && current.id().equals(team.id())) recipients.add(id);
        }
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) { selected.remove(event.getPlayer().getUniqueId()); }
    @EventHandler public void onJoin(PlayerJoinEvent event) { selected.remove(event.getPlayer().getUniqueId()); }

    @Override public void close() { closed = true; selected.clear(); }
}
