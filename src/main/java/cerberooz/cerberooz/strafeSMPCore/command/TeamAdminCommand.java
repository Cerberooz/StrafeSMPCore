package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamFormatting;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;

public final class TeamAdminCommand implements CommandExecutor {
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Messages messages;
    private final BattleService battles;

    public TeamAdminCommand(JavaPlugin plugin, TeamService teams, Messages messages) {
        this.plugin = plugin; this.teams = teams; this.messages = messages;
        this.battles = plugin instanceof StrafeSMPCore core ? core.getBattles() : null;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
        if (args.length == 0) { sender.sendMessage(Messages.color("&c/teama <info|echest|disband|points|prefix|name|pvp|sethome|delhome|home|setwarp|delwarp|warp|invite|promote|demote|kick> <team> [value]")); return true; }
        String action = args[0].toLowerCase(Locale.ROOT);
        int teamIndex = 1;
        if (args.length <= teamIndex) { sender.sendMessage(Messages.color("&cUsage: /teama " + action + " <team> [value]")); return true; }
        Team team = teams.find(args[teamIndex]);
        if (team == null) { messages.send(sender, "team.not-found"); return true; }
        switch (action) {
            case "info" -> info(sender, team);
            case "echest" -> echest(sender, team);
            case "disband" -> { if (rosterLocked(sender, team)) return true; teams.disband(team).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aDisbanded " + team.name() + "." : "&cCould not disband that team.")))); }
            case "points" -> points(sender, team, args);
            case "prefix" -> prefix(sender, team, args);
            case "name" -> name(sender, team, args);
            case "pvp" -> pvp(sender, team, args);
            case "sethome" -> setHome(sender, team);
            case "delhome" -> teams.clearHome(team).whenComplete((v, e) -> main(() -> messages.send(sender, e == null ? "team.home-deleted" : "team.not-found")));
            case "home" -> teleport(sender, team.home());
            case "setwarp" -> setWarp(sender, team, args);
            case "delwarp" -> deleteWarp(sender, team, args);
            case "warp" -> warp(sender, team, args);
            case "invite" -> invite(sender, team, args);
            case "promote", "demote", "kick" -> member(sender, team, action, args);
            default -> sender.sendMessage(Messages.color("&cUnknown admin action."));
        }
        return true;
    }

    private void points(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama points <team> <amount>")); return; }
        try {
            int points = Integer.parseInt(args[2]);
            if (points < 0) throw new NumberFormatException();
            teams.setPoints(team, points).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aSet " + team.name() + " to " + points + " points." : "&cCould not update points."))));
        } catch (NumberFormatException exception) { sender.sendMessage(Messages.color("&cPoints must be a non-negative integer.")); }
    }

    private void prefix(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama prefix <team> <prefix>")); return; }
        String value;
        try { value = TeamFormatting.prefix(args[2], plugin.getConfig().getInt("teams.team-prefix-length", 4)); }
        catch (IllegalArgumentException error) { sender.sendMessage(Messages.color("&cThat prefix is invalid.")); return; }
        teams.setPrefix(team, value).whenComplete((v, e) -> main(() -> messages.send(sender,
            e == null ? "team.admin-prefix-updated" : rootMessage(e).contains("blacklisted-prefix") ? "team.prefix-blacklisted"
                : rootMessage(e).contains("prefix-exists") ? "team.prefix-exists" : "team.prefix-update-failed")));
    }

    private void name(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama name <team> <new name>")); return; }
        String value = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
        teams.setName(team, value).whenComplete((v, e) -> main(() -> {
            if (e == null) messages.send(sender, "team.name-updated", Map.of("team", team.name()));
            else if (rootMessage(e).contains("blacklisted-name")) messages.send(sender, "team.name-blacklisted");
            else if (rootMessage(e).contains("exists")) messages.send(sender, "team.exists");
            else messages.send(sender, "team.invalid-name", Map.of("length", plugin.getConfig().getInt("teams.team-name-length", 32)));
        }));
    }

    private void pvp(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama pvp <team> <on|off>")); return; }
        boolean enabled = args[2].equalsIgnoreCase("on");
        if (!enabled && !args[2].equalsIgnoreCase("off")) { sender.sendMessage(Messages.color("&cUse on or off.")); return; }
        teams.setFriendlyFire(team, enabled).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aFriendly fire: " + enabled : "&cCould not update friendly fire."))));
    }

    private void setHome(CommandSender sender, Team team) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        teams.setHome(team, player.getLocation()).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aSet the team home." : "&cCould not save home."))));
    }

