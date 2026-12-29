package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsStore;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountService;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamFormatting;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.module.CustomItemsModule;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.HashSet;
import java.util.Set;

public final class StrafeSMPCoreCommand implements CommandExecutor, TabCompleter {
    private final JavaPlugin plugin;
    private final Database database;
    private final TeamService teams;
    private final Messages messages;
    private final CustomItemsModule customItems;
    private final Set<String> pendingModeration = new HashSet<>();

    public StrafeSMPCoreCommand(JavaPlugin plugin, Database database, TeamService teams, Messages messages, CustomItemsModule customItems) {
        this.plugin = plugin;
        this.database = database;
        this.teams = teams;
        this.messages = messages;
        this.customItems = customItems;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if(args.length>0&&args[0].equalsIgnoreCase("rtpq")) {
            var module=((StrafeSMPCore)plugin).getRtpq();if(module==null)messages.send(sender,"module-disabled");else module.onCommand(sender,command,label,args);return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("region")) {
            var module = ((StrafeSMPCore) plugin).getRegionPlus();
            if (module == null) messages.sendLegacy(sender, "RegionPlus requires WorldGuard.");
            else module.command(sender, args);
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("pack")) {
            var editor = ((StrafeSMPCore) plugin).getPackEditor();
            if (editor == null) { messages.send(sender, "module-disabled"); return true; }
            return editor.command(sender, args);
        }
        if (args.length > 0 && cerberooz.cerberooz.strafeSMPCore.claimables.Claimables.commandName(args[0])) {
            var module = ((StrafeSMPCore) plugin).getClaimables();
            if (module == null) { messages.send(sender, "module-disabled"); return true; }
            return module.command(sender, args);
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("banitems")) {
            var module = ((StrafeSMPCore) plugin).getBanItems();
            if (module == null) { messages.send(sender, "module-disabled"); return true; }
            return module.command(sender, args);
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("portals")) {
            var module = ((StrafeSMPCore) plugin).getCommandPortals();
            if (module == null) { messages.send(sender, "module-disabled"); return true; }
            return module.command(sender, args);
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
            var battles = ((StrafeSMPCore) plugin).getBattles();
            if (battles != null && battles.configurationSavePending()) {
                messages.send(sender, "reload.busy"); return true;
            }
            try {
                ((StrafeSMPCore) plugin).reloadUserConfiguration();
                messages.send(sender, "reload.done");
                messages.send(sender, "reload.restart-note");
            } catch (Exception error) {
                plugin.getLogger().severe("Could not reload StrafeSMPCore configuration: " + error.getMessage());
                messages.send(sender, "reload.failed");
            }
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("items")) return items(sender, args);
        if (args.length > 0 && args[0].equalsIgnoreCase("recipes")) {
            var menus = ((StrafeSMPCore) plugin).getRecipeMenus();
            if (menus == null) { messages.send(sender, "module-disabled"); return true; }
            return menus.manage(sender, java.util.Arrays.copyOfRange(args, 1, args.length));
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("tiers")) return tiers(sender, args);
        if (args.length > 0 && args[0].equalsIgnoreCase("history")) return history(sender, args);
        sender.sendMessage("Usage: /strafe <items|recipes|banitems|pack|portals|cashnote|kitvoucher|ranktrials|claimables|reload|tiers|history>");
        return true;
    }

