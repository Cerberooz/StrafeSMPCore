package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;

/** Shared user/admin command presentation. All mutation checks remain in the service. */
final class TeamAllianceCommands {
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Messages messages;
    private final BattleService battles;

    TeamAllianceCommands(JavaPlugin plugin, TeamService teams, Messages messages, BattleService battles) {
        this.plugin = plugin; this.teams = teams; this.messages = messages; this.battles = battles;
    }

    Team resolve(String selector) {
        boolean playerOnly = selector.regionMatches(true, 0, "player:", 0, 7);
        boolean teamOnly = selector.regionMatches(true, 0, "team:", 0, 5);
        if (playerOnly) selector = selector.substring(7);
        else if (teamOnly) selector = selector.substring(5);
        Team team = playerOnly ? null : teams.find(selector);
        if (team != null) return team;
        if (teamOnly) return null;
        Player online = Bukkit.getPlayerExact(selector);
        UUID id = online != null ? online.getUniqueId() : teams.knownPlayerId(selector);
        return id == null ? null : teams.byPlayer(id);
    }

    void player(Player player, Team own, String action, String[] args) {
        if (own == null) { messages.send(player, "team.no-team"); return; }
        if (!own.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
        if (args.length < 2) { messages.send(player, "team.ally-usage"); return; }
        String operation = action.equals("neutral") ? "neutral" : "request";
        int start = 1;
        if (!action.equals("neutral") && args.length >= 3 && Set.of("accept", "decline").contains(args[1].toLowerCase(Locale.ROOT))) {
            operation = args[1].toLowerCase(Locale.ROOT); start = 2;
        }
        Team target = resolve(String.join(" ", Arrays.copyOfRange(args, start, args.length)));
        if (target == null) { messages.send(player, "team.not-found"); return; }
        if (!idle(player, own, target)) return;
        try {
            switch (operation) {
                case "neutral" -> change(player, own, target, false, player.getUniqueId());
                case "accept" -> change(player, own, target, true, player.getUniqueId());
                case "decline" -> {
                    teams.alliances().decline(own, target);
                    messages.send(player, "team.ally-declined", Map.of("team", target.name()));
                    notifyLeaders(target, "team.ally-declined", Map.of("team", own.name()));
                }
                default -> {
                    if (teams.alliances().hasIncoming(own, target)) { change(player, own, target, true, player.getUniqueId()); return; }
                    teams.alliances().request(own, target);
                    messages.send(player, "team.ally-request-sent", Map.of("team", target.name()));
                    Component accept = Component.text("[Accept]", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.runCommand("/team ally accept " + own.id()))
                        .hoverEvent(HoverEvent.showText(Component.text("Click to accept alliance")));
                    Component decline = Component.text("[Decline]", NamedTextColor.RED)
                        .clickEvent(ClickEvent.runCommand("/team ally decline " + own.id()))
                        .hoverEvent(HoverEvent.showText(Component.text("Click to decline alliance")));
                    notifyLeaders(target, "team.ally-request-received", Map.of("team", prefix(own), "accept", accept, "decline", decline));
                }
            }
        } catch (IllegalArgumentException error) { error(player, error); }
    }

    void admin(CommandSender sender, Team source, String action, String[] args) {
        if (args.length < 3) { messages.send(sender, "team.ally-admin-usage"); return; }
        Team target = resolve(String.join(" ", Arrays.copyOfRange(args, 2, args.length)));
        if (target == null) { messages.send(sender, "team.not-found"); return; }
        if (idle(sender, source, target)) change(sender, source, target, action.equals("ally"), null);
    }

    void join(CommandSender sender, Team team) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        if (teams.byPlayer(player.getUniqueId()) != null) { messages.send(player, "team.already-in-team"); return; }
        if (battles != null && !battles.canChangeTeamMember(team, player.getUniqueId())) {
            messages.send(player, "battle.roster-locked"); return;
        }
        teams.forceJoin(player.getUniqueId(), team).whenComplete((joined, error) -> main(() -> {
            if (error != null) {
                messages.send(player, root(error).equals("already") ? "team.already-in-team" : "team.command-error");
                return;
            }
            if (battles != null) battles.onTeamMembershipChanged(player.getUniqueId());
            messages.send(player, "team.admin-joined", Map.of("team", joined.name()));
            for (UUID member : joined.members().keySet()) {
                Player online = Bukkit.getPlayer(member);
                if (online != null && !member.equals(player.getUniqueId())) messages.send(online, "team.member-joined", Map.of("player", player.getName()));
            }
        }));
    }