    private void setWarp(CommandSender sender, Team team, String[] args) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama setwarp <team> <name>")); return; }
        teams.setWarp(team, args[2], player.getLocation()).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aSet team warp." : "&cCould not save warp."))));
    }

    private void deleteWarp(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama delwarp <team> <name>")); return; }
        teams.deleteWarp(team, args[2]).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aDeleted team warp." : "&cCould not delete warp."))));
    }

    private void warp(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama warp <team> <name>")); return; }
        teleport(sender, team.warps().get(args[2].toLowerCase(Locale.ROOT)));
    }

    private void teleport(CommandSender sender, Location location) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        if (location == null || location.getWorld() == null) { sender.sendMessage(Messages.color("&cThat location is not set or its world is unavailable.")); return; }
        player.teleport(location);
    }

    private void invite(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama invite <team> <player>")); return; }
        if (rosterLocked(sender, team)) return;
        OfflinePlayer target = Bukkit.getPlayerExact(args[2]);
        if (target == null) { OfflinePlayer candidate = Bukkit.getOfflinePlayer(args[2]); if (candidate.hasPlayedBefore()) target = candidate; }
        if (target == null) { messages.send(sender, "team.player-not-found"); return; }
        try {
            teams.invite(team, target.getUniqueId());
            messages.send(sender, "team.invite-sent", Map.of("player", Optional.ofNullable(target.getName()).orElse(args[2])));
            if (target.getPlayer() != null) messages.send(target.getPlayer(), "team.invite-received", Map.of("player", sender.getName(), "team", team.name()));
        } catch (IllegalArgumentException error) { sender.sendMessage(Messages.color(error.getMessage().equals("full") ? "&cThat team is full." : "&cThat player is already in a team.")); }
    }

    private void member(CommandSender sender, Team team, String action, String[] args) {
        if (args.length < 3) { sender.sendMessage(Messages.color("&cUsage: /teama " + action + " <team> <player>")); return; }
        if (rosterLocked(sender, team)) return;
        OfflinePlayer target = Bukkit.getPlayerExact(args[2]);
        if (target == null) { OfflinePlayer candidate = Bukkit.getOfflinePlayer(args[2]); if (candidate.hasPlayedBefore()) target = candidate; }
        if (target == null || team.role(target.getUniqueId()) == null) { messages.send(sender, "team.player-not-found"); return; }
        if (target.getUniqueId().equals(team.owner())) { sender.sendMessage(Messages.color("&cUse /teama disband to remove the owner team.")); return; }
        if (action.equals("kick")) {
            teams.leave(target.getUniqueId()).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aRemoved player from team." : "&cCould not remove player."))));
        } else {
            Team.Role newRole = action.equals("promote") ? Team.Role.MANAGER : Team.Role.MEMBER;
            if (action.equals("promote") && team.role(target.getUniqueId()) != Team.Role.MEMBER || action.equals("demote") && team.role(target.getUniqueId()) != Team.Role.MANAGER) { sender.sendMessage(Messages.color("&cThat player's role cannot be changed that way.")); return; }
            teams.setRole(team, target.getUniqueId(), newRole).whenComplete((v, e) -> main(() -> sender.sendMessage(Messages.color(e == null ? "&aUpdated member role." : "&cCould not update role."))));
        }
    }

    private void echest(CommandSender sender, Team team) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        if (battles != null && battles.status(team) != BattleService.MatchStatus.IDLE) { messages.send(player, "team.echest-battle-locked"); return; }
        player.openInventory(teams.storageInventory(team, messages.text("team.echest-title", Map.of("team", team.name()))));
    }

    private void info(CommandSender sender, Team team) {
        sender.sendMessage(Messages.color("&8======== &b" + team.name() + " &8========"));
        sender.sendMessage(Messages.color("&7Prefix: &f[" + team.prefix() + "] &7Owner: &f" + Optional.ofNullable(Bukkit.getOfflinePlayer(team.owner()).getName()).orElse("Unknown")));
        sender.sendMessage(Messages.color("&7Points: &b" + team.points() + " &7Wins: &a" + team.wins() + " &7Losses: &c" + team.losses()));
        for (var entry : team.members().entrySet()) sender.sendMessage(Messages.color("&7- " + Optional.ofNullable(Bukkit.getOfflinePlayer(entry.getKey()).getName()).orElse(entry.getKey().toString().substring(0, 8)) + " &8(" + entry.getValue().name().toLowerCase(Locale.ROOT) + ")"));
        sender.sendMessage(Messages.color("&8================================"));
    }

    private void main(Runnable action) { if (Bukkit.isPrimaryThread()) action.run(); else Bukkit.getScheduler().runTask(plugin, action); }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) current = current.getCause();
        return Optional.ofNullable(current.getMessage()).orElse("");
    }

    private boolean rosterLocked(CommandSender sender, Team team) {
        if (battles != null && !battles.canChangeRoster(team)) { messages.send(sender, "battle.roster-locked"); return true; }
        return false;
    }
}
