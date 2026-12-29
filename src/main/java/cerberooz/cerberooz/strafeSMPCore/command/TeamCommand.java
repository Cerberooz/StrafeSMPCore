package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamFormatting;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.team.TeamChatService;
import cerberooz.cerberooz.strafeSMPCore.team.TeamMenus;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.stream.Collectors;

public final class TeamCommand implements CommandExecutor, TabCompleter, Listener {
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Messages messages;
    private final BattleService battles;
    private final TeamAllianceCommands alliances;
    private final TeamMenus menus;
    private final Map<UUID, Long> warpPasswordAttempts = new HashMap<>();
    private final Map<UUID, Long> teamCalls = new HashMap<>();
    private final Set<UUID> pendingStorageSaves = new HashSet<>();
    private final Map<UUID, org.bukkit.scheduler.BukkitTask> pendingTeamTeleports = new HashMap<>();
    private final Map<UUID, Location> teamTeleportOrigins = new HashMap<>();

    public TeamCommand(JavaPlugin plugin, TeamService teams, Messages messages) {
        this.plugin = plugin; this.teams = teams; this.messages = messages;
        this.battles = plugin instanceof StrafeSMPCore core ? core.getBattles() : null;
        this.alliances = new TeamAllianceCommands(plugin, teams, messages, battles);
        this.menus = new TeamMenus(plugin, teams, messages, battles,
            (player, arguments) -> onCommand(player, null, "team", arguments));
        this.alliances.setMenuRefresh(menus::refresh);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return true; }
        if (args.length == 0) { menus.open(player); return true; }
        if (args[0].equalsIgnoreCase("help")) { showHelp(player); return true; }
        String sub = args[0].toLowerCase(Locale.ROOT);
        Team team = teams.byPlayer(player.getUniqueId());
        switch (sub) {
            case "create" -> create(player, args);
            case "invite" -> invite(player, team, args);
            case "accept" -> accept(player, args);
            case "decline" -> decline(player, args);
            case "ally", "neutral" -> alliances.player(player, team, sub, args);
            case "chat", "allychat" -> {
                var chat = plugin instanceof StrafeSMPCore core ? core.getTeamChat() : null;
                if (chat == null) messages.send(player, "module-disabled");
                else chat.command(player, sub.equals("chat") ? TeamChatService.Channel.TEAM : TeamChatService.Channel.ALLIES, args);
            }
            case "leave" -> leave(player, team);
            case "kick" -> kick(player, team, args);
            case "disband" -> disband(player, team);
            case "promote" -> role(player, team, args, true);
            case "demote" -> role(player, team, args, false);
            case "prefix" -> prefix(player, team, args);
            case "name" -> name(player, team, args);
            case "pvp" -> pvp(player, team, args);
            case "sethome" -> setHome(player, team);
            case "delhome" -> delHome(player, team);
            case "home" -> home(player, team);
            case "setwarp" -> setWarp(player, team, args);
            case "delwarp" -> deleteWarp(player, team, args);
            case "warp" -> {
                if (args.length == 1) {
                    if (team == null) messages.send(player, "team.no-team");
                    else menus.warps(player, team, 0);
                    return true;
                }
                warp(player, team, args);
            }
            case "call" -> call(player, team);
            case "warps" -> {
                if (team == null) messages.send(player, "team.no-team");
                else menus.warps(player, team, 0);
                return true;
            }
            case "echest" -> echest(player, team);
            case "info" -> info(player, team, args);
            case "benefits" -> { if (team == null) messages.send(player,"team.no-team"); else menus.benefits(player,team); }
            case "battle", "battles" -> { if (battles == null) messages.send(player, "module-disabled"); else battles.command(player, team, Arrays.copyOfRange(args, 1, args.length)); }
            default -> showHelp(player);
        }
        menus.refresh(player);
        return true;
    }

    private void showHelp(Player player) {
        messages.send(player, "team.help");
        sendHelpSection(player, "team.help-section-team", "team.help-commands-team");
        sendHelpSection(player, "team.help-section-members", "team.help-commands-members");
        sendHelpSection(player, "team.help-section-allies", "team.help-commands-allies");
        sendHelpSection(player, "team.help-section-home", "team.help-commands-home");
        sendHelpSection(player, "team.help-section-battles", "team.help-commands-battles");
    }

    private void sendHelpSection(Player player, String headingKey, String commandsKey) {
        messages.sendWithoutPrefix(player, headingKey);
        for (String line : messages.list(commandsKey)) player.sendMessage(line);
    }

    private void create(Player player, String[] args) {
        if (args.length < 2) { messages.send(player, "team.usage-create"); return; }
        if (teams.byPlayer(player.getUniqueId()) != null) { messages.send(player, "team.already-in-team"); return; }
        if (battles != null && !battles.canChangeMembership(player.getUniqueId())) { messages.send(player, "battle.roster-locked"); return; }
        teams.create(player.getUniqueId(), String.join(" ", Arrays.copyOfRange(args, 1, args.length))).whenComplete((team, error) -> main(player, () -> {
            if (error != null) {
                String reason = rootMessage(error);
                if (reason.contains("exists")) messages.send(player, "team.exists");
                else if (reason.contains("no-prefix-available")) messages.send(player, "team.no-prefix-available");
                else if (reason.contains("blacklisted-prefix")) messages.send(player, "team.generated-prefix-blacklisted");
                else if (reason.contains("blacklisted-name")) messages.send(player, "team.name-blacklisted");
                else if (reason.equals("already")) messages.send(player, "team.already-in-team");
                else if (reason.equals("invalid-name")) messages.send(player, "team.invalid-name", Map.of("length", plugin.getConfig().getInt("teams.team-name-length", 32)));
                else messages.send(player, "team.command-error");
            } else {
                if (battles != null) battles.onTeamMembershipChanged(player.getUniqueId());
                messages.send(player, "team.created", Map.of("team", team.name()));
            }
        }));
    }

    private void invite(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (args.length < 2) { messages.send(player, "team.usage-invite"); return; }
        OfflinePlayer target = findPlayer(args[1]);
        if (target == null) { messages.send(player, "team.player-not-found"); return; }
        try {
            teams.invite(player.getUniqueId(), target.getUniqueId());
            messages.send(player, "team.invite-sent", Map.of("player", Optional.ofNullable(target.getName()).orElse(args[1])));
            Player online = target.getPlayer();
            if (online != null) messages.send(online, "team.invite-received-targeted", Map.of("player", player.getName(), "team", team.name(), "selector", TeamFormatting.plain(team.name())));
        } catch (IllegalArgumentException exception) { sendTeamError(player, exception.getMessage()); }
    }

    private Team selectInvitation(Player player, String[] args) {
        List<Team> pending = teams.invitedTeams(player.getUniqueId());
        if (pending.isEmpty()) { messages.send(player, "team.invite-expired"); return null; }
        if (args.length < 2) {
            if (pending.size() == 1) return pending.getFirst();
            messages.send(player, "team.invite-select", Map.of("action", args[0].toLowerCase(Locale.ROOT), "teams",
                    pending.stream().map(team -> TeamFormatting.plain(team.name())).collect(Collectors.joining(", "))));
            return null;
        }
        Team selected = alliances.resolve(String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim());
        if (selected == null || !pending.contains(selected)) { messages.send(player, "team.invite-expired"); return null; }
        return selected;
    }

    private void accept(Player player, String[] args) {
        if (battles != null && !battles.canChangeMembership(player.getUniqueId())) { messages.send(player, "battle.roster-locked"); return; }
        Team targetTeam = selectInvitation(player, args);
        if (targetTeam == null) return;
        if (battles != null && !battles.canChangeTeamMember(targetTeam, player.getUniqueId())) { messages.send(player, "battle.roster-locked"); return; }
        teams.accept(player.getUniqueId(), targetTeam.id()).whenComplete((team, error) -> main(player, () -> {
            if (error != null) sendTeamError(player, rootMessage(error));
            else {
                if (battles != null) battles.onTeamMembershipChanged(player.getUniqueId());
                messages.send(player, "team.joined", Map.of("team", team.name()));
                notifyMembers(team, player.getName());
            }
        }));
    }

    private void decline(Player player, String[] args) {
        Team target = selectInvitation(player, args);
        if (target == null) return;
        try {
            teams.decline(player.getUniqueId(), target.id());
            messages.send(player, "team.invite-declined-targeted", Map.of("team", target.name()));
        } catch (IllegalArgumentException error) { sendTeamError(player, error.getMessage()); }
    }

    private void kick(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.owner().equals(player.getUniqueId())) { messages.send(player, "team.owner-required"); return; }
        if (args.length < 2) { messages.send(player, "team.usage-kick"); return; }
        OfflinePlayer target = findPlayer(args[1]);
        if (target == null || team.role(target.getUniqueId()) == null) { messages.send(player, "team.player-not-found"); return; }
        if (battles != null && !battles.canChangeTeamMember(team, target.getUniqueId())) { messages.send(player, "battle.roster-locked"); return; }
        if (target.getUniqueId().equals(player.getUniqueId())) { messages.send(player, "team.role-self"); return; }
        String targetName = Optional.ofNullable(target.getName()).orElse(args[1]);
        teams.kick(player.getUniqueId(), target.getUniqueId()).whenComplete((unused, error) -> main(player, () -> {
            if (error != null) messages.send(player, rootMessage(error).contains("permission") ? "team.owner-required" : "team.kick-failed");
            else {
                if (battles != null) battles.onTeamMemberLeft(team, target.getUniqueId());
                messages.send(player, "team.kicked", Map.of("player", targetName));
                if (target.getPlayer() != null) messages.send(target.getPlayer(), "team.kicked-by-owner", Map.of("team", team.name()));
            }
        }));
    }

    private void leave(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (battles != null && !battles.canLeaveTeam(player.getUniqueId())) { messages.send(player, "battle.team-leave-locked"); return; }
        String departingName = player.getName();
        teams.leave(player.getUniqueId()).whenComplete((outcome, error) -> main(player, () -> {
            if (error != null) { messages.send(player, "team.leave-failed"); return; }
            for (UUID member : team.members().keySet()) {
                if (member.equals(player.getUniqueId())) continue;
                Player recipient = Bukkit.getPlayer(member);
                if (recipient != null) messages.send(recipient, "team.member-left", Map.of("player", departingName));
            }
            if (battles != null) battles.onTeamMemberLeft(team, player.getUniqueId());
            if (outcome.teamDeleted()) messages.send(player, "team.disbanded");
            else {
                messages.send(player, "team.left");
                if (outcome.ownershipTransferred() && outcome.ownerId() != null) {
                    UUID ownerId = outcome.ownerId();
                    String successor = Optional.ofNullable(Bukkit.getOfflinePlayer(ownerId).getName())
                        .orElse(ownerId.toString().substring(0, 8));
                    messages.send(player, "team.ownership-transferred", Map.of("player", successor));
                }
            }
        }));
    }

    private void disband(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.owner().equals(player.getUniqueId())) { messages.send(player, "team.owner-required"); return; }
        if (battles != null && !battles.canChangeRoster(team)) { messages.send(player, "battle.roster-locked"); return; }
        teams.disband(team).whenComplete((unused, error) -> main(player, () -> {
            if (error == null && battles != null) battles.onTeamStructureChanged(team);
            messages.send(player, error == null ? "team.disband-done" : "team.disband-failed");
        }));
    }

    private void role(Player player, Team team, String[] args, boolean promote) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.owner().equals(player.getUniqueId())) { messages.send(player, "team.owner-required"); return; }
        if (args.length < 2) { messages.send(player, promote ? "team.usage-promote" : "team.usage-demote"); return; }
        OfflinePlayer target = findPlayer(args[1]);
        if (target == null || team.role(target.getUniqueId()) == null) { messages.send(player, "team.player-not-found"); return; }
        if (target.getUniqueId().equals(player.getUniqueId())) { messages.send(player, "team.role-self"); return; }
        Team.Role currentRole = team.role(target.getUniqueId());
        if (promote && currentRole != Team.Role.MEMBER && currentRole != Team.Role.MANAGER || !promote && currentRole != Team.Role.MANAGER) { messages.send(player, "team.role-invalid"); return; }
        Team.Role role = promote ? (currentRole == Team.Role.MANAGER ? Team.Role.OWNER : Team.Role.MANAGER) : Team.Role.MEMBER;
        teams.setRole(player.getUniqueId(), team, target.getUniqueId(), role).whenComplete((unused, error) -> main(player, () -> {
            if (error != null) messages.send(player, "team.role-update-failed");
            else messages.send(player, role == Team.Role.OWNER ? "team.promoted-owner" : promote ? "team.promoted" : "team.demoted", Map.of("player", Optional.ofNullable(target.getName()).orElse(args[1])));
        }));
    }

    private void prefix(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.owner().equals(player.getUniqueId())) { messages.send(player, "team.owner-required"); return; }
        if (args.length < 2) { messages.send(player, "team.usage-prefix"); return; }
        int length = plugin.getConfig().getInt("teams.team-prefix-length", 4);
        String prefix;
        try { prefix = TeamFormatting.prefix(args[1], length); }
        catch (IllegalArgumentException error) { messages.send(player, "team.usage-bad-prefix", Map.of("length", length)); return; }
        teams.setPrefix(team, prefix).whenComplete((unused, error) -> main(player, () -> {
            if (error != null) {
                String reason = rootMessage(error);
                messages.send(player, reason.contains("blacklisted-prefix") ? "team.prefix-blacklisted"
                    : reason.contains("prefix-exists") ? "team.prefix-exists" : "team.prefix-update-failed");
            }
            else messages.send(player, "team.prefix-updated", Map.of("prefix", prefix));
        }));
    }

    private void name(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.owner().equals(player.getUniqueId())) { messages.send(player, "team.owner-required"); return; }
        if (args.length < 2) { messages.send(player, "team.usage-name"); return; }
        String name = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        teams.setName(team, name).whenComplete((unused, error) -> main(player, () -> {
            if (error == null) messages.send(player, "team.name-updated", Map.of("team", team.name()));
            else if (rootMessage(error).contains("exists")) messages.send(player, "team.exists");
            else if (rootMessage(error).contains("blacklisted-name")) messages.send(player, "team.name-blacklisted");
            else if (rootMessage(error).equals("invalid-name")) messages.send(player, "team.invalid-name", Map.of("length", plugin.getConfig().getInt("teams.team-name-length", 32)));
            else messages.send(player, "team.name-update-failed");
        }));
    }

    private void pvp(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
        boolean enabled = args.length > 1 ? args[1].equalsIgnoreCase("on") : !team.friendlyFire();
        if (args.length > 1 && !args[1].equalsIgnoreCase("on") && !args[1].equalsIgnoreCase("off")) { messages.send(player, "team.usage-pvp"); return; }
        teams.setFriendlyFire(team, enabled).whenComplete((unused, error) -> main(player, () -> {
            if (error != null) messages.send(player, "team.pvp-update-failed");
            else messages.send(player, "team.pvp-updated", Map.of("state", enabled ? "&aon" : "&coff"));
        }));
    }

    private void setHome(Player player, Team team) {
        if (!canManage(player, team)) return;
        teams.setHome(team, player.getLocation()).whenComplete((unused, error) -> main(player, () -> { if (error == null) messages.send(player, "team.home-set"); else messages.send(player, "team.home-save-failed"); }));
    }

    private void delHome(Player player, Team team) {
        if (!canManage(player, team)) return;
        teams.clearHome(team).whenComplete((unused, error) -> main(player, () -> { if (error == null) messages.send(player, "team.home-deleted"); else messages.send(player, "team.home-delete-failed"); }));
    }

    private void home(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        Location location = team.home();
        if (location == null || location.getWorld() == null) { messages.send(player, "team.home-missing"); return; }
        scheduleTeamTeleport(player, team, null);
    }

    private void setWarp(Player player, Team team, String[] args) {
        if (!canManage(player, team)) return;
        if (args.length < 2 || args.length > 3) { messages.send(player, "team.usage-setwarp"); return; }
        String name = args[1].toLowerCase(Locale.ROOT);
        if (!name.matches("[a-z0-9_-]{1,32}")) { messages.send(player, "team.usage-bad-warp"); return; }
        String password = args.length == 3 ? args[2] : null;
        if (password != null && password.length() > 64) { messages.send(player, "team.warp-password-length"); return; }
        teams.setWarp(team, name, player.getLocation(), password).whenComplete((unused, error) -> main(player, () -> {
            if (error == null) messages.send(player, "team.warp-set", Map.of("warp", name));
            else if (rootMessage(error).equals("warp-exists")) messages.send(player, "team.warp-exists", Map.of("warp", name));
            else if (rootMessage(error).equals("warp-limit")) messages.send(player, "team.warp-limit", Map.of("limit", String.valueOf(teams.warpCap(team))));
            else messages.send(player, "team.warp-save-failed");
        }));
    }

    private void deleteWarp(Player player, Team team, String[] args) {
        if (!canManage(player, team)) return;
        if (args.length < 2) { messages.send(player, "team.usage-delwarp"); return; }
        teams.deleteWarp(team, args[1]).whenComplete((unused, error) -> main(player, () -> {
            if (error == null) messages.send(player, "team.warp-deleted", Map.of("warp", args[1]));
            else if (rootMessage(error).equals("warp-missing")) messages.send(player, "team.warp-missing");
            else messages.send(player, "team.warp-delete-failed");
        }));
    }

    private void warp(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (args.length < 2) { TeamWarpList.show(player, team, messages, false); return; }
        Location location = team.warps().get(args[1].toLowerCase(Locale.ROOT));
        if (location == null || location.getWorld() == null) { messages.send(player, "team.warp-missing"); return; }
        if (args.length > 3) { messages.send(player, "team.usage-warp"); return; }
        String name = args[1].toLowerCase(Locale.ROOT);
        String hash = team.warpPassword(name);
        if (hash.isEmpty() || canBypassWarpPassword(player, team)) { scheduleTeamTeleport(player, team, name); return; }
        if (args.length < 3) { messages.send(player, "team.warp-password-required", Map.of("warp", name)); return; }
        long now = System.currentTimeMillis();
        if (now < warpPasswordAttempts.getOrDefault(player.getUniqueId(), 0L)) {
            messages.send(player, "team.warp-password-wait"); return;
        }
        warpPasswordAttempts.put(player.getUniqueId(), now + 2000);
        teams.checkWarpPassword(hash, args[2]).whenComplete((accepted, error) -> main(player, () -> {
            if (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player
                    || teams.byPlayer(player.getUniqueId()) != team || !team.warpPassword(name).equals(hash)
                    || !team.warps().containsKey(name)) return;
            if (error != null) messages.send(player, "team.warp-password-unavailable");
            else if (!Boolean.TRUE.equals(accepted)) messages.send(player, "team.warp-password-wrong");
            else scheduleTeamTeleport(player, team, name, hash);
        }));
    }

    static boolean canBypassWarpPassword(Player player, Team team) {
        return player.isOp() || player.hasPermission("strafesmpcore.admin") || team.hasPermission(player.getUniqueId());
    }

    private void call(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        long now = System.currentTimeMillis();
        long cooldownEndsAt = teamCalls.getOrDefault(player.getUniqueId(), 0L);
        if (now < cooldownEndsAt) {
            long secondsRemaining = Math.max(1L, (cooldownEndsAt - now + 999L) / 1000L);
            messages.send(player, "team.call-cooldown", Map.of("seconds", secondsRemaining)); return;
        }
        int cooldown = Math.clamp(plugin.getConfig().getInt("teams.call-cooldown-seconds", 10), 0, 300);
        teamCalls.put(player.getUniqueId(), now + cooldown * 1000L);
        Location at = player.getLocation();
        String worldName = at.getWorld().getName();
        if (plugin instanceof StrafeSMPCore core && core.getRegionFlags() != null) {
            String alias = core.getRegionFlags().locationAlias(at);
            if (alias != null) worldName = alias;
        }
        Map<String, Object> values = Map.of("player", player.getName(), "x", at.getBlockX(), "y", at.getBlockY(),
                "z", at.getBlockZ(), "world", worldName);
        var message = messages.componentWithoutPrefix("team.call-message", values);
        for (UUID id : team.members().keySet()) {
            Player member = Bukkit.getPlayer(id);
            if (member != null) member.sendMessage(message);
        }
    }

    private void scheduleTeamTeleport(Player player, Team team, String warp) {
        scheduleTeamTeleport(player, team, warp, null);
    }

    private void scheduleTeamTeleport(Player player, Team team, String warp, String verifiedHash) {
        UUID id = player.getUniqueId();
        if (pendingTeamTeleports.containsKey(id)) { messages.send(player, "team.teleport-pending"); return; }
        int seconds = Math.max(0, Math.min(3600, plugin.getConfig().getInt("teams.team-teleport-waiting-time", 5)));
        Runnable teleport = () -> {
            cancelTeamTeleport(id);
            if (!player.isOnline() || player.isDead()) return;
            Team current = teams.byPlayer(id);
            if (current == null || !current.id().equals(team.id())) { messages.send(player, "team.teleport-cancelled"); return; }
            if (warp != null && !current.warpPassword(warp).isEmpty() && !canBypassWarpPassword(player, current)
                    && !current.warpPassword(warp).equals(verifiedHash)) {
                messages.send(player, "team.warp-password-required", Map.of("warp", warp)); return;
            }
            Location destination = warp == null ? current.home() : current.warps().get(warp);
            if (destination == null || destination.getWorld() == null) {
                messages.send(player, warp == null ? "team.home-missing" : "team.warp-missing"); return;
            }
            if (player.teleport(destination)) {
                player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, 0.8f, 1.0f);
            } else messages.send(player, "team.teleport-cancelled");
        };
        if (seconds == 0) { teleport.run(); return; }
        String destinationName = warp == null ? "team home" : warp;
        player.sendTitle(messages.text("team.teleport-title", Map.of("destination", destinationName)),
            messages.raw("team.teleport-subtitle"), 0, seconds * 20 + 10, 0);
        teamTeleportOrigins.put(id, player.getLocation().clone());
        int totalTicks = seconds * 20;
        int[] elapsed = {0};
        pendingTeamTeleports.put(id, Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (!player.isOnline() || player.isDead()) { cancelTeamTeleport(id); return; }
            Location origin = teamTeleportOrigins.get(id);
            if (origin == null || !origin.getWorld().equals(player.getWorld())
                || origin.distanceSquared(player.getLocation()) > 0.01) {
                cancelTeamTeleport(id); messages.send(player, "team.teleport-moved"); return;
            }
            int filled = Math.min(20, elapsed[0] * 20 / totalTicks);
            player.sendActionBar(net.kyori.adventure.text.Component.text("[", net.kyori.adventure.text.format.NamedTextColor.WHITE)
                .append(net.kyori.adventure.text.Component.text("=".repeat(filled), net.kyori.adventure.text.format.TextColor.color(0x00CBFB)))
                .append(net.kyori.adventure.text.Component.text("-".repeat(20 - filled), net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY))
                .append(net.kyori.adventure.text.Component.text("]  ", net.kyori.adventure.text.format.NamedTextColor.WHITE))
                .append(net.kyori.adventure.text.Component.text((Math.max(0, totalTicks - elapsed[0]) + 19) / 20 + "s",
                    net.kyori.adventure.text.format.TextColor.color(0x00CBFB))));
            if (elapsed[0] >= totalTicks) { teleport.run(); return; }
            if (elapsed[0] % 20 == 0)
                player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_NOTE_BLOCK_PLING, 0.5f,
                    1.0f + 0.5f * elapsed[0] / totalTicks);
            elapsed[0] += 2;
        }, 0L, 2L));
    }

    private void cancelTeamTeleport(UUID id) {
        org.bukkit.scheduler.BukkitTask task = pendingTeamTeleports.remove(id);
        if (task != null) task.cancel();
        if (teamTeleportOrigins.remove(id) != null) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) { player.resetTitle(); player.sendActionBar(net.kyori.adventure.text.Component.empty()); }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeamTeleportMove(org.bukkit.event.player.PlayerMoveEvent event) {
        Location origin = teamTeleportOrigins.get(event.getPlayer().getUniqueId());
        Location destination = event.getTo();
        if (origin != null && destination != null && (!origin.getWorld().equals(destination.getWorld())
            || origin.distanceSquared(destination) > 0.01)) {
            cancelTeamTeleport(event.getPlayer().getUniqueId());
            messages.send(event.getPlayer(), "team.teleport-moved");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeamTeleportElsewhere(org.bukkit.event.player.PlayerTeleportEvent event) {
        if (pendingTeamTeleports.containsKey(event.getPlayer().getUniqueId())) {
            cancelTeamTeleport(event.getPlayer().getUniqueId());
            messages.send(event.getPlayer(), "team.teleport-cancelled");
        }
    }

    @EventHandler
    public void onTeamTeleportQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        cancelTeamTeleport(event.getPlayer().getUniqueId());
        warpPasswordAttempts.remove(event.getPlayer().getUniqueId());
        teamCalls.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onTeamTeleportDeath(PlayerDeathEvent event) {
        cancelTeamTeleport(event.getEntity().getUniqueId());
    }

    private void echest(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (teams.storageQuarantined(team.id())) { messages.send(player, "team.echest-corrupt"); return; }
        if (!teams.canAccessStorage(player, team.id())) { messages.send(player, "team.echest-access-denied"); return; }
        if (battles != null && !battles.canUseTeamStorage(player.getUniqueId())) { messages.send(player, "team.echest-battle-locked"); return; }
        player.openInventory(teams.storageInventory(team, messages.text("team.echest-title", Map.of("team", team.name()))));
    }

    @EventHandler
    public void onStorageClose(InventoryCloseEvent event) {
        Inventory inventory = event.getInventory();
        UUID teamId = TeamService.sharedStorageTeamId(inventory);
        if (teamId == null || !plugin.isEnabled()) return;
        UUID closingViewer = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> persistStorage(teamId, inventory, inventory.getViewers().isEmpty() ? closingViewer : null));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onStorageClick(InventoryClickEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        UUID teamId = TeamService.sharedStorageTeamId(inventory);
        if (teamId == null) return;
        if (!(event.getWhoClicked() instanceof Player viewer) || !canUseStorage(viewer, teamId)) {
            event.setCancelled(true);
            closeUnauthorizedStorage(event.getWhoClicked().getUniqueId(), teamId);
            return;
        }
        if (!event.isCancelled() && event.getAction() != InventoryAction.NOTHING
            && (event.getClickedInventory() == inventory
                || event.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY
                || event.getAction() == InventoryAction.COLLECT_TO_CURSOR
                || event.getAction() == InventoryAction.UNKNOWN)) scheduleStorageSave(teamId);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onStorageDrag(InventoryDragEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        UUID teamId = TeamService.sharedStorageTeamId(inventory);
        if (teamId == null) return;
        if (!(event.getWhoClicked() instanceof Player viewer) || !canUseStorage(viewer, teamId)) {
            event.setCancelled(true);
            closeUnauthorizedStorage(event.getWhoClicked().getUniqueId(), teamId);
            return;
        }
        if (!event.isCancelled() && event.getRawSlots().stream().anyMatch(slot -> slot < inventory.getSize())) scheduleStorageSave(teamId);
    }

    private boolean canUseStorage(Player viewer, UUID teamId) {
        return teams.canAccessStorage(viewer, teamId)
            && (battles == null || battles.canUseTeamStorage(viewer.getUniqueId()));
    }

    private void closeUnauthorizedStorage(UUID viewerId, UUID teamId) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player viewer = Bukkit.getPlayer(viewerId);
            if (viewer != null && teamId.equals(TeamService.sharedStorageTeamId(viewer.getOpenInventory().getTopInventory()))) {
                viewer.closeInventory();
            }
        });
    }

    @EventHandler
    public void onStorageViewerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        Inventory top = player.getOpenInventory().getTopInventory();
        if (TeamService.isSharedStorage(top)) Bukkit.getScheduler().runTask(plugin, () -> player.closeInventory());
    }

    private void scheduleStorageSave(UUID teamId) {
        if (!pendingStorageSaves.add(teamId)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pendingStorageSaves.remove(teamId);
            Inventory current = teams.currentStorageInventory(teamId);
            if (current != null) persistStorage(teamId, current, null);
        }, 1L);
    }

    private void persistStorage(UUID teamId, Inventory inventory, UUID closingViewer) {
        if (teams.currentStorageInventory(teamId) != inventory) return;
        Team team = teams.byId(teamId);
        boolean finalViewerClosed = closingViewer != null;
        if (team == null) { if (finalViewerClosed) teams.forgetStorageInventory(teamId, inventory); return; }
        var saved = teams.saveStorage(team, inventory.getContents());
        if (finalViewerClosed) {
            // Dirty inventories stay cached until the latest snapshot is committed,
            // including when the first attempt fails and a retry is necessary.
            teams.forgetStorageInventory(teamId, inventory);
            saved.whenComplete((unused, error) -> main( () -> {
                if (error != null && plugin.isEnabled()) {
                    Player viewer = Bukkit.getPlayer(closingViewer);
                    if (viewer != null) messages.send(viewer, "team.echest-save-failed");
                }
            }));
        }
    }

    private void info(Player viewer, Team own, String[] args) {
        Team team = own;
        if (args.length > 1) {
            String query = String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim();
            boolean playerOnly = query.regionMatches(true, 0, "player:", 0, 7);
            boolean teamOnly = query.regionMatches(true, 0, "team:", 0, 5);
            if (playerOnly) query = query.substring(7).trim();
            else if (teamOnly) query = query.substring(5).trim();
            if (query.isEmpty()) { messages.send(viewer, "team.usage-info"); return; }
            team = playerOnly ? null : teams.find(query);
            boolean knownPlayer = false;
            String targetName = query;
            if (team == null && !teamOnly) {
                OfflinePlayer target = findPlayer(query);
                knownPlayer = target != null;
                if (knownPlayer && target.getName() != null) targetName = target.getName();
                if (knownPlayer) team = teams.byPlayer(target.getUniqueId());
            }
            if (team == null) { messages.send(viewer, knownPlayer ? "team.target-no-team" : "team.not-found", Map.of("player", targetName)); return; }
        } else if (team == null) { messages.send(viewer, "team.no-team"); return; }
        messages.send(viewer, "team.info-title", Map.of("team", team.name()));
        messages.sendWithoutPrefix(viewer, "team.info-name", Map.of("team", team.name()));
        messages.sendWithoutPrefix(viewer, "team.info-prefix", Map.of("prefix", team.prefix()));
        messages.sendWithoutPrefix(viewer, "team.info-owner", Map.of("owner", Optional.ofNullable(Bukkit.getOfflinePlayer(team.owner()).getName()).orElse(messages.raw("team.info-owner-name-unknown"))));
        boolean pointsEnabled = plugin.getConfig().getBoolean("competitive.enabled", true) && plugin.getConfig().getBoolean("competitive.team-points", true);
        int position = teams.ranked().indexOf(team) + 1;
        messages.sendWithoutPrefix(viewer, "team.info-ranking", Map.of("rank", !pointsEnabled ? messages.raw("team.info-disabled")
            : position > 0 ? messages.text("team.info-rank-value", Map.of("rank", position)) : messages.raw("team.info-unranked")));
        messages.sendWithoutPrefix(viewer, "team.info-points", Map.of("points", pointsEnabled ? messages.text("team.info-points-value", Map.of("points", team.points())) : messages.raw("team.info-disabled")));
        messages.sendWithoutPrefix(viewer, "team.info-members", Map.of("count", team.members().size()));
        team.members().entrySet().stream().sorted(Comparator.comparingInt(e -> e.getValue().ordinal())).forEach(entry -> {
            OfflinePlayer member = Bukkit.getOfflinePlayer(entry.getKey());
            String name = Optional.ofNullable(member.getName()).orElse(messages.text("team.info-player-id-fallback", Map.of("uuid", entry.getKey().toString().substring(0, 8))));
            String statusKey = member.isBanned() ? "team.info-banned"
                : Bukkit.getPlayer(entry.getKey()) != null ? "team.info-online" : "team.info-offline";
            String status = messages.raw(statusKey);
            String role = entry.getValue().name().charAt(0) + entry.getValue().name().substring(1).toLowerCase(Locale.ROOT);
            messages.sendWithoutPrefix(viewer, "team.info-member", Map.of("status", status, "player", name, "role", role));
        });
        alliances.info(viewer, team);
    }

    private void notifyMembers(Team team, String name) {
        for (UUID member : team.members().keySet()) { Player online = Bukkit.getPlayer(member); if (online != null && !online.getName().equals(name)) messages.send(online, "team.member-joined", Map.of("player", name)); }
    }

    private boolean canManage(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return false; }
        if (!team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return false; }
        return true;
    }

    private OfflinePlayer findPlayer(String name) {
        try {
            UUID id = UUID.fromString(name);
            if (teams.byPlayer(id) != null) return Bukkit.getOfflinePlayer(id);
        } catch (IllegalArgumentException ignored) { }
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        UUID known = teams.knownPlayerId(name);
        if (known != null) return Bukkit.getOfflinePlayer(known);
        // The name-based getOfflinePlayer overload may contact Mojang synchronously.
        OfflinePlayer offline = Bukkit.getOfflinePlayerIfCached(name);
        return offline != null && offline.hasPlayedBefore() ? offline : null;
    }

    private void sendTeamError(Player player, String reason) {
        switch (reason) {
            case "no-team", "expired", "invalid" -> messages.send(player, reason.equals("no-team") ? "team.no-team" : "team.invite-expired");
            case "already" -> messages.send(player, "team.already-in-team");
            case "full" -> messages.send(player, "team.full");
            case "permission" -> messages.send(player, "team.manager-required");
            default -> messages.send(player, "team.command-error");
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) current = current.getCause();
        return Optional.ofNullable(current.getMessage()).orElse("");
    }

    private void main(Player player, Runnable runnable) {
        main(() -> { runnable.run(); menus.refresh(player); });
    }

    private void main(Runnable runnable) {
        if (!plugin.isEnabled()) return;
        Runnable refresh = runnable;
        if (Bukkit.isPrimaryThread()) refresh.run();
        else try { Bukkit.getScheduler().runTask(plugin, refresh); }
        catch (RuntimeException ignored) { }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return filter(List.of("help", "create", "invite", "accept", "decline", "ally", "neutral", "chat", "allychat", "leave", "kick", "disband", "promote", "demote", "prefix", "name", "pvp", "sethome", "delhome", "home", "setwarp", "delwarp", "warp", "warps", "call", "echest", "info", "benefits", "battle", "battles"), args[0]);
        if (args.length == 2 && Set.of("chat", "allychat").contains(args[0].toLowerCase(Locale.ROOT))) return filter(List.of("on", "off", "toggle"), args[1]);
        if (args.length >= 2 && Set.of("accept", "decline").contains(args[0].toLowerCase(Locale.ROOT)) && sender instanceof Player player)
            return invitationSuggestions(player, args);
        if (args.length == 2 && Set.of("warp", "delwarp").contains(args[0].toLowerCase(Locale.ROOT)) && sender instanceof Player player) {
            Team team = teams.byPlayer(player.getUniqueId());
            return team == null ? List.of() : filter(team.warps().keySet(), args[1]);
        }
        if (args.length >= 2 && Set.of("ally", "neutral").contains(args[0].toLowerCase(Locale.ROOT))) {
            int start = args.length >= 3 && Set.of("accept", "decline").contains(args[1].toLowerCase(Locale.ROOT)) ? 2 : 1;
            List<String> selectors = new ArrayList<>(infoSuggestions(
                java.util.stream.Stream.concat(java.util.stream.Stream.of("info"), Arrays.stream(args, start, args.length)).toArray(String[]::new)));
            if (args.length == 2 && args[0].equalsIgnoreCase("ally")) selectors.addAll(filter(List.of("accept", "decline"), args[1]));
            return selectors.stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("info")) return infoSuggestions(args);
        if (args.length == 2 && args[0].equalsIgnoreCase("battle")) return filter(teams.all().stream().map(team -> TeamFormatting.plain(team.name())).toList(), args[1]);
        if (args.length == 2 && Set.of("promote", "demote", "invite", "kick").contains(args[0].toLowerCase(Locale.ROOT))) return filter(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList(), args[1]);
        if (args.length == 2 && args[0].equalsIgnoreCase("pvp")) return filter(List.of("on", "off"), args[1]);
        return Collections.emptyList();
    }

    private static List<String> filter(Collection<String> choices, String prefix) { return choices.stream().filter(value -> value.regionMatches(true, 0, prefix, 0, prefix.length())).sorted(String.CASE_INSENSITIVE_ORDER).collect(Collectors.toList()); }

    private List<String> invitationSuggestions(Player player, String[] args) {
        String entered = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        String completedWords = args.length == 2 ? "" : String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1)) + " ";
        boolean playerOnly = entered.regionMatches(true, 0, "player:", 0, 7);
        boolean teamOnly = entered.regionMatches(true, 0, "team:", 0, 5);
        Set<String> choices = new LinkedHashSet<>();
        for (Team team : teams.invitedTeams(player.getUniqueId())) {
            if (!playerOnly) {
                choices.add((teamOnly ? "team:" : "") + TeamFormatting.plain(team.name()));
                choices.add((teamOnly ? "team:" : "") + TeamFormatting.plain(team.prefix()));
            }
            if (!teamOnly) for (UUID member : team.members().keySet()) {
                Player online = Bukkit.getPlayer(member);
                String name = online == null ? teams.cachedPlayerName(member) : online.getName();
                if (name != null) choices.add((playerOnly ? "player:" : "") + name);
            }
        }
        return filter(choices, entered).stream().map(choice -> choice.substring(completedWords.length())).toList();
    }

    private List<String> infoSuggestions(String[] args) {
        String entered = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        String completedWords = args.length == 2 ? "" : String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1)) + " ";
        boolean playerOnly = entered.regionMatches(true, 0, "player:", 0, 7);
        boolean teamOnly = entered.regionMatches(true, 0, "team:", 0, 5);
        Set<String> choices = new LinkedHashSet<>();
        if (!teamOnly) for (Player online : Bukkit.getOnlinePlayers())
            choices.add((playerOnly ? "player:" : "") + online.getName());
        for (Team team : teams.all()) {
            if (!playerOnly) {
                String qualifier = teamOnly ? "team:" : "";
                choices.add(qualifier + TeamFormatting.plain(team.name()));
                choices.add(qualifier + TeamFormatting.plain(team.prefix()));
            }
            if (teamOnly) continue;
            for (UUID member : team.members().keySet()) {
                Player online = Bukkit.getPlayer(member);
                String name = online != null ? online.getName() : Bukkit.getOfflinePlayer(member).getName();
                if (name != null) choices.add((playerOnly ? "player:" : "") + name);
            }
        }
        return choices.stream()
            .filter(choice -> choice.regionMatches(true, 0, entered, 0, entered.length()))
            .map(choice -> choice.substring(completedWords.length()))
            .distinct()
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .toList();
    }

}