    private boolean items(CommandSender sender, String[] args) {
        if (!sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
        if (customItems == null || !customItems.enabled()) { messages.send(sender, "module-disabled"); return true; }
        if (args.length == 1) {
            if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return true; }
            customItems.openMenu(player);
            return true;
        }
        if (args[1].equalsIgnoreCase("resetcooldown")) {
            if (args.length > 3 || args.length == 2 && !(sender instanceof Player)) {
                messages.sendWithoutPrefix(sender, "custom-items.mole.reset-usage"); return true;
            }
            Player target = args.length == 3 ? Bukkit.getPlayerExact(args[2]) : (Player)sender;
            if (target == null) { messages.send(sender, "custom-items.player-not-found"); return true; }
            String name = target.getName();
            customItems.resetMolerCooldown(target).whenComplete((ignored, error) -> main(() ->
                messages.sendWithoutPrefix(sender, error == null ? "custom-items.mole.cooldown-reset" : "custom-items.mole.reset-failed", Map.of("player", name))));
            return true;
        }
        if (args.length < 3 || args.length > 4 || !args[1].equalsIgnoreCase("give")) {
            messages.send(sender, "custom-items.give-usage");
            return true;
        }
        String id = customItems.resolveItemId(args[2]);
        if (id == null) { messages.send(sender, "custom-items.unknown-item"); return true; }
        if (id.equals("molers_dream")) { messages.sendWithoutPrefix(sender, "custom-items.mole.gui-only"); return true; }
        Player target;
        if (args.length == 4) {
            target = Bukkit.getPlayerExact(args[3]);
            if (target == null) { messages.send(sender, "custom-items.player-not-found"); return true; }
        } else if (sender instanceof Player player) {
            target = player;
        } else {
            messages.send(sender, "custom-items.give-usage");
            return true;
        }
        if (!customItems.give(target, id)) { messages.send(sender, "custom-items.unknown-item"); return true; }
        if (!target.equals(sender)) {
            messages.send(sender, "custom-items.given", Map.of("item", customItems.itemName(id), "player", target.getName()));
        }
        return true;
    }

