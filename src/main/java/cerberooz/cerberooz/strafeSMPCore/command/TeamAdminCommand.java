package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamFormatting;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.team.TeamRank;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;

public final class TeamAdminCommand implements CommandExecutor, TabCompleter {
    private static final List<String> ACTIONS = List.of("help", "info", "echest", "disband", "prefix", "name", "pvp",
        "sethome", "delhome", "home", "setwarp", "delwarp", "warp", "warps", "invite", "promote", "demote", "kick", "join", "ally", "neutral", "tier", "add", "remove");
    private static final Set<String> VALUE_ACTIONS = Set.of("prefix", "name", "pvp", "setwarp", "delwarp",
        "warp", "invite", "promote", "demote", "kick", "ally", "neutral", "tier", "add");
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Messages messages;
    private final BattleService battles;
    private final TeamAllianceCommands alliances;

    public TeamAdminCommand(JavaPlugin plugin, TeamService teams, Messages messages) {
        this.plugin = plugin; this.teams = teams; this.messages = messages;
        this.battles = plugin instanceof StrafeSMPCore core ? core.getBattles() : null;
        this.alliances = new TeamAllianceCommands(plugin, teams, messages, battles);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) { showHelp(sender); return true; }
        String action = args[0].toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) { showHelp(sender); return true; }
        if (action.equals("remove")) { removePlayer(sender, args); return true; }
        TeamSelection selection = resolveTeamSelector(args, action);
        if (selection != null && selection.ambiguous()) { messages.send(sender, "team.selector-ambiguous"); return true; }
        if (selection == null) {
            if (args.length < 2) messages.sendLegacy(sender, "&cUsage: /teama " + action + " <team|player> [value]");
            else messages.send(sender, "team.not-found");
            return true;
        }
        Team team = selection.team();
        args = normalizeArguments(args, selection);
        switch (action) {
            case "info" -> info(sender, team);
            case "tier" -> tier(sender, team, args);
            case "add" -> addPlayer(sender, team, args);
            case "join" -> alliances.join(sender, team);
            case "ally", "neutral" -> alliances.admin(sender, team, action, args);
            case "echest" -> echest(sender, team);
            case "disband" -> {
                if (rosterLocked(sender, team)) return true;
                teams.disband(team).whenComplete((v, e) -> main(() -> {
                    if (e == null && battles != null) battles.onTeamStructureChanged(team);
                    messages.sendLegacy(sender, e == null ? "&aDisbanded " + team.name() + "." : "&cCould not disband that team.");
                }));
            }
            case "prefix" -> prefix(sender, team, args);
            case "name" -> name(sender, team, args);
            case "pvp" -> pvp(sender, team, args);
            case "sethome" -> setHome(sender, team);
            case "delhome" -> teams.clearHome(team).whenComplete((v, e) -> main(() -> messages.send(sender, e == null ? "team.home-deleted" : "team.home-delete-failed")));
            case "home" -> teleport(sender, team.home());
            case "setwarp" -> setWarp(sender, team, args);
            case "delwarp" -> deleteWarp(sender, team, args);
            case "warp" -> warp(sender, team, args);
            case "warps" -> TeamWarpList.show(sender, team, messages, true);
            case "invite" -> invite(sender, team, args);
            case "promote", "demote", "kick" -> member(sender, team, action, args);
            default -> messages.sendLegacy(sender, "&cUnknown admin action.");
        }
        return true;
    }

    private void showHelp(CommandSender sender) {
        messages.send(sender, "team.admin-help-title");
        sendHelpSection(sender, "team.admin-help-section-team", "team.admin-help-commands-team");
        messages.sendWithoutPrefix(sender, "team.admin-tier-help");
        sendHelpSection(sender, "team.admin-help-section-members", "team.admin-help-commands-members");
        messages.sendWithoutPrefix(sender, "team.admin-add-help");
        messages.sendWithoutPrefix(sender, "team.admin-remove-help");
        sendHelpSection(sender, "team.help-section-allies", "team.admin-help-commands-allies");
        sendHelpSection(sender, "team.admin-help-section-home", "team.admin-help-commands-home");
    }

    private void sendHelpSection(CommandSender sender, String headingKey, String commandsKey) {
        messages.sendWithoutPrefix(sender, headingKey);
        for (String line : messages.list(commandsKey)) sender.sendMessage(line);
    }

    private TeamSelection resolveTeamSelector(String[] args, String action) {
        return resolveTeamSelector(args, action, false);
    }

    private TeamSelection resolveTeamSelector(String[] args, String action, boolean cachedOnly) {
        if (args.length < 2) return null;
        boolean needsValue = VALUE_ACTIONS.contains(action);
        String completeSelector = String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim();
        Team completeTeam = teams.find(completeSelector);
        if (completeTeam == null && args.length == 2) completeTeam = findPlayerTeam(completeSelector, cachedOnly);
        TeamSelection selected = completeTeam == null ? null : new TeamSelection(completeTeam, args.length - 1, false);
        if (!needsValue) return selected;

        boolean splitMatch = false;
        for (int end = args.length - 2; end >= 1; end--) {
            String selector = String.join(" ", Arrays.copyOfRange(args, 1, end + 1)).trim();
            if (selector.isEmpty()) continue;
            Team team = teams.find(selector);
            if (team == null && end == 1) team = findPlayerTeam(selector, cachedOnly);
            if (team == null) continue;
            if (selected != null && !selected.team().id().equals(team.id())) return new TeamSelection(null, -1, true);
            if (!splitMatch || end > selected.selectorEnd()) selected = new TeamSelection(team, end, false);
            splitMatch = true;
        }
        return selected;
    }

    private Team findPlayerTeam(String name, boolean cachedOnly) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return teams.byPlayer(online.getUniqueId());
        for (Team candidate : teams.all()) for (UUID member : candidate.members().keySet()) {
            String knownName = teams.teamPlayerName(member);
            if (knownName.equalsIgnoreCase(name)) return candidate;
        }
        UUID knownPlayer = teams.knownPlayerId(name);
        if (knownPlayer != null) return teams.byPlayer(knownPlayer);
        if (cachedOnly) return null;
        OfflinePlayer offline = Bukkit.getOfflinePlayerIfCached(name);
        if (offline != null && offline.hasPlayedBefore()) return teams.byPlayer(offline.getUniqueId());
        return null;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("strafesmpcore.admin") || !plugin.getConfig().getBoolean("teams.enabled", true)) return List.of();
        if (args.length == 0) return List.of();
        if (args.length == 1) return matching(ACTIONS, args[0]);
        String action = args[0].toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) return List.of();
        if (action.equals("remove")) {
            if (args.length == 2) return matching(teams.all().stream().flatMap(team -> team.members().keySet().stream())
                    .map(teams::cachedPlayerName).filter(Objects::nonNull).toList(), args[1]);
            if (args.length == 3) return matching(List.of("confirm"), args[2]);
            return List.of();
        }

        Set<String> suggestions = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        String enteredSelector = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        String completedWords = args.length == 2 ? ""
            : String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1)) + " ";
        for (Team team : teams.all()) {
            suggestSelector(suggestions, TeamFormatting.plain(team.name()), enteredSelector, completedWords);
            suggestSelector(suggestions, TeamFormatting.plain(team.prefix()), enteredSelector, completedWords);
            if (args.length != 2) continue;
            for (UUID member : team.members().keySet()) {
                String name = teams.cachedPlayerName(member);
                if (name != null) suggestSelector(suggestions, name, enteredSelector, completedWords);
            }
        }

        if (args.length >= 3 && VALUE_ACTIONS.contains(action)) {
            // Resolve only already-entered words and never perform an offline profile lookup during completion.
            TeamSelection selection = resolveTeamSelector(Arrays.copyOf(args, args.length - 1), action, true);
            if (selection != null && !selection.ambiguous() && selection.selectorEnd() == args.length - 2) {
                Team team = selection.team();
                List<String> values = switch (action) {
                    case "pvp" -> List.of("on", "off");
                    case "tier" -> Arrays.stream(TeamRank.values()).map(TeamRank::key).toList();
                    case "ally", "neutral" -> teams.all().stream().filter(candidate -> !candidate.id().equals(team.id()))
                        .flatMap(candidate -> java.util.stream.Stream.concat(
                            java.util.stream.Stream.of(TeamFormatting.plain(candidate.name()), TeamFormatting.plain(candidate.prefix())),
                            candidate.members().keySet().stream().map(teams::cachedPlayerName).filter(Objects::nonNull))).toList();
                    case "warp", "delwarp" -> new ArrayList<>(team.warps().keySet());
                    case "invite", "add" -> Bukkit.getOnlinePlayers().stream()
                        .filter(player -> teams.byPlayer(player.getUniqueId()) == null).map(Player::getName).toList();
                    case "promote", "demote", "kick" -> team.members().entrySet().stream()
                        .filter(entry -> !entry.getKey().equals(team.owner()))
                        .filter(entry -> action.equals("kick") || action.equals("promote")
                            && (entry.getValue() == Team.Role.MEMBER || entry.getValue() == Team.Role.MANAGER)
                            || action.equals("demote") && entry.getValue() == Team.Role.MANAGER)
                        .map(entry -> teams.cachedPlayerName(entry.getKey())).filter(Objects::nonNull).toList();
                    default -> List.of();
                };
                suggestions.addAll(matching(values, args[args.length - 1]));
            }
        }
        return new ArrayList<>(suggestions);
    }

    private static void suggestSelector(Set<String> suggestions, String choice, String entered, String completedWords) {
        if (choice.isBlank() || !choice.regionMatches(true, 0, entered, 0, entered.length())) return;
        String suffix = choice.substring(completedWords.length());
        if (!suffix.isBlank()) suggestions.add(suffix);
    }

    private static List<String> matching(Collection<String> choices, String prefix) {
        return choices.stream().filter(choice -> choice.regionMatches(true, 0, prefix, 0, prefix.length()))
            .distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private static String[] normalizeArguments(String[] args, TeamSelection selection) {
        String[] normalized = new String[args.length - selection.selectorEnd() + 1];
        normalized[0] = args[0];
        normalized[1] = selection.team().name();
        System.arraycopy(args, selection.selectorEnd() + 1, normalized, 2, args.length - selection.selectorEnd() - 1);
        return normalized;
    }

    private void tier(CommandSender sender, Team team, String[] args) {
        if (args.length != 3) { messages.send(sender, "team.admin-tier-help"); return; }
        TeamRank tier;
        try { tier = TeamRank.valueOf(args[2].toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { messages.send(sender, "team.admin-tier-invalid"); return; }
        if (rosterLocked(sender, team)) return;
        teams.adminSetTier(team, tier).whenComplete((unused, error) -> main(() -> {
            if (error != null) {
                messages.send(sender, rootMessage(error).equals("purchase-pending") ? "team.admin-tier-purchase-pending" : "team.admin-tier-failed"); return;
            }
            if (battles != null) battles.onTeamStructureChanged(team);
            messages.send(sender, "team.admin-tier-set", Map.of("team", TeamFormatting.plain(team.name()), "tier", tier.display()));
        }));
    }

    private OfflinePlayer knownPlayer(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        UUID known = teams.knownPlayerId(name);
        if (known != null) return Bukkit.getOfflinePlayer(known);
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        return cached != null && cached.hasPlayedBefore() ? cached : null;
    }

    private void addPlayer(CommandSender sender, Team team, String[] args) {
        if (args.length != 3) { messages.send(sender, "team.admin-add-help"); return; }
        OfflinePlayer target = knownPlayer(args[2]);
        if (target == null) { messages.send(sender, "team.player-not-found"); return; }
        UUID playerId = target.getUniqueId();
        if (teams.byPlayer(playerId) != null) { messages.send(sender, "team.admin-add-already"); return; }
        if (battles != null && !battles.canChangeTeamMember(team, playerId)) { messages.send(sender, "battle.roster-locked"); return; }
        String name = Optional.ofNullable(target.getName()).orElse(args[2]);
        teams.forceJoin(playerId, team).whenComplete((joined, error) -> main(() -> {
            if (error != null) {
                messages.send(sender, rootMessage(error).equals("already") ? "team.admin-add-already" : "team.command-error"); return;
            }
            if (battles != null) battles.onTeamMembershipChanged(playerId);
            messages.send(sender, "team.admin-player-added", Map.of("player", name, "team", TeamFormatting.plain(joined.name())));
            Player online = Bukkit.getPlayer(playerId);
            if (online != null) messages.send(online, "team.joined", Map.of("team", joined.name()));
        }));
    }

    private void removePlayer(CommandSender sender, String[] args) {
        if (args.length < 2 || args.length > 3 || args.length == 3 && !args[2].equalsIgnoreCase("confirm")) {
            messages.send(sender, "team.admin-remove-help"); return;
        }
        OfflinePlayer target = knownPlayer(args[1]);
        if (target == null) { messages.send(sender, "team.player-not-found"); return; }
        UUID playerId = target.getUniqueId();
        Team team = teams.byPlayer(playerId);
        if (team == null) { messages.send(sender, "team.admin-remove-no-team"); return; }
        if (battles != null && !battles.canChangeTeamMember(team, playerId)) { messages.send(sender, "battle.roster-locked"); return; }
        boolean confirmed = args.length == 3;
        String name = Optional.ofNullable(target.getName()).orElse(args[1]);
        Map<String, Object> values = Map.of("player", name, "team", TeamFormatting.plain(team.name()));
        if (!confirmed && team.members().size() == 1) { messages.send(sender, "team.admin-remove-last", values); return; }
        teams.adminRemovePlayer(playerId, confirmed).whenComplete((outcome, error) -> main(() -> {
            if (error != null) {
                if (rootMessage(error).equals("last-member")) messages.send(sender, "team.admin-remove-last", values);
                else messages.send(sender, "team.command-error");
                return;
            }
            if (battles != null) {
                battles.onTeamMemberLeft(team, playerId);
                if (outcome.teamDeleted()) battles.onTeamStructureChanged(team);
            }
            messages.send(sender, outcome.teamDeleted() ? "team.admin-player-removed-disbanded" : "team.admin-player-removed", values);
            Player online = Bukkit.getPlayer(playerId);
            if (online != null) messages.send(online, "team.admin-removed-you", values);
        }));
    }

    private void prefix(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama prefix <team|player> <prefix>"); return; }
        String value;
        try { value = TeamFormatting.prefix(args[2], plugin.getConfig().getInt("teams.team-prefix-length", 4)); }
        catch (IllegalArgumentException error) { messages.sendLegacy(sender, "&cThat prefix is invalid."); return; }
        teams.setPrefix(team, value).whenComplete((v, e) -> main(() -> messages.send(sender,
            e == null ? "team.admin-prefix-updated" : rootMessage(e).contains("blacklisted-prefix") ? "team.prefix-blacklisted"
                : rootMessage(e).contains("prefix-exists") ? "team.prefix-exists" : "team.prefix-update-failed")));
    }

    private void name(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama name <team|player> <new name>"); return; }
        String value = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
        teams.setName(team, value).whenComplete((v, e) -> main(() -> {
            if (e == null) messages.send(sender, "team.name-updated", Map.of("team", team.name()));
            else if (rootMessage(e).contains("blacklisted-name")) messages.send(sender, "team.name-blacklisted");
            else if (rootMessage(e).contains("exists")) messages.send(sender, "team.exists");
            else if (rootMessage(e).equals("invalid-name")) messages.send(sender, "team.invalid-name", Map.of("length", plugin.getConfig().getInt("teams.team-name-length", 32)));
            else messages.send(sender, "team.name-update-failed");
        }));
    }

    private void pvp(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama pvp <team|player> <on|off>"); return; }
        boolean enabled = args[2].equalsIgnoreCase("on");
        if (!enabled && !args[2].equalsIgnoreCase("off")) { messages.sendLegacy(sender, "&cUse on or off."); return; }
        teams.setFriendlyFire(team, enabled).whenComplete((v, e) -> main(() -> messages.sendLegacy(sender, e == null ? "&aFriendly fire: " + enabled : "&cCould not update friendly fire.")));
    }

    private void setHome(CommandSender sender, Team team) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        teams.setHome(team, player.getLocation()).whenComplete((v, e) -> main(() -> messages.sendLegacy(sender, e == null ? "&aSet the team home." : "&cCould not save home.")));
    }

    private void setWarp(CommandSender sender, Team team, String[] args) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama setwarp <team|player> <name>"); return; }
        teams.setWarp(team, args[2], player.getLocation()).whenComplete((v, e) -> main(() -> {
            if (e != null && rootMessage(e).equals("invalid-warp")) messages.send(sender, "team.usage-bad-warp");
            else if (e != null && rootMessage(e).equals("warp-exists")) messages.send(sender, "team.warp-exists", Map.of("warp", args[2]));
            else if (e != null && rootMessage(e).equals("warp-limit")) messages.send(sender, "team.warp-limit", Map.of("limit", String.valueOf(teams.warpCap(team))));
            else messages.sendLegacy(sender, e == null ? "&aSet team warp." : "&cCould not save warp.");
        }));
    }

    private void deleteWarp(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama delwarp <team|player> <name>"); return; }
        teams.deleteWarp(team, args[2]).whenComplete((v, e) -> main(() -> {
            if (e == null) messages.send(sender, "team.warp-deleted", Map.of("warp", args[2]));
            else if (rootMessage(e).equals("warp-missing")) messages.send(sender, "team.warp-missing");
            else messages.sendLegacy(sender, "&cCould not delete warp.");
        }));
    }

    private void warp(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama warp <team|player> <name>"); return; }
        teleport(sender, team.warps().get(args[2].toLowerCase(Locale.ROOT)));
    }

    private void teleport(CommandSender sender, Location location) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        if (location == null || location.getWorld() == null) { messages.sendLegacy(sender, "&cThat location is not set or its world is unavailable."); return; }
        player.teleport(location);
    }

    private void invite(CommandSender sender, Team team, String[] args) {
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama invite <team|player> <player>"); return; }
        OfflinePlayer target = Bukkit.getPlayerExact(args[2]);
        if (target == null) { OfflinePlayer candidate = Bukkit.getOfflinePlayer(args[2]); if (candidate.hasPlayedBefore()) target = candidate; }
        if (target == null) { messages.send(sender, "team.player-not-found"); return; }
        try {
            teams.invite(team, target.getUniqueId());
            messages.send(sender, "team.invite-sent", Map.of("player", Optional.ofNullable(target.getName()).orElse(args[2])));
            if (target.getPlayer() != null) messages.send(target.getPlayer(), "team.invite-received", Map.of("player", sender.getName(), "team", team.name()));
        } catch (IllegalArgumentException error) { messages.sendLegacy(sender, error.getMessage().equals("full") ? "&cThat team is full." : "&cThat player is already in a team."); }
    }

    private void member(CommandSender sender, Team team, String action, String[] args) {
        if (args.length < 3) { messages.sendLegacy(sender, "&cUsage: /teama " + action + " <team|player> <player>"); return; }
        OfflinePlayer target = Bukkit.getPlayerExact(args[2]);
        if (target == null) { OfflinePlayer candidate = Bukkit.getOfflinePlayer(args[2]); if (candidate.hasPlayedBefore()) target = candidate; }
        if (target == null || team.role(target.getUniqueId()) == null) { messages.send(sender, "team.player-not-found"); return; }
        if (action.equals("kick") && battles != null && !battles.canChangeTeamMember(team, target.getUniqueId())) {
            messages.send(sender, "battle.roster-locked"); return;
        }
        if (target.getUniqueId().equals(team.owner())) { messages.sendLegacy(sender, "&cUse /teama disband to remove the owner team."); return; }
        if (action.equals("kick")) {
            UUID removedId = target.getUniqueId();
            teams.adminRemoveMember(team, removedId).whenComplete((v, e) -> main(() -> {
                if (e == null && battles != null) battles.onTeamMemberLeft(team, removedId);
                messages.sendLegacy(sender, e == null
                ? "&aRemoved player from team."
                : rootMessage(e).contains("owner-target") ? "&cThat player is now the team owner and cannot be removed with kick."
                : "&cCould not remove player.");
            }));
        } else {
            Team.Role currentRole = team.role(target.getUniqueId());
            if (action.equals("promote") && currentRole != Team.Role.MEMBER && currentRole != Team.Role.MANAGER || action.equals("demote") && currentRole != Team.Role.MANAGER) { messages.sendLegacy(sender, "&cThat player's role cannot be changed that way."); return; }
            Team.Role newRole = action.equals("promote") ? (currentRole == Team.Role.MANAGER ? Team.Role.OWNER : Team.Role.MANAGER) : Team.Role.MEMBER;
            String targetName = Optional.ofNullable(target.getName()).orElse(args[2]);
            teams.adminSetRole(team, target.getUniqueId(), newRole).whenComplete((v, e) -> main(() -> {
                if (e == null && newRole == Team.Role.OWNER) messages.send(sender, "team.promoted-owner", Map.of("player", targetName));
                else messages.sendLegacy(sender, e == null ? "&aUpdated member role." : "&cCould not update role.");
            }));
        }
    }

    private void echest(CommandSender sender, Team team) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return; }
        if (teams.storageQuarantined(team.id())) { messages.send(player, "team.echest-corrupt"); return; }
        if (!teams.canAccessStorage(player, team.id())) { messages.send(player, "team.echest-access-denied"); return; }
        if (battles != null && !battles.canUseTeamStorage(player.getUniqueId())) { messages.send(player, "team.echest-battle-locked"); return; }
        player.openInventory(teams.storageInventory(team, messages.text("team.echest-title", Map.of("team", team.name()))));
    }

    private void info(CommandSender sender, Team team) {
        messages.sendLegacy(sender, "&8======== &b" + team.name() + " &8========");
        sender.sendMessage(Messages.color("&7Prefix: &f[" + team.prefix() + "] &7Owner: &f" + Optional.ofNullable(Bukkit.getOfflinePlayer(team.owner()).getName()).orElse("Unknown")));
        sender.sendMessage(Messages.color("&7Points: &b" + team.points() + " &7Wins: &a" + team.wins() + " &7Losses: &c" + team.losses()));
        for (var entry : team.members().entrySet()) sender.sendMessage(Messages.color("&7- " + Optional.ofNullable(Bukkit.getOfflinePlayer(entry.getKey()).getName()).orElse(entry.getKey().toString().substring(0, 8)) + " &8(" + entry.getValue().name().toLowerCase(Locale.ROOT) + ")"));
        alliances.info(sender, team);
        sender.sendMessage(Messages.color("&8================================"));
    }

    private void main(Runnable action) {
        if (!plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) action.run();
        else try { Bukkit.getScheduler().runTask(plugin, action); }
        catch (RuntimeException ignored) { }
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) current = current.getCause();
        return Optional.ofNullable(current.getMessage()).orElse("");
    }

    private boolean rosterLocked(CommandSender sender, Team team) {
        if (battles != null && !battles.canChangeRoster(team)) { messages.send(sender, "battle.roster-locked"); return true; }
        return false;
    }

    private record TeamSelection(Team team, int selectorEnd, boolean ambiguous) {}
}