    void info(CommandSender sender, Team team) {
        List<Team> allies = teams.alliances().allies(team);
        messages.sendWithoutPrefix(sender, "team.info-allies", Map.of("count", allies.size()));
        for (Team ally : allies) messages.sendWithoutPrefix(sender, "team.info-ally", Map.of("prefix", prefix(ally)));
    }

    private Component prefix(Team team) {
        return Component.text("[", NamedTextColor.AQUA)
            .append(LegacyComponentSerializer.legacySection().deserialize(Messages.color(team.prefix())))
            .append(Component.text("]", NamedTextColor.AQUA))
            .clickEvent(ClickEvent.runCommand("/team info team:" + team.id()))
            .hoverEvent(HoverEvent.showText(Component.text("Click to view team info")));
    }

    private boolean idle(CommandSender sender, Team a, Team b) {
        if (battles != null && (!battles.canChangeRoster(a) || !battles.canChangeRoster(b))) {
            messages.send(sender, "battle.roster-locked"); return false;
        }
        return true;
    }

    private void change(CommandSender sender, Team a, Team b, boolean add, UUID actor) {
        teams.alliances().change(a, b, add, actor).whenComplete((ignored, error) -> main(() -> {
            if (error != null) { error(sender, error); return; }
            String key = add ? "team.ally-created" : "team.ally-removed";
            notifyMembers(a, key, Map.of("team", prefix(b)));
            notifyMembers(b, key, Map.of("team", prefix(a)));
            if (!(sender instanceof Player player) || a.role(player.getUniqueId()) == null && b.role(player.getUniqueId()) == null)
                messages.send(sender, key, Map.of("team", a.name() + " / " + b.name()));
            if (sender instanceof Player player) menuRefresh.accept(player);
        }));
    }

    private void notifyLeaders(Team team, String key, Map<String, ?> values) {
        for (UUID member : team.members().keySet()) if (team.hasPermission(member)) {
            Player player = Bukkit.getPlayer(member); if (player != null) messages.send(player, key, values);
        }
    }
    private java.util.function.Consumer<Player> menuRefresh = ignored -> {};
    public void setMenuRefresh(java.util.function.Consumer<Player> refresh) { menuRefresh = java.util.Objects.requireNonNull(refresh); }
    private void notifyMembers(Team team, String key, Map<String, ?> values) {
        for (UUID member : team.members().keySet()) { Player player = Bukkit.getPlayer(member); if (player != null) messages.send(player, key, values); }
    }
    private void error(CommandSender sender, Throwable error) {
        String key = switch (root(error)) {
            case "self-ally" -> "team.ally-self";
            case "already-allied" -> "team.ally-already";
            case "not-allied" -> "team.ally-not-allied";
            case "ally-limit" -> "team.ally-limit";
            case "request-exists" -> "team.ally-request-exists";
            case "request-limit" -> "team.ally-request-limit";
            case "request-expired" -> "team.ally-request-expired";
            case "change-pending" -> "battle.roster-locked";
            case "permission" -> "team.manager-required";
            default -> "team.command-error";
        };
        messages.send(sender, key, Map.of("limit", teams.alliances().limit()));
    }
    private static String root(Throwable error) { while (error.getCause() != null) error = error.getCause(); return Objects.toString(error.getMessage(), ""); }
    private void main(Runnable task) {
        if (!plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) task.run();
        else try { Bukkit.getScheduler().runTask(plugin, task); }
        catch (RuntimeException ignored) { }
    }
}