    private boolean tiers(CommandSender sender, String[] args) {
        if (!sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
        if (args.length == 2 && (args[1].equalsIgnoreCase("disable") || args[1].equalsIgnoreCase("enable"))) {
            var battles = ((StrafeSMPCore) plugin).getBattles();
            if (battles == null) { messages.send(sender, "module-disabled"); return true; }
            boolean enabled = args[1].equalsIgnoreCase("enable");
            battles.setQueuesEnabled(enabled).whenComplete((ignored, error) -> main(() -> {
                if (error == null) messages.send(sender, enabled ? "points.queues-enabled" : "points.queues-disabled");
                else {
                    messages.send(sender, "points.queue-switch-failed");
                    plugin.getLogger().log(java.util.logging.Level.SEVERE, "Could not save the tiers queue setting", error);
                }
            }));
            return true;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("arena"))
            return cerberooz.cerberooz.strafeSMPCore.battle.ArenaAdminCommand.execute(plugin, ((StrafeSMPCore) plugin).getBattles(), sender, args);
        if (args.length >= 2 && (args[1].equalsIgnoreCase("ban") || args[1].equalsIgnoreCase("unban"))) {
            return moderateTiers(sender, args);
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("reload")) args = new String[] {"tiers", "all", "refresh"};
        if (args.length == 3 && args[1].equalsIgnoreCase("team") && args[2].equalsIgnoreCase("push")) {
            teams.pushTeamRosters().whenComplete((count, error) -> main(() -> {
                if (error != null) sender.sendMessage("Could not queue team rosters: " + rootMessage(error));
                else sender.sendMessage("Queued " + count + " team roster(s) for the current API season. Delivery retries automatically if the API is unreachable; /strafe tiers queue shows progress.");
            }));
            return true;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("queue")) {
            if (args.length >= 3 && args[2].equalsIgnoreCase("raise")) {
                if (args.length < 8) {
                    sender.sendMessage("Usage: /strafe tiers queue raise <max-events> <max-bytes> <max-audit-entries> <max-audit-bytes> <reason>");
                    return true;
                }
                long maxEvents, maxBytes, maxAuditEntries, maxAuditBytes;
                try {
                    maxEvents = Long.parseLong(args[3]);
                    maxBytes = Long.parseLong(args[4]);
                    maxAuditEntries = Long.parseLong(args[5]);
                    maxAuditBytes = Long.parseLong(args[6]);
                } catch (NumberFormatException error) {
                    sender.sendMessage("Capacity limits must be whole numbers.");
                    return true;
                }
                String reason = String.join(" ", Arrays.copyOfRange(args, 7, args.length));
                PointsStore.CapacityLimits requested = new PointsStore.CapacityLimits(maxEvents, maxBytes, maxAuditEntries, maxAuditBytes);
                database.points().raiseCapacity(requested, sender.getName(), reason).whenComplete((limits, error) -> main(() -> {
                    if (error != null) sender.sendMessage("Points API capacity update failed: " + rootMessage(error));
                    else sender.sendMessage("Points API limits raised: " + limits.maxEvents() + " events / " + limits.maxBytes()
                        + " estimated bytes; audit " + limits.maxAuditEntries() + " entries / " + limits.maxAuditBytes() + " estimated bytes.");
                }));
                return true;
            }
            if (args.length >= 3 && (args[2].equalsIgnoreCase("retry") || args[2].equalsIgnoreCase("discard"))) {
                if (args.length < 5) {
                    sender.sendMessage("Usage: /strafe tiers queue <retry|discard> <event-id> <reason>");
                    return true;
                }
                UUID eventId;
                try { eventId = UUID.fromString(args[3]); }
                catch (IllegalArgumentException error) { sender.sendMessage("The event id must be a UUID."); return true; }
                String action = args[2].toLowerCase(Locale.ROOT);
                String reason = String.join(" ", Arrays.copyOfRange(args, 4, args.length));
                database.points().resolveDeadLetter(eventId, action, sender.getName(), reason).whenComplete((result, error) -> main(() -> {
                    if (error != null) sender.sendMessage("Points API queue resolution failed: " + rootMessage(error));
                    else sender.sendMessage("Points API event " + result.eventId() + " was " + result.action() + " with an audit entry.");
                }));
                return true;
            }
            if (args.length != 2) { sender.sendMessage("Usage: /strafe tiers queue [retry|discard <event-id> <reason>] [raise <events> <bytes> <audit-entries> <audit-bytes> <reason>]"); return true; }
            database.points().queueStatus().whenComplete((status, error) -> main(() -> {
                if (error != null) {
                    sender.sendMessage("Could not read points API queue: " + rootMessage(error));
                    return;
                }
                sender.sendMessage("Points API: " + (status.remoteEnabled() ? "enabled" : "disabled")
                    + "; outbox: " + status.pending() + " pending, " + status.dead() + " blocked, " + status.discarded() + " audited obsolete.");
                long oldestActiveAt = status.oldestActiveAt();
                if (oldestActiveAt > 0) {
                    long ageSeconds = Math.max(0L, (System.currentTimeMillis() - oldestActiveAt) / 1000L);
                    sender.sendMessage("Oldest active event: " + ageSeconds + " seconds.");
                }
                sender.sendMessage("Stored: " + status.storedEvents() + "/" + status.maxEvents() + " events, "
                    + status.storedBytes() + "/" + status.maxBytes() + " estimated bytes; resolution audit: "
                    + status.auditEntries() + "/" + status.maxAuditEntries() + " entries, "
                    + status.auditBytes() + "/" + status.maxAuditBytes() + " estimated bytes.");
                if (status.countersRepaired()) sender.sendMessage("Usage counters disagreed with stored rows and were rebuilt.");
                if (status.lastCapacityChangeBy() != null) sender.sendMessage("Last capacity change by " + status.lastCapacityChangeBy()
                    + " at " + java.time.Instant.ofEpochMilli(status.lastCapacityChangeAt())
                    + ": " + status.lastCapacityChangeReason());
                if (status.lastError() != null) sender.sendMessage("Last API error code: " + status.lastError());
                for (PointsStore.DeadLetter deadLetter : status.deadLetters()) {
                    long ageSeconds = Math.max(0L, (System.currentTimeMillis() - deadLetter.createdAt()) / 1000L);
                    sender.sendMessage("Blocked " + deadLetter.eventId() + " " + deadLetter.path() + " (" + deadLetter.lastError() + ", " + ageSeconds + "s old)");
                }
                if (status.dead() > status.deadLetters().size()) sender.sendMessage((status.dead() - status.deadLetters().size()) + " more blocked event(s); query the local points_api_outbox table for their IDs.");
            }));
            return true;
        }
        if (args.length != 3 || !(args[1].equalsIgnoreCase("solo") || args[1].equalsIgnoreCase("team") || args[1].equalsIgnoreCase("all"))
            || !args[2].equalsIgnoreCase("refresh")) {
            sender.sendMessage("Usage: /strafe tiers enable | disable | reload | <solo|team|all> refresh | team push | ban <player> | unban <player> | queue"); return true;
        }
        String kind = args[1].toLowerCase(Locale.ROOT);
        sender.sendMessage("Refreshing " + kind + " points from " + (database.points().remoteEnabled() ? "the points API" : "the local database") + "...");
        teams.refreshPoints(kind).whenComplete((ignored, error) -> main(() -> {
            if (error != null) {
                plugin.getLogger().warning("Could not refresh " + kind + " points: " + rootMessage(error));
                sender.sendMessage("Could not refresh " + kind + " points: " + rootMessage(error));
            } else {
                teams.refreshTierRankings().whenComplete((refreshed, moderationError) -> main(() -> {
                    if (moderationError != null) sender.sendMessage("Points refreshed, but moderation visibility could not be refreshed. Unverified players stay hidden until the API recovers.");
                    else sender.sendMessage("Refreshed " + kind + " points and updated the runtime rankings.");
                }));
            }
        }));
        return true;
    }

    private boolean moderateTiers(CommandSender sender, String[] args) {
        if (args.length != 3) { sender.sendMessage("Usage: /strafe tiers " + args[1].toLowerCase(Locale.ROOT) + " <player or UUID>"); return true; }
        AccountService accounts = ((StrafeSMPCore) plugin).getAccountService();
        if (accounts == null || !accounts.moderationReady()) {
            sender.sendMessage("Configure account.enabled, account.api and a separate account.api.moderation-key with tiers:moderate in database.yml before using this command.");
            return true;
        }
        String actor = sender.getName(), target = args[2];
        if (!pendingModeration.add(actor)) { sender.sendMessage("Your previous tiers moderation request is still pending."); return true; }
        UUID direct = null;
        if (target.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) direct = UUID.fromString(target);
        Player online = Bukkit.getPlayerExact(target);
        if (online != null) direct = online.getUniqueId();
        CompletableFuture<UUID> resolved;
        if (direct != null) resolved = CompletableFuture.completedFuture(direct);
        else resolved = accounts.findTierPlayer(target).thenApply(lookup -> {
            if (lookup.ambiguous() || lookup.matches().size() > 1) throw new IllegalStateException("That name belongs to multiple stored identities. Use the player's UUID.");
            if (lookup.matches().isEmpty()) throw new IllegalStateException("That player is unknown to the account API. Use a verified UUID for an offline player.");
            return lookup.matches().getFirst().playerId();
        });
        boolean banned = args[1].equalsIgnoreCase("ban");
        resolved.thenCompose(id -> accounts.setTierBanned(id, actor, banned)).whenComplete((result, error) -> main(() -> {
            pendingModeration.remove(actor);
            if (error != null) { sender.sendMessage("Tiers moderation failed: " + rootMessage(error) + ". The result may be uncertain after a network timeout; repeat the same action to confirm."); return; }
            String name = result.playerName() == null ? result.playerId().toString() : result.playerName();
            sender.sendMessage((result.changed() ? (banned ? "Banned " : "Unbanned ") : (banned ? "Already banned: " : "Already unbanned: ")) + name + " from duels and team battles.");
            if (!banned && result.tiersBanned()) sender.sendMessage("This identity remains blocked by another active Discord-associated ban.");
            // Invalidate first so a reply from before this operation cannot reopen eligibility.
            accounts.invalidateAndRefreshAccounts(List.of(result.playerId()));
            if (banned) ((StrafeSMPCore) plugin).getBattles().enforceTierBan(result.playerId());
            List<UUID> onlineIds = Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList();
            long revision = accounts.moderationRevision();
            accounts.getTierBanned(onlineIds).whenComplete((affected, statusError) -> main(() -> {
                if (statusError != null || revision != accounts.moderationRevision()) return;
                for (UUID id : affected) ((StrafeSMPCore) plugin).getBattles().enforceTierBan(id);
            }));
            teams.refreshTierRankings().exceptionally(refreshError -> null);
        }));
        return true;
    }

    private boolean history(CommandSender sender, String[] args) {
        if (!sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
        if (args.length < 3 || !args[args.length - 1].equalsIgnoreCase("clear")) {
            messages.send(sender, "history.usage"); return true;
        }
        String kind = args[1].toLowerCase(Locale.ROOT);
        TeamService.HistoryScope scope = switch (kind) {
            case "team" -> TeamService.HistoryScope.TEAM;
            case "player", "solo" -> TeamService.HistoryScope.PLAYER;
            case "all" -> TeamService.HistoryScope.ALL;
            default -> null;
        };
        if (scope == null || scope == TeamService.HistoryScope.ALL && args.length != 3) {
            messages.send(sender, "history.usage"); return true;
        }
        String target = args.length == 3 ? "all" : String.join(" ", Arrays.copyOfRange(args, 2, args.length - 1));
        if (target.isBlank()) { messages.send(sender, "history.usage"); return true; }
        UUID targetId = null;
        if (!target.equalsIgnoreCase("all")) {
            if (scope == TeamService.HistoryScope.TEAM) {
                Team found = teams.find(target);
                if (found != null) targetId = found.id();
            } else targetId = teams.knownPlayerId(target);
            if (targetId == null) { messages.send(sender, "history.target-not-found"); return true; }
        }
        teams.clearHistory(scope, targetId).whenComplete((result, error) -> main(() -> {
            if (error != null) {
                plugin.getLogger().warning("Could not clear battle history: " + rootMessage(error));
                messages.send(sender, "history.failed");
            } else {
                messages.send(sender, "history.cleared", Map.of("team_battles", result.teamBattles(), "solo_battles", result.soloBattles()));
            }
        }));
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if(args.length>=2&&args[0].equalsIgnoreCase("rtpq")) {var module=((StrafeSMPCore)plugin).getRtpq();return module==null?List.of():module.onTabComplete(sender,command,alias,args);}
        if (args.length >= 2 && args[0].equalsIgnoreCase("region")) {
            var module = ((StrafeSMPCore) plugin).getRegionPlus();
            return module == null ? List.of() : module.complete(sender, args);
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("pack")) {
            var editor = ((StrafeSMPCore) plugin).getPackEditor();
            return editor == null ? List.of() : editor.complete(sender, args);
        }
        if (args.length > 1 && cerberooz.cerberooz.strafeSMPCore.claimables.Claimables.commandName(args[0])) {
            var module = ((StrafeSMPCore) plugin).getClaimables();
            return module == null ? List.of() : module.complete(sender, args);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("banitems"))
            return cerberooz.cerberooz.strafeSMPCore.module.BanItemsModule.admin(sender) ? matching(List.of("reload"), args[1]) : List.of();
        if (args.length >= 2 && args[0].equalsIgnoreCase("portals")) {
            var module = ((StrafeSMPCore) plugin).getCommandPortals();
            return module == null ? List.of() : module.complete(sender, args);
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("recipes")) {
            var menus = ((StrafeSMPCore) plugin).getRecipeMenus();
            return menus == null ? List.of() : menus.completeManagement(sender, java.util.Arrays.copyOfRange(args, 1, args.length));
        }
        if (args.length == 1) {
            List<String> roots = (sender.hasPermission("strafesmpcore.admin")
            ? List.of("items", "recipes", "banitems", "pack", "portals", "cashnote", "kitvoucher", "ranktrials", "claimables", "reload", "tiers", "history")
            : cerberooz.cerberooz.strafeSMPCore.claimables.Claimables.admin(sender) ? List.of("cashnote", "kitvoucher", "ranktrials", "claimables")
            : cerberooz.cerberooz.strafeSMPCore.module.BanItemsModule.admin(sender) ? List.of("banitems")
            : sender.hasPermission("strafesmpcore.recipes.admin") ? List.of("recipes") : List.<String>of());
            List<String> permitted = new java.util.ArrayList<>(roots);
            if (sender.hasPermission("strafe.region.admin")) permitted.add("region");
            if(sender.hasPermission("strafesmpcore.rtpq.admin")||sender.hasPermission("strafesmpcore.admin"))permitted.add("rtpq");
            return matching(permitted, args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("items") && sender.hasPermission("strafesmpcore.admin"))
            return matching(List.of("give", "resetcooldown"), args[1]);
        if (args.length == 3 && args[0].equalsIgnoreCase("items") && args[1].equalsIgnoreCase("resetcooldown") && sender.hasPermission("strafesmpcore.admin"))
            return Bukkit.getOnlinePlayers().stream().map(Player::getName).filter(name -> name.toLowerCase(Locale.ROOT).startsWith(args[2].toLowerCase(Locale.ROOT))).toList();
        if (args.length == 3 && args[0].equalsIgnoreCase("items") && args[1].equalsIgnoreCase("give") && sender.hasPermission("strafesmpcore.admin"))
            return matching(List.of("pickaxe", "sword", "hoe"), args[2]);
        if (args.length == 4 && args[0].equalsIgnoreCase("items") && args[1].equalsIgnoreCase("give") && sender.hasPermission("strafesmpcore.admin"))
            return Bukkit.getOnlinePlayers().stream().map(Player::getName).filter(name -> name.toLowerCase(Locale.ROOT).startsWith(args[3].toLowerCase(Locale.ROOT))).toList();
        if (!sender.hasPermission("strafesmpcore.admin")) return List.of();
        if (args.length == 2 && args[0].equalsIgnoreCase("tiers")) return matching(List.of("enable", "disable", "reload", "ban", "unban", "team", "solo", "all", "queue", "arena"), args[1]);
        if (args.length == 3 && args[0].equalsIgnoreCase("tiers") && args[1].equalsIgnoreCase("arena"))
            return matching(List.of("list", "show", "enable", "disable"), args[2]);
        if (args.length == 4 && args[0].equalsIgnoreCase("tiers") && args[1].equalsIgnoreCase("arena")
                && List.of("show", "enable", "disable").contains(args[2].toLowerCase(Locale.ROOT)))
            return ((StrafeSMPCore) plugin).getBattles().arenaCells().cells().stream().map(c -> c.id())
                    .filter(id -> id.startsWith(args[3].toLowerCase(Locale.ROOT))).toList();
        if (args.length == 3 && args[0].equalsIgnoreCase("tiers") && (args[1].equalsIgnoreCase("ban") || args[1].equalsIgnoreCase("unban")))
            return teams.knownPlayerNames().stream().filter(name -> name.toLowerCase(Locale.ROOT).startsWith(args[2].toLowerCase(Locale.ROOT))).toList();
        if (args.length == 3 && args[0].equalsIgnoreCase("tiers") && args[1].equalsIgnoreCase("queue"))
            return matching(List.of("retry", "discard", "raise"), args[2]);
        if (args.length == 3 && args[0].equalsIgnoreCase("tiers")
            && args[1].equalsIgnoreCase("team")) return matching(List.of("refresh", "push"), args[2]);
        if (args.length == 3 && args[0].equalsIgnoreCase("tiers")
            && List.of("team", "solo", "all").contains(args[1].toLowerCase(Locale.ROOT))) return matching(List.of("refresh"), args[2]);
        if (args.length == 2 && args[0].equalsIgnoreCase("history")) return matching(List.of("team", "player", "all"), args[1]);
        if (args.length >= 3 && args[0].equalsIgnoreCase("history")) {
            if (args[1].equalsIgnoreCase("all"))
                return args.length == 3 ? matching(List.of("clear"), args[2]) : List.of();
            boolean team = args[1].equalsIgnoreCase("team");
            if (!team && !args[1].equalsIgnoreCase("player") && !args[1].equalsIgnoreCase("solo")) return List.of();
            String prior = String.join(" ", Arrays.copyOfRange(args, 2, args.length - 1));
            String typed = args[args.length - 1];
            if (args.length == 3 && "clear".startsWith(typed.toLowerCase(Locale.ROOT)))
                return List.of("clear");
            if (args.length >= 4 && validTarget(team, prior)) return matching(List.of("clear"), typed);
            List<String> names = team ? teams.all().stream().map(Team::name).map(TeamFormatting::plain).toList() : teams.knownPlayerNames();
            String prefix = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).toLowerCase(Locale.ROOT);
            return java.util.stream.Stream.concat(List.of("all").stream(), names.stream())
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                .map(name -> name.substring(name.lastIndexOf(' ') + 1)).distinct().toList();
        }
        return List.of();
    }

    private boolean validTarget(boolean team, String text) {
        return text.equalsIgnoreCase("all") || (team ? teams.find(text) != null : teams.knownPlayerId(text) != null);
    }

    private static List<String> matching(List<String> options, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.startsWith(lower)).toList();
    }

    private void main(Runnable action) {
        if (!plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) action.run();
        else Bukkit.getScheduler().runTask(plugin, action);
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        return cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
    }
}
