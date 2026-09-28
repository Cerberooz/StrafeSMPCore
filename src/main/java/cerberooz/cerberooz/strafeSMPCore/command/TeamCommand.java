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
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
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
    private final Set<UUID> pendingStorageSaves = new HashSet<>();

    public TeamCommand(JavaPlugin plugin, TeamService teams, Messages messages) {
        this.plugin = plugin; this.teams = teams; this.messages = messages;
        this.battles = plugin instanceof StrafeSMPCore core ? core.getBattles() : null;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return true; }
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) { messages.send(player, "team.help"); return true; }
        String sub = args[0].toLowerCase(Locale.ROOT);
        Team team = teams.byPlayer(player.getUniqueId());
        switch (sub) {
            case "create" -> create(player, args);
            case "invite" -> invite(player, team, args);
            case "accept" -> accept(player);
            case "decline" -> { teams.decline(player.getUniqueId()); messages.send(player, "team.decline-done"); }
            case "leave" -> leave(player, team);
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
            case "warp" -> warp(player, team, args);
            case "echest" -> echest(player, team);
            case "info" -> info(player, team, args);
            case "battle" -> { if (battles == null) messages.send(player, "module-disabled"); else battles.command(player, team, Arrays.copyOfRange(args, 1, args.length)); }
            default -> messages.send(player, "team.help");
        }
        return true;
    }

    private void create(Player player, String[] args) {
        if (args.length < 2) { messages.send(player, "team.usage-create"); return; }
        if (teams.byPlayer(player.getUniqueId()) != null) { messages.send(player, "team.already-in-team"); return; }
        teams.create(player.getUniqueId(), String.join(" ", Arrays.copyOfRange(args, 1, args.length))).whenComplete((team, error) -> main(() -> {
            if (error != null) {
                String reason = rootMessage(error);
                if (reason.contains("exists")) messages.send(player, "team.exists");
                else if (reason.contains("no-prefix-available")) messages.send(player, "team.no-prefix-available");
                else if (reason.contains("blacklisted-prefix")) messages.send(player, "team.generated-prefix-blacklisted");
                else if (reason.contains("blacklisted-name")) messages.send(player, "team.name-blacklisted");
                else messages.send(player, "team.invalid-name", Map.of("length", plugin.getConfig().getInt("teams.team-name-length", 32)));
            } else messages.send(player, "team.created", Map.of("team", team.name()));
        }));
    }

    private void invite(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (args.length < 2) { messages.send(player, "team.usage-invite"); return; }
        if (battles != null && !battles.canChangeRoster(team)) { messages.send(player, "battle.roster-locked"); return; }
        OfflinePlayer target = findPlayer(args[1]);
        if (target == null) { messages.send(player, "team.player-not-found"); return; }
        try {
            teams.invite(player.getUniqueId(), target.getUniqueId());
            messages.send(player, "team.invite-sent", Map.of("player", Optional.ofNullable(target.getName()).orElse(args[1])));
            Player online = target.getPlayer();
            if (online != null) messages.send(online, "team.invite-received", Map.of("player", player.getName(), "team", team.name()));
        } catch (IllegalArgumentException exception) { sendTeamError(player, exception.getMessage()); }
    }

    private void accept(Player player) {
        Team targetTeam = teams.invitationTeam(player.getUniqueId());
        if (targetTeam != null && battles != null && !battles.canChangeRoster(targetTeam)) { messages.send(player, "battle.roster-locked"); return; }
        teams.accept(player.getUniqueId()).whenComplete((team, error) -> main(() -> {
            if (error != null) sendTeamError(player, rootMessage(error));
            else {
                messages.send(player, "team.joined", Map.of("team", team.name()));
                notifyMembers(team, player.getName());
            }
        }));
    }

    private void leave(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (battles != null && !battles.canChangeRoster(team)) { messages.send(player, "battle.roster-locked"); return; }
        boolean owner = team.owner().equals(player.getUniqueId());
        String successor = team.members().entrySet().stream().filter(e -> !e.getKey().equals(player.getUniqueId())).map(e -> Bukkit.getOfflinePlayer(e.getKey()).getName()).filter(Objects::nonNull).findFirst().orElse(null);
        teams.leave(player.getUniqueId()).whenComplete((unused, error) -> main(() -> {
            if (error != null) messages.send(player, "team.leave-failed");
            else if (owner && team.members().size() == 1) messages.send(player, "team.disbanded");
            else {
                messages.send(player, "team.left");
                if (owner && successor != null) messages.send(player, "team.ownership-transferred", Map.of("player", successor));
            }
        }));
    }

    private void disband(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.owner().equals(player.getUniqueId())) { messages.send(player, "team.owner-required"); return; }
        if (battles != null && !battles.canChangeRoster(team)) { messages.send(player, "battle.roster-locked"); return; }
        teams.disband(team).whenComplete((unused, error) -> main(() -> messages.send(player, error == null ? "team.disband-done" : "team.disband-failed")));
    }

    private void role(Player player, Team team, String[] args, boolean promote) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.owner().equals(player.getUniqueId())) { messages.send(player, "team.owner-required"); return; }
        if (args.length < 2) { messages.send(player, promote ? "team.usage-promote" : "team.usage-demote"); return; }
        if (battles != null && !battles.canChangeRoster(team)) { messages.send(player, "battle.roster-locked"); return; }
        OfflinePlayer target = findPlayer(args[1]);
        if (target == null || team.role(target.getUniqueId()) == null) { messages.send(player, "team.player-not-found"); return; }
        if (target.getUniqueId().equals(player.getUniqueId())) { messages.send(player, "team.role-self"); return; }
        if (promote && team.role(target.getUniqueId()) != Team.Role.MEMBER || !promote && team.role(target.getUniqueId()) != Team.Role.MANAGER) { messages.send(player, "team.role-invalid"); return; }
        Team.Role role = promote ? Team.Role.MANAGER : Team.Role.MEMBER;
        teams.setRole(team, target.getUniqueId(), role).whenComplete((unused, error) -> main(() -> {
            if (error != null) messages.send(player, "team.role-update-failed");
            else messages.send(player, promote ? "team.promoted" : "team.demoted", Map.of("player", Optional.ofNullable(target.getName()).orElse(args[1])));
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
        teams.setPrefix(team, prefix).whenComplete((unused, error) -> main(() -> {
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
        teams.setName(team, name).whenComplete((unused, error) -> main(() -> {
            if (error == null) messages.send(player, "team.name-updated", Map.of("team", team.name()));
            else if (rootMessage(error).contains("exists")) messages.send(player, "team.exists");
            else if (rootMessage(error).contains("blacklisted-name")) messages.send(player, "team.name-blacklisted");
            else messages.send(player, "team.invalid-name", Map.of("length", plugin.getConfig().getInt("teams.team-name-length", 32)));
        }));
    }

    private void pvp(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (!team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
        boolean enabled = args.length > 1 ? args[1].equalsIgnoreCase("on") : !team.friendlyFire();
        if (args.length > 1 && !args[1].equalsIgnoreCase("on") && !args[1].equalsIgnoreCase("off")) { messages.send(player, "team.usage-pvp"); return; }
        teams.setFriendlyFire(team, enabled).whenComplete((unused, error) -> main(() -> {
            if (error != null) messages.send(player, "team.pvp-update-failed");
            else messages.send(player, "team.pvp-updated", Map.of("state", enabled ? "&aon" : "&coff"));
        }));
    }

    private void setHome(Player player, Team team) {
        if (!canManage(player, team)) return;
        teams.setHome(team, player.getLocation()).whenComplete((unused, error) -> main(() -> { if (error == null) messages.send(player, "team.home-set"); else messages.send(player, "team.home-save-failed"); }));
    }

    private void delHome(Player player, Team team) {
        if (!canManage(player, team)) return;
        teams.clearHome(team).whenComplete((unused, error) -> main(() -> { if (error == null) messages.send(player, "team.home-deleted"); else messages.send(player, "team.home-delete-failed"); }));
    }

    private void home(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        Location location = team.home();
        if (location == null || location.getWorld() == null) { messages.send(player, "team.home-missing"); return; }
        player.teleport(location);
    }

    private void setWarp(Player player, Team team, String[] args) {
        if (!canManage(player, team)) return;
        if (args.length < 2) { messages.send(player, "team.usage-setwarp"); return; }
        String name = args[1].toLowerCase(Locale.ROOT);
        if (!name.matches("[a-z0-9_-]{1,32}")) { messages.send(player, "team.usage-bad-warp"); return; }
        teams.setWarp(team, name, player.getLocation()).whenComplete((unused, error) -> main(() -> { if (error == null) messages.send(player, "team.warp-set", Map.of("warp", name)); else messages.send(player, "team.warp-save-failed"); }));
    }

    private void deleteWarp(Player player, Team team, String[] args) {
        if (!canManage(player, team)) return;
        if (args.length < 2) { messages.send(player, "team.usage-delwarp"); return; }
        teams.deleteWarp(team, args[1]).whenComplete((unused, error) -> main(() -> { if (error == null) messages.send(player, "team.warp-deleted", Map.of("warp", args[1])); else messages.send(player, "team.warp-delete-failed"); }));
    }

    private void warp(Player player, Team team, String[] args) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (args.length < 2) { messages.send(player, "team.usage-warp"); return; }
        Location location = team.warps().get(args[1].toLowerCase(Locale.ROOT));
        if (location == null || location.getWorld() == null) { messages.send(player, "team.warp-missing"); return; }
        player.teleport(location);
    }

    private void echest(Player player, Team team) {
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (battles != null && battles.status(team) != BattleService.MatchStatus.IDLE) { messages.send(player, "team.echest-battle-locked"); return; }
        player.openInventory(teams.storageInventory(team, messages.text("team.echest-title", Map.of("team", team.name()))));
    }

    @EventHandler
    public void onStorageClose(InventoryCloseEvent event) {
        Inventory inventory = event.getInventory();
        UUID teamId = TeamService.sharedStorageTeamId(inventory);
        if (teamId == null) return;
        UUID closingViewer = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> persistStorage(teamId, inventory, inventory.getViewers().isEmpty() ? closingViewer : null));
    }

    @EventHandler(ignoreCancelled = true)
    public void onStorageClick(InventoryClickEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        UUID teamId = TeamService.sharedStorageTeamId(inventory);
        if (teamId != null) scheduleStorageSave(teamId, inventory);
    }

    @EventHandler(ignoreCancelled = true)
    public void onStorageDrag(InventoryDragEvent event) {
        Inventory inventory = event.getView().getTopInventory();
        UUID teamId = TeamService.sharedStorageTeamId(inventory);
        if (teamId != null && event.getRawSlots().stream().anyMatch(slot -> slot < inventory.getSize())) scheduleStorageSave(teamId, inventory);
    }

    @EventHandler
    public void onStorageViewerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        Inventory top = player.getOpenInventory().getTopInventory();
        if (TeamService.isSharedStorage(top)) Bukkit.getScheduler().runTask(plugin, () -> player.closeInventory());
    }

    private void scheduleStorageSave(UUID teamId, Inventory inventory) {
        if (!pendingStorageSaves.add(teamId)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pendingStorageSaves.remove(teamId);
            persistStorage(teamId, inventory, null);
        }, 1L);
    }

    private void persistStorage(UUID teamId, Inventory inventory, UUID closingViewer) {
        Team team = teams.byId(teamId);
        boolean finalViewerClosed = closingViewer != null;
        if (team == null) { if (finalViewerClosed) teams.forgetStorageInventory(teamId, inventory); return; }
        teams.saveStorage(team, inventory.getContents()).whenComplete((unused, error) -> main(() -> {
            if (error != null) {
                plugin.getLogger().warning("Could not save team chest: " + error.getMessage());
                if (finalViewerClosed) {
                    Player viewer = Bukkit.getPlayer(closingViewer);
                    if (viewer != null) messages.send(viewer, "team.echest-save-failed");
                }
            } else if (finalViewerClosed) {
                Player viewer = Bukkit.getPlayer(closingViewer);
                if (viewer != null) messages.send(viewer, "team.echest-saved");
            }
            if (finalViewerClosed) teams.forgetStorageInventory(teamId, inventory);
        }));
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
            if (team == null && !teamOnly) {
                Player online = Bukkit.getPlayerExact(query);
                OfflinePlayer target = online != null ? online : Bukkit.getOfflinePlayer(query);
                knownPlayer = online != null || target.hasPlayedBefore();
                if (knownPlayer) team = teams.byPlayer(target.getUniqueId());
            }
            if (team == null) { messages.send(viewer, knownPlayer ? "team.target-no-team" : "team.not-found"); return; }
        } else if (team == null) { messages.send(viewer, "team.no-team"); return; }
        viewer.sendMessage(messages.text("team.info-title", Map.of("team", team.name())));
        viewer.sendMessage(messages.text("team.info-prefix", Map.of("prefix", team.prefix())));
        viewer.sendMessage(messages.text("team.info-owner", Map.of("owner", Optional.ofNullable(Bukkit.getOfflinePlayer(team.owner()).getName()).orElse(messages.raw("team.info-owner-name-unknown")))));
        boolean pointsEnabled = plugin.getConfig().getBoolean("competitive.enabled", true) && plugin.getConfig().getBoolean("competitive.team-points", true);
        viewer.sendMessage(messages.text("team.info-ranking", Map.of("rank", pointsEnabled ? messages.text("team.info-rank-value", Map.of("rank", teams.ranked().indexOf(team) + 1)) : messages.raw("team.info-disabled"))));
        viewer.sendMessage(messages.text("team.info-points", Map.of("points", pointsEnabled ? messages.text("team.info-points-value", Map.of("points", team.points())) : messages.raw("team.info-disabled"))));
        viewer.sendMessage(messages.raw("team.info-members"));
        team.members().entrySet().stream().sorted(Comparator.comparingInt(e -> e.getValue().ordinal())).forEach(entry -> {
            String name = Optional.ofNullable(Bukkit.getOfflinePlayer(entry.getKey()).getName()).orElse(messages.text("team.info-player-id-fallback", Map.of("uuid", entry.getKey().toString().substring(0, 8))));
            String status = Bukkit.getPlayer(entry.getKey()) != null ? messages.raw("team.info-online") : messages.raw("team.info-offline");
            viewer.sendMessage(messages.text("team.info-member", Map.of("status", status, "player", name, "role", entry.getValue().name().toLowerCase(Locale.ROOT))));
        });
        viewer.sendMessage(messages.raw("team.info-footer"));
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
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        OfflinePlayer offline = Bukkit.getOfflinePlayer(name);
        return offline.hasPlayedBefore() ? offline : null;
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

    private void main(Runnable runnable) { if (Bukkit.isPrimaryThread()) runnable.run(); else Bukkit.getScheduler().runTask(plugin, runnable); }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return filter(List.of("help", "create", "invite", "accept", "decline", "leave", "disband", "promote", "demote", "prefix", "name", "pvp", "sethome", "delhome", "home", "setwarp", "delwarp", "warp", "echest", "info", "battle"), args[0]);
        if (args.length >= 2 && args[0].equalsIgnoreCase("info")) return infoSuggestions(args);
        if (args.length == 2 && args[0].equalsIgnoreCase("battle")) return filter(teams.all().stream().map(team -> TeamFormatting.plain(team.name())).toList(), args[1]);
        if (args.length == 2 && Set.of("promote", "demote", "invite").contains(args[0].toLowerCase(Locale.ROOT))) return filter(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList(), args[1]);
        if (args.length == 2 && args[0].equalsIgnoreCase("pvp")) return filter(List.of("on", "off"), args[1]);
        return Collections.emptyList();
    }

    private static List<String> filter(Collection<String> choices, String prefix) { return choices.stream().filter(value -> value.regionMatches(true, 0, prefix, 0, prefix.length())).sorted(String.CASE_INSENSITIVE_ORDER).collect(Collectors.toList()); }

    private List<String> infoSuggestions(String[] args) {
        String entered = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        String completedWords = args.length == 2 ? "" : String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1)) + " ";
        boolean playerOnly = entered.regionMatches(true, 0, "player:", 0, 7);
        boolean teamOnly = entered.regionMatches(true, 0, "team:", 0, 5);
        Set<String> choices = new LinkedHashSet<>();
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
