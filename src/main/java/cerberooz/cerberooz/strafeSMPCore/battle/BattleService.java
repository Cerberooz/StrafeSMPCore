package cerberooz.cerberooz.strafeSMPCore.battle;

import cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodies;
import cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodyProtection;
import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountApiClient.AccountSnapshot;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountService;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsStore;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.team.TeamFormatting;
import cerberooz.cerberooz.strafeSMPCore.team.FriendlyFireRegions;
import cerberooz.cerberooz.strafeSMPCore.team.MatchRating;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import io.papermc.paper.event.entity.EntityMoveEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class BattleService implements Listener {
    private static final int[] REQUEST_SLOTS = {11, 12, 13, 14, 15, 20, 21, 22, 23, 24, 29, 30, 31, 32, 33, 38, 39, 40, 41, 42};
    private static final long TICKS_PER_SECOND = 20L;
    private static final long BORDER_DAMAGE_INTERVAL_TICKS = TICKS_PER_SECOND;
    private static final long BORDER_DAMAGE_INCREASE_TICKS = 3L * TICKS_PER_SECOND;
    private static final double FLOOR_WARNING_DISTANCE = 4.0;
    private static final Particle.DustOptions FLOOR_DUST = new Particle.DustOptions(Color.RED, 1.2f);
    private static final Title FLOOR_WARNING = Title.title(
        Component.text("⚠ Border Shrinking ⚠", NamedTextColor.RED),
        Component.text("You will be teleported back to the surface", NamedTextColor.YELLOW),
        Title.Times.times(Duration.ZERO, Duration.ofSeconds(2), Duration.ofMillis(350)));
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final FriendlyFireRegions friendlyFireRegions;
    private final Messages messages;
    private final AccountService accounts;
    private final BattleRecovery recovery;
    private final PvPManagerBridge combatTags;
    private final ArenaCellService arenaCells;
    private final MatchDeathBarrels deathBarrels;
    private final Set<UUID> shortageNotified = new HashSet<>();
    private volatile boolean stopping;
    private final Map<UUID, LinkedHashMap<UUID, PracticeRequest>> incomingRequests = new HashMap<>();
    private final Map<UUID, Queued> queue = new LinkedHashMap<>();
    private final Map<UUID, RosterDraft> rosterDrafts = new HashMap<>();
    private final Map<UUID, Match> byTeam = new HashMap<>();
    private final Map<UUID, Match> reservedTeams = new HashMap<>();
    private final Map<UUID, Match> byPlayer = new HashMap<>();
    private final Set<Match> activeMatches = new HashSet<>();
    private record FriendlyRequest(UUID target, long expiresAt) {}
    private final Map<UUID, FriendlyRequest> friendlyRequests = new HashMap<>();

    private final Map<UUID, Queued> soloQueue = new LinkedHashMap<>();
    private final Map<UUID, UUID> pendingSoloQueueRequests = new HashMap<>();
    private final Map<UUID, SpectatorSession> spectators = new HashMap<>();
    private final Set<UUID> restoringStates = new HashSet<>();
    private final Map<UUID, UUID> pendingSpectatorEntries = new HashMap<>();
    private final Set<UUID> cancelledSpectatorEntries = new HashSet<>();
    private final Map<UUID, RecoveryAttempt> recoveryAttempts = new HashMap<>();
    private final Map<UUID, Long> nextRecoveryAttemptAt = new HashMap<>();
    private final Set<UUID> pendingBattleEntries = new HashSet<>();
    private final Map<UUID, Long> proxyTransferLeases = new HashMap<>();
    private final Map<UUID, Long> accountChangeLeases = new HashMap<>();
    private final Set<UUID> pendingAccountChecks = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingCompetitiveRegionChecks = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingRosterOpens = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingMatchAccountChecks = new HashSet<>();
    private final Set<UUID> pendingMatchRegionClaims = new HashSet<>();
    private final Set<UUID> teleports = new HashSet<>();
    private final Map<UUID, Location> lastSafeLocations = new HashMap<>();
    private final Set<UUID> rewindingVehicles = new HashSet<>();
    private final Set<UUID> combatBodySurfaceTeleports = new HashSet<>();
    private BukkitTask ticker;
    private BukkitTask recoveryTask;
    private final MatchTabs matchTabs;
    private Map<UUID, Integer> tabTeamRanks = Map.of(), tabSoloRanks = Map.of();
    private List<Map.Entry<UUID, TeamService.SoloStats>> tabSoloRankSource;
    private long nextTabRankRefresh;
    private long nextTierBanStatusPollAt;
    private boolean tierBanStatusPollInFlight;
    private long nextGuiUpdate;
    private long queueRevision;
    private CompletableFuture<SoloPlan> soloPlan;
    private long nextSoloQueueAnnouncementAt, nextTeamQueueAnnouncementAt;
    private final QueueSettingsWriter queueSettings = new QueueSettingsWriter();
    private boolean queueSettingSaving;
    private Set<Material> disabledMatchBlocks = Set.of(Material.ENDER_CHEST);
    private List<List<String>> matchCommandWhitelist = List.of();
    private List<List<String>> matchCommandBlacklist = List.of();
    private boolean matchCommandBlacklistMode;

    public BattleService(JavaPlugin plugin, TeamService teams, Messages messages) {
        this.plugin = plugin; this.teams = teams; this.messages = messages;
        this.friendlyFireRegions = plugin instanceof StrafeSMPCore core && core.getFriendlyFireRegions() != null
            ? core.getFriendlyFireRegions() : FriendlyFireRegions.disabled();
        this.accounts = plugin instanceof StrafeSMPCore core ? core.getAccountService() : null;
        this.recovery = new BattleRecovery(plugin);
        this.combatTags = new PvPManagerBridge(plugin);
        this.arenaCells = new ArenaCellService(plugin);
        this.deathBarrels = new MatchDeathBarrels(plugin);
        this.matchTabs = new MatchTabs(plugin, this::matchTabViews);
    }

    public void start() {
        loadDisabledMatchBlocks();
        loadMatchCommandWhitelist();
        arenaCells.start();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, TICKS_PER_SECOND, TICKS_PER_SECOND);
        recoveryTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tickRecoveryAndSpectators, 1L, 1L);
        for (Player online : Bukkit.getOnlinePlayers()) recoverIfNeeded(online);
        matchTabs.start();
    }

    private void loadDisabledMatchBlocks() {
        List<String> configured = plugin.getConfig().contains("battles.disabled-blocks")
            ? plugin.getConfig().getStringList("battles.disabled-blocks") : List.of("ENDER_CHEST");
        Set<Material> materials = EnumSet.noneOf(Material.class);
        for (String name : configured) {
            Material material = Material.matchMaterial(name);
            if (material != null && material.isBlock() && !material.isAir()) materials.add(material);
            else plugin.getLogger().warning("Ignoring invalid battles.disabled-blocks material: " + name);
        }
        if (plugin.getConfig().getBoolean("battles.disable-shulker-boxes", true)) {
            for (Material material : Material.values()) {
                if (material == Material.SHULKER_BOX || material.name().endsWith("_SHULKER_BOX")) materials.add(material);
            }
        }
        disabledMatchBlocks = Set.copyOf(materials);
    }

    private boolean matchBlocksRestricted(Player player) {
        Match match = byPlayer.get(player.getUniqueId());
        return matchCommandsRestricted(player) && match.status != MatchStatus.LOOT;
    }

    private boolean matchCommandsRestricted(Player player) {
        Match match = byPlayer.get(player.getUniqueId());
        return match != null && !match.finished && match.participants.contains(player.getUniqueId())
            && (match.status == MatchStatus.PREPARING || match.status == MatchStatus.ACTIVE || match.status == MatchStatus.LOOT)
            && isInBattleArea(match, player);
    }

    private void loadMatchCommandWhitelist() {
        matchCommandWhitelist = loadMatchCommandRules("command-whitelist");
        matchCommandBlacklist = loadMatchCommandRules("command-blacklist");
        matchCommandBlacklistMode = plugin.getConfig().getBoolean("battles.blacklist", false);
    }

    private List<List<String>> loadMatchCommandRules(String key) {
        return plugin.getConfig().getStringList("battles." + key).stream()
            .map(BattleService::commandTokens).filter(tokens -> !tokens.isEmpty()).distinct().toList();
    }

    private static List<String> commandTokens(String input) {
        String normalized = input.strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("/")) normalized = normalized.substring(1).stripLeading();
        return normalized.isEmpty() ? List.of() : List.of(normalized.split("\\s+"));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMatchCommand(PlayerCommandPreprocessEvent event) {
        if (!matchCommandsRestricted(event.getPlayer())) return;
        List<String> tokens = commandTokens(event.getMessage());
        if (tokens.isEmpty()) return;
        var commands = plugin.getServer().getCommandMap();
        var resolved = commands.getCommand(tokens.getFirst());
        if (resolved instanceof org.bukkit.command.PluginCommand owned && owned.getPlugin() == plugin) {
            String name = owned.getName().toLowerCase(Locale.ROOT);
            if (name.equals("match") || name.equals("duels") || name.equals("duel")
                    || name.equals("team") && tokens.size() > 1 && (tokens.get(1).equals("battle")
                        || tokens.get(1).equals("echest") && canUseTeamStorage(event.getPlayer().getUniqueId()))) return;
        }
        if (matchesCommandRule(tokens, matchCommandWhitelist, commands, resolved)) return;
        if (matchCommandBlacklistMode && !matchesCommandRule(tokens, matchCommandBlacklist, commands, resolved)) return;
        event.setCancelled(true);
        messages.send(event.getPlayer(), "battle.command-blocked");
    }

    private static boolean matchesCommandRule(List<String> tokens, List<List<String>> rules,
            org.bukkit.command.CommandMap commands, org.bukkit.command.Command resolved) {
        for (List<String> allowed : rules) {
            if (tokens.size() < allowed.size()) continue;
            // Resolve aliases and namespaces to the actual registered command, not just its short name.
            if (!tokens.getFirst().equals(allowed.getFirst())
                    && (resolved == null || resolved != commands.getCommand(allowed.getFirst()))) continue;
            if (tokens.subList(1, allowed.size()).equals(allowed.subList(1, allowed.size()))) return true;
        }
        return false;
    }

    public void shutdown() {
        stopping = true;
        if (soloPlan != null) { soloPlan.cancel(false); soloPlan = null; }
        proxyTransferLeases.clear();
        friendlyRequests.clear();
        queueSettings.close();
        arenaCells.close(); // Dirty leases remain durable; restart resumes the full reset.
        matchTabs.close();
        if (ticker != null) ticker.cancel();
        if (recoveryTask != null) recoveryTask.cancel();
        try {
            for (UUID id : pendingSpectatorEntries.keySet()) recovery.clearAsync(id);
            pendingSpectatorEntries.clear(); cancelledSpectatorEntries.clear();
            for (Map.Entry<UUID, SpectatorSession> entry : new HashMap<>(spectators).entrySet()) {
                Player player = Bukkit.getPlayer(entry.getKey());
                entry.getValue().returning = true;
                if (player != null) restoreSpectatorSynchronously(player, entry.getValue(), false);
            }
            spectators.clear();
            for (Match match : new HashSet<>(activeMatches)) {
                if (match.status == MatchStatus.PREPARING && match.regionClaimConfirmed) {
                    logCompetitiveClaimReview(match, "The server shut down after the API committed this match's participant assignment but before combat started.");
                } else if (match.status == MatchStatus.PREPARING && match.regionClaimRequested && !match.regionClaimRejected) {
                    logCompetitiveClaimReview(match, "The server shut down while region authorization was pending; the API may have committed the participant assignment.");
                }
                clearUnenteredSnapshots(match);
                for (UUID id : new HashSet<>(match.enteredParticipants)) {
                    Player player = Bukkit.getPlayer(id);
                    if (player != null) restoreSynchronously(player);
                }
                release(match);
            }
            for (RecoveryAttempt request : new ArrayList<>(recoveryAttempts.values())) {
                if (request.player.isOnline() && recovery.hasPending(request.player.getUniqueId())) restoreSynchronously(request.player);
            }
        } finally {
            recoveryAttempts.clear(); pendingBattleEntries.clear();
            pendingCompetitiveRegionChecks.clear(); pendingMatchRegionClaims.clear();
            recovery.close();
        }
    }

    /** Applies live battle privacy settings after /strafe reload. */
    public void reloadConfiguration() throws Exception {
        loadDisabledMatchBlocks();
        loadMatchCommandWhitelist();
        if (!queuesEnabled()) clearWaitingQueues();
        arenaCells.reload();
        matchTabs.reload();
        nextTabRankRefresh = 0;
        for (Map.Entry<UUID, SpectatorSession> entry : new HashMap<>(spectators).entrySet()) {
            if (!entry.getValue().administrative && !spectatorsAllowed(entry.getValue().match)) {
                Player player = Bukkit.getPlayer(entry.getKey());
                if (player != null) beginSpectatorReturn(player, entry.getValue(), false);
                else spectators.remove(entry.getKey(), entry.getValue());
            }
        }
    }

    public boolean queuesEnabled() {
        return plugin.getConfig().getBoolean("battles.queue.enabled", true);
    }

    /** Main-thread reload exclusion while the worker replaces config.yml. */
    public boolean configurationSavePending() { return queueSettingSaving; }

    /** Persists the queue switch without interrupting matches or practice requests. */
    public CompletableFuture<Void> setQueuesEnabled(boolean enabled) {
        if (stopping || queueSettingSaving) return CompletableFuture.failedFuture(
            new IllegalStateException("A queue setting is already saving, or the plugin is stopping"));
        queueSettingSaving = true;
        CompletableFuture<Void> applied = new CompletableFuture<>();
        CompletableFuture<Void> saved;
        try { saved = queueSettings.save(plugin.getDataFolder().toPath().resolve("config.yml"), plugin.getConfig().saveToString(), enabled); }
        catch (RuntimeException error) { queueSettingSaving = false; return CompletableFuture.failedFuture(error); }
        saved.whenComplete((ignored, error) -> {
                if (stopping || !plugin.isEnabled()) { applied.completeExceptionally(new IllegalStateException("Plugin stopped before queue setting was applied", error)); return; }
                try {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        queueSettingSaving = false;
                        if (error != null) { applied.completeExceptionally(error); return; }
                        if (stopping) { applied.completeExceptionally(new IllegalStateException("Plugin is stopping")); return; }
                        plugin.getConfig().set("battles.queue.enabled", enabled);
                        if (!enabled) clearWaitingQueues();
                        refreshAllBattleMenus();
                        applied.complete(null);
                    });
                } catch (RuntimeException shutdown) { applied.completeExceptionally(shutdown); }
            });
        return applied;
    }

    private boolean queueEntryAllowed(Player player) {
        if (queuesEnabled()) return true;
        messages.send(player, "battle.queues-disabled");
        return false;
    }

    private void clearWaitingQueues() {
        queueRevision++; // Invalidate account checks that began before queues were disabled.
        Set<UUID> notify = new HashSet<>(soloQueue.keySet());
        notify.addAll(pendingSoloQueueRequests.keySet());
        for (var entry : queue.entrySet()) {
            notify.addAll(entry.getValue().roster);
            Team team = teams.byId(entry.getKey());
            if (team != null) team.members().keySet().stream().filter(team::hasPermission).forEach(notify::add);
        }
        Set<UUID> cancelledDrafts = new HashSet<>();
        rosterDrafts.values().removeIf(draft -> {
            if (draft.purpose != DraftPurpose.RANKED_QUEUE) return false;
            notify.add(draft.initiator);
            cancelledDrafts.add(draft.id);
            return true;
        });
        queue.clear();
        soloQueue.clear();
        pendingSoloQueueRequests.clear();
        for (Player player : Bukkit.getOnlinePlayers()) {
            Inventory top = player.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof BattleMenu menu && menu.type == MenuType.ROSTER_DRAFT && cancelledDrafts.contains(menu.matchId)) player.closeInventory();
            if (notify.contains(player.getUniqueId())) messages.send(player, "battle.queues-disabled");
        }
        refreshAllBattleMenus();
    }

    public MatchStatus status(Team team) {
        if (team == null) return MatchStatus.IDLE;
        if (queue.containsKey(team.id())) return MatchStatus.QUEUED;
        Match match = byTeam.get(team.id());
        if (match != null) return match.status;
        if (reservedTeams.containsKey(team.id())) return MatchStatus.PLAYER_BUSY;
        return MatchStatus.IDLE;
    }

    public boolean canChangeRoster(Team team) {
        return team != null && !teams.rosterChangePending(team) && !teams.teamResultPending(team.id())
            && !byTeam.containsKey(team.id()) && !reservedTeams.containsKey(team.id())
            && team.members().keySet().stream().noneMatch(byPlayer::containsKey)
            && team.members().keySet().stream().noneMatch(this::accountUpdateLeaseActive);
    }

    /** A membership edit locks its target, not unrelated teammates. */
    public boolean canChangeTeamMember(Team team, UUID playerId) {
        return team != null && !teams.rosterChangePending(team) && canChangeMembership(playerId);
    }

    private boolean inTeamQueue(UUID playerId) {
        Team team = teams.byPlayer(playerId);
        Queued queued = team == null ? null : queue.get(team.id());
        return queued != null && queued.roster.contains(playerId);
    }

    /** Candidates are reserved until the final roster has been selected. */
    private boolean awaitingTeamSelection(UUID playerId) {
        Team team = teams.byPlayer(playerId);
        Match match = team == null ? null : byTeam.get(team.id());
        return match != null && match.rosterRequired.containsKey(team.id())
            && match.candidates.getOrDefault(team.id(), List.of()).stream().anyMatch(player -> player.getUniqueId().equals(playerId));
    }

    /** Waiting queues, teammates' matches and a winner's loot phase do not lock storage. */
    public boolean canUseTeamStorage(UUID playerId) {
        if (pendingBattleEntries.contains(playerId) || spectators.containsKey(playerId) || restoringStates.contains(playerId)) return false;
        Match match = byPlayer.get(playerId);
        if (match == null) return !recovery.hasPending(playerId);
        Player player = Bukkit.getPlayer(playerId);
        return !match.finished && player != null && match.participants.contains(playerId) && isProtectedWinner(match, player);
    }

    /** Leaving is independent of teammates' solo queues and matches. */
    public boolean canLeaveTeam(UUID playerId) {
        Team team = teams.byPlayer(playerId);
        return team != null && canChangeMembership(playerId);
    }

    /** Called on the main thread after the membership transaction succeeds. */
    public void onTeamMemberLeft(Team team, UUID playerId) {
        // Solo waiting time and pending solo requests are independent of leaving this team.
        cancelConflictingTeamQueues(playerId, "battle.queue-roster-left");
        RosterDraft draft = rosterDrafts.get(team.id());
        if (draft != null) {
            draft.activeRoster.remove(playerId);
            draft.candidates.remove(playerId);
            if (draft.initiator.equals(playerId)) rosterDrafts.remove(team.id(), draft);
        }
        Match match = byTeam.get(team.id());
        if (match != null && !match.participants.contains(playerId)) {
            List<Player> candidates = match.candidates.get(team.id());
            if (candidates != null) candidates.removeIf(candidate -> candidate.getUniqueId().equals(playerId));
        }
        refreshOpenMenus(team.id());
    }

    /** Runs only after a successful membership commit. Failed edits preserve queues. */
    public void onTeamMembershipChanged(UUID playerId) {
        cancelWaitingQueues(playerId, "battle.queue-roster-left");
    }

    public void onTeamStructureChanged(Team team) {
        cancelTeamQueue(team.id(), "battle.queue-cancelled");
        for (UUID member : team.members().keySet()) cancelWaitingQueues(member, "battle.queue-cancelled");
        rosterDrafts.remove(team.id());
        rosterDrafts.values().removeIf(draft -> team.id().equals(draft.targetTeamId));
        for (var requests : incomingRequests.values()) {
            requests.values().removeIf(request -> {
                if (!request.sourceTeam.equals(team.id()) && !request.targetTeam.equals(team.id())) return false;
                Team other = teams.byId(request.sourceTeam.equals(team.id()) ? request.targetTeam : request.sourceTeam);
                if (other != null) {
                    notifyLeaders(other, "battle.request-expired", Map.of());
                    refreshOpenMenus(other.id());
                }
                return true;
            });
        }
        incomingRequests.values().removeIf(Map::isEmpty);
        refreshOpenMenus(team.id());
    }

    private void cancelSoloQueueEntry(UUID playerId) {
        boolean cancelled = pendingSoloQueueRequests.remove(playerId) != null;
        cancelled |= soloQueue.remove(playerId) != null;
        if (!cancelled) return;
        Player player = Bukkit.getPlayer(playerId);
        if (player != null) {
            messages.send(player, "battle.solo-queue-cancelled");
            refreshSoloMenu(player);
        }
    }

    private void cancelTeamQueue(UUID teamId, String messageKey) {
        Queued queued = queue.remove(teamId);
        if (queued == null) return;
        Set<UUID> recipients = new HashSet<>(queued.roster);
        Team team = teams.byId(teamId);
        if (team != null) recipients.addAll(team.members().keySet());
        for (UUID id : recipients) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) messages.send(player, messageKey);
        }
        refreshOpenMenus(teamId);
    }

    private void cancelConflictingTeamQueues(UUID playerId, String messageKey) {
        for (var entry : new ArrayList<>(queue.entrySet())) {
            if (entry.getValue().roster.contains(playerId)) cancelTeamQueue(entry.getKey(), messageKey);
        }
    }

    private void cancelWaitingQueues(UUID playerId, String teamMessageKey) {
        cancelSoloQueueEntry(playerId);
        cancelConflictingTeamQueues(playerId, teamMessageKey);
    }

    /** Main-thread visibility policy for client team markers; never exposes other match sides. */
    public List<UUID> teamViewMembers(Player viewer) {
        UUID id = viewer.getUniqueId();
        if (!viewer.isOnline() || viewer.isDead() || viewer.getGameMode() == GameMode.SPECTATOR
            || spectators.containsKey(id) || recoveryAttempts.containsKey(id) || pendingBattleEntries.contains(id)) return List.of();
        Match match = byPlayer.get(id);
        if (match != null) {
            if (match.solo || match.finished || match.status != MatchStatus.ACTIVE || !teamViewFighter(match, viewer)) return List.of();
            Team side = teamFor(match, id);
            if (side == null) return List.of();
            return match.participants.stream().filter(other -> !other.equals(id))
                .filter(other -> { Team otherSide = teamFor(match, other); return otherSide != null && otherSide.id().equals(side.id()); })
                .filter(other -> { Player player = Bukkit.getPlayer(other); return player != null && teamViewFighter(match, player); }).toList();
        }
        // Returning players and visitors in the arena world must not receive survival markers.
        if (inBattleWorld(viewer.getLocation())) return List.of();
        Team team = teams.byPlayer(id);
        if (team == null) return List.of();
        return team.members().keySet().stream().filter(other -> !other.equals(id))
            .filter(other -> !byPlayer.containsKey(other) && !spectators.containsKey(other)
                && !pendingBattleEntries.contains(other) && !recoveryAttempts.containsKey(other))
            .filter(other -> { Player player = Bukkit.getPlayer(other); return player != null && !inBattleWorld(player.getLocation()); }).toList();
    }

    private boolean teamViewFighter(Match match, Player player) {
        UUID id = player.getUniqueId();
        return player.isOnline() && !player.isDead() && player.getGameMode() != GameMode.SPECTATOR
            && byPlayer.get(id) == match && match.enteredParticipants.contains(id) && match.states.containsKey(id)
            && !match.eliminated.contains(id) && !match.disconnected.containsKey(id)
            && !match.returningParticipants.contains(id) && !recoveryAttempts.containsKey(id)
            && isInBattleArea(match, player);
    }

    /** Companion API: main-thread-only, short activity admission fence, never changes combat tags. */
    public String proxyTransferStatus(UUID id, boolean emergency) {
        if (!Bukkit.isPrimaryThread() || stopping || !plugin.isEnabled()) return "busy";
        Player player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline() || player.isDead()) return "busy";
        if (accountUpdateLeaseActive(id) || claimableBusy(id)) return "account-busy";
        if (!emergency && (accountChangeBusyWithoutProxyLease(id) || spectators.containsKey(id)
            || pendingSpectatorEntries.containsKey(id) || recoveryAttempts.containsKey(id) || recovery.hasPending(id)
            || combatTags.inCombat(player))) return "busy";
        proxyTransferLeases.put(id, System.currentTimeMillis() + 5_000);
        return "allowed";
    }

    public void releaseProxyTransfer(UUID id) { if (Bukkit.isPrimaryThread()) proxyTransferLeases.remove(id); }

    private boolean proxyTransferLeaseActive(UUID id) {
        Long until = proxyTransferLeases.get(id);
        if (until == null) return false;
        if (until > System.currentTimeMillis()) return true;
        proxyTransferLeases.remove(id); return false;
    }

    private CombatBodies combatBodies() {
        return plugin instanceof StrafeSMPCore core?core.getCombatBodies():null;
    }
    public UUID combatBodyMatch(UUID player) {
        Match match=byPlayer.get(player);
        return match!=null&&match.status==MatchStatus.ACTIVE&&!match.finished&&!match.eliminated.contains(player)?match.id:null;
    }
    public boolean canLeaveCombatBody(Player player,UUID match){
        UUID id=player.getUniqueId();
        if(spectators.containsKey(id)||pendingSpectatorEntries.containsKey(id)||pendingBattleEntries.contains(id))return false;
        if(match!=null){
            Match active=byPlayer.get(id);
            return active!=null&&active.id.equals(match)&&isInBattleArea(active,player);
        }
        return !byPlayer.containsKey(id)&&!inBattleWorld(player.getLocation());
    }
    public boolean canAidCombatBody(UUID owner,Player helper,Location body){
        UUID id=helper.getUniqueId();
        if(spectators.containsKey(id)||pendingSpectatorEntries.containsKey(id))return false;
        Match match=byPlayer.get(owner);
        if(match==null)return !byPlayer.containsKey(id);
        return match.status==MatchStatus.ACTIVE&&!match.finished&&byPlayer.get(id)==match
            &&!match.eliminated.contains(id)&&isInBattleArea(match,helper)&&insideArena(match,body);
    }
    public void combatBodyReconnected(UUID id,UUID expectedMatch){
        Match match=byPlayer.get(id);if(match==null||!match.id.equals(expectedMatch)||match.status!=MatchStatus.ACTIVE||match.eliminated.contains(id))return;
        match.disconnected.remove(id);match.disconnectedNames.remove(id);
    }
    public void tickCombatBodyBorder(UUID id,org.bukkit.entity.LivingEntity body){
        Match match=byPlayer.get(id);
        if(stopping||!plugin.isEnabled()||match==null||match.finished||match.status!=MatchStatus.ACTIVE||match.eliminated.contains(id)
            ||!match.borderShrinking||match.border==null||!body.isValid()||body.isDead()||!body.getWorld().equals(match.world))return;
        long now=Integer.toUnsignedLong(Bukkit.getCurrentTick());
        if (match.floor != null) {
            Location location = body.getLocation();
            double floorY = match.floor.height(borderShrinkProgress(match, now));
            Location surface = location.getY() <= floorY ? match.floor.rescueLocation(location, floorY) : null;
            if (surface != null) {
                UUID entityId = body.getUniqueId();
                combatBodySurfaceTeleports.add(entityId);
                try {
                    if (body.teleport(surface)) {
                        body.setVelocity(new Vector());
                        body.setFallDistance(0);
                    }
                } finally {
                    combatBodySurfaceTeleports.remove(entityId);
                }
            }
        }
        if (match.finished || match.status != MatchStatus.ACTIVE || !body.isValid() || body.isDead()) return;
        if(isInsideShrinkingBorder(match,body.getLocation())){match.outsideSinceTick.remove(id);match.lastBorderDamageTick.remove(id);return;}
        long outside=match.outsideSinceTick.computeIfAbsent(id,ignored->now),last=match.lastBorderDamageTick.computeIfAbsent(id,ignored->outside);
        if(elapsedBorderTicks(now,last)<BORDER_DAMAGE_INTERVAL_TICKS)return;
        double starting=Math.max(.5,borderDamageSetting("starting-damage",1));
        double damage=Math.min(Math.max(starting,borderDamageSetting("max-damage",20)),starting+
            (Math.max(0L,elapsedBorderTicks(now,outside)-TICKS_PER_SECOND)/BORDER_DAMAGE_INCREASE_TICKS)*Math.max(0,borderDamageSetting("increase-amount",1)));
        body.damage(damage,org.bukkit.damage.DamageSource.builder(org.bukkit.damage.DamageType.OUTSIDE_BORDER).build());
        match.lastBorderDamageTick.put(id,now);
    }

    public boolean isReturningCombatBodyToSurface(Entity body) {
        return combatBodySurfaceTeleports.contains(body.getUniqueId());
    }
    public void combatBodyDied(UUID player,UUID expectedMatch) {
        Match match=byPlayer.get(player);if(match==null||!match.id.equals(expectedMatch)||match.status!=MatchStatus.ACTIVE)return;
        match.eliminated.add(player);match.disconnected.remove(player);match.disconnectedNames.remove(player);
        match.outsideSinceTick.remove(player);match.lastBorderDamageTick.remove(player);invalidateDrawOnElimination(match);
        Bukkit.getScheduler().runTask(plugin,()->checkVictory(match));
    }
    public boolean canAttackCombatBody(UUID owner,Player attacker,Location body) {
        UUID attackerId=attacker.getUniqueId();
        if(body.getWorld()==null||!body.getWorld().equals(attacker.getWorld())||!attacker.getWorld().getPVP())return false;
        if(owner.equals(attackerId)||spectators.containsKey(attackerId)||pendingSpectatorEntries.containsKey(attackerId))return false;
        Match match=byPlayer.get(owner),attackerMatch=byPlayer.get(attackerId);
        Team victimTeam=teams.byPlayer(owner),attackerTeam=teams.byPlayer(attackerId);
        boolean opponents=false;
        if(match!=null) {
            if(match.status!=MatchStatus.ACTIVE||match.finished||attackerMatch!=match||match.eliminated.contains(owner)
                ||match.eliminated.contains(attackerId)||!isInBattleArea(match,attacker)||!insideArena(match,body))return false;
            Team first=teamFor(match,owner),second=teamFor(match,attackerId);
            if(first==null||second==null)return false;
            opponents=!first.id().equals(second.id());
            if(!opponents&&!first.friendlyFire())return false;
        }else if(attackerMatch!=null)return false;
        boolean allied=teams.alliances().areAllied(victimTeam,attackerTeam);
        boolean protectedAlly=allied&&!(opponents&&!match.ranked&&(!match.solo||match.friendlyDuel));
        boolean protectedTeammate=victimTeam!=null&&attackerTeam!=null&&victimTeam.id().equals(attackerTeam.id())
            &&!victimTeam.friendlyFire()&&!opponents;
        if((protectedAlly||protectedTeammate)&&!friendlyFireRegions.allowsBody(attacker,body))return false;
        return CombatBodyProtection.pvpAllowed(attacker,body);
    }

    public boolean canChangeMembership(UUID playerId) {
        Team team = teams.byPlayer(playerId);
        return !proxyTransferLeaseActive(playerId) && !teams.membershipChangePending(playerId) && !byPlayer.containsKey(playerId)
            && !pendingBattleEntries.contains(playerId) && !awaitingTeamSelection(playerId)
            && !accountUpdateLeaseActive(playerId) && (team == null || !teams.rosterChangePending(team));
    }

    /** True when a link/skin change could race a live competitive entry or a short confirm lease. */
    public boolean accountChangeBusy(UUID playerId) {
        return claimableBusy(playerId) || proxyTransferLeaseActive(playerId) || accountChangeBusyWithoutProxyLease(playerId);
    }

    private boolean claimableBusy(UUID id) {
        return plugin instanceof StrafeSMPCore core && core.getClaimables() != null && core.getClaimables().busy(id);
    }

    private boolean accountChangeBusyWithoutProxyLease(UUID playerId) {
        Player online = Bukkit.getPlayer(playerId);
        if (online != null && moleBusy(online)) return true;
        if(combatBodies()!=null&&combatBodies().restorePending(playerId))return true;
        if (accountUpdateLeaseActive(playerId)) return true;
        if (soloQueue.containsKey(playerId) || byPlayer.containsKey(playerId) || pendingBattleEntries.contains(playerId)
            || inTeamQueue(playerId) || awaitingTeamSelection(playerId)) return true;
        Team team = teams.byPlayer(playerId);
        if (team == null) return false;
        return teams.rosterChangePending(team);
    }

    /** Reserves a clear activity snapshot through Discord confirmation and the API commit. */
    public boolean tryLockAccountChange(UUID playerId) {
        if (accountChangeBusy(playerId)) return false;
        long now = System.currentTimeMillis();
        if (accountChangeLeases.size() >= 25_000) {
            accountChangeLeases.entrySet().removeIf(entry -> now >= entry.getValue());
            if (accountChangeLeases.size() >= 25_000) return false;
        }
        accountChangeLeases.put(playerId, now + TimeUnit.SECONDS.toMillis(30));
        return true;
    }

    public void releaseAccountChange(UUID playerId) { accountChangeLeases.remove(playerId); }

    private boolean accountUpdateLeaseActive(UUID playerId) {
        Long until = accountChangeLeases.get(playerId);
        if (until == null) return false;
        if (System.currentTimeMillis() < until) return true;
        accountChangeLeases.remove(playerId);
        return false;
    }

    public void matchCommand(Player player, String[] args) {
        if (args.length == 0) { messages.send(player, "battle.match-usage"); return; }
        UUID playerId = player.getUniqueId();
        if (args[0].equalsIgnoreCase("spectate")) {
            if (args.length >= 2) beginSpectating(player, String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
            else messages.send(player, "battle.spectate-usage");
            return;
        }
        if (args[0].equalsIgnoreCase("draw")) {
            drawCommand(player, args);
            return;
        }
        SpectatorSession spectator = spectators.get(playerId);
        if (spectator != null) {
            if (args[0].equalsIgnoreCase("leave") && args.length == 1) beginSpectatorReturn(player, spectator, true);
            else messages.send(player, spectator.returning ? "battle.spectator-returning" : "battle.spectator-usage");
            return;
        }
        if (pendingSpectatorEntries.containsKey(playerId)) {
            messages.send(player, "battle.spectator-saving");
            return;
        }
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null || match.finished || !match.participants.contains(player.getUniqueId())) {
            messages.send(player, "battle.match-not-in-match"); return;
        }
        if (args[0].equalsIgnoreCase("leave") && args.length == 1) {
            Team side = teamFor(match, player.getUniqueId());
            if (match.status == MatchStatus.LOOT && match.winner != null && side != null
                && side.id().equals(match.winner.id()) && !match.eliminated.contains(player.getUniqueId())) {
                PlayerState state = match.states.get(player.getUniqueId());
                if (state != null) returnPlayerWhenReady(match, player, state, true, 0);
                return;
            }
            if (match.status != MatchStatus.ACTIVE || match.eliminated.contains(player.getUniqueId())) {
                messages.send(player, "battle.match-not-active"); return;
            }
            openForfeitMenu(player, match);
            return;
        }
        messages.send(player, "battle.match-usage");
    }

    private List<Match> drawMatches(UUID playerId, boolean pendingOnly) {
        long now = System.currentTimeMillis();
        return activeMatches.stream().filter(match -> !match.finished && match.status == MatchStatus.ACTIVE
            && match.participants.contains(playerId)
            && (!match.solo || byPlayer.get(playerId) == match && !match.eliminated.contains(playerId))
            && (!pendingOnly || match.drawVote != null && now < match.drawVote.expiresAt
                && match.drawVote.voters.contains(playerId))).toList();
    }

    private void drawCommand(Player player, String[] args) {
        UUID playerId = player.getUniqueId();
        if (stopping) { messages.send(player, "battle.match-not-active"); return; }
        if (args.length == 1) {
            List<Match> candidates = drawMatches(playerId, false);
            Match assigned = byPlayer.get(playerId);
            Match match = candidates.contains(assigned) ? assigned : candidates.size() == 1 ? candidates.getFirst() : null;
            if (match == null) {
                if (candidates.isEmpty()) messages.send(player, "battle.match-not-active");
                else sendDrawMatchChoices(player, candidates);
                return;
            }
            proposeDraw(player, match);
            return;
        }
        if (args.length == 3 && args[1].equalsIgnoreCase("request")) {
            UUID matchId;
            try { matchId = UUID.fromString(args[2]); }
            catch (IllegalArgumentException invalid) { messages.send(player, "battle.match-not-active"); return; }
            Match match = drawMatches(playerId, false).stream().filter(candidate -> candidate.id.equals(matchId)).findFirst().orElse(null);
            if (match == null) { messages.send(player, "battle.match-not-active"); return; }
            proposeDraw(player, match);
            return;
        }
        if ((args.length != 2 && args.length != 3)
            || !(args[1].equalsIgnoreCase("yes") || args[1].equalsIgnoreCase("no"))) {
            messages.send(player, "battle.match-usage"); return;
        }
        List<Match> candidates = drawMatches(playerId, true);
        if (args.length == 3) {
            UUID voteId;
            try { voteId = UUID.fromString(args[2]); }
            catch (IllegalArgumentException invalid) { messages.send(player, "battle.draw-no-vote"); return; }
            candidates = candidates.stream().filter(match -> match.drawVote.id.equals(voteId)).toList();
        }
        if (candidates.size() != 1) {
            messages.send(player, candidates.isEmpty() ? "battle.draw-no-vote" : "battle.draw-ambiguous");
            if (candidates.size() > 1) for (Match match : candidates) sendDrawRequest(player, match);
            return;
        }
        voteDraw(player, candidates.getFirst(), args[1].equalsIgnoreCase("yes"));
    }

    private void sendDrawMatchChoices(Player player, List<Match> candidates) {
        messages.send(player, "battle.draw-choose-match");
        for (Match match : candidates) messages.sendComponent(player,
            Component.text("[" + TeamFormatting.plain(match.teamA.name()) + " vs " + TeamFormatting.plain(match.teamB.name()) + "]", NamedTextColor.AQUA)
                .clickEvent(ClickEvent.runCommand("/match draw request " + match.id)));
    }

    public List<String> matchSuggestions(Player player, String[] args) {
        UUID playerId = player.getUniqueId();
        if (args.length == 2 && args[0].equalsIgnoreCase("draw")) {
            return drawMatches(playerId, true).isEmpty() ? List.of()
                : List.of("yes", "no").stream().filter(s -> s.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        }
        if (args.length > 1 && args[0].equalsIgnoreCase("spectate")) {
            if (spectators.containsKey(player.getUniqueId()) || pendingSpectatorEntries.containsKey(player.getUniqueId())
                || byPlayer.containsKey(player.getUniqueId()) || recovery.hasPending(player.getUniqueId())) return List.of();
            String prefix = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
            String previous = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length - 1)) + " " : "";
            return publicSpectateSuggestions(prefix, previous);
        }
        SpectatorSession spectator = spectators.get(player.getUniqueId());
        boolean canDraw = !drawMatches(playerId, false).isEmpty();
        if (spectator != null) return args.length == 1
            ? java.util.stream.Stream.of(!spectator.returning ? "leave" : "", canDraw ? "draw" : "")
                .filter(s -> !s.isEmpty() && s.startsWith(args[0].toLowerCase(Locale.ROOT))).toList() : List.of();
        if (pendingSpectatorEntries.containsKey(playerId)) return args.length == 1 && canDraw
            && "draw".startsWith(args[0].toLowerCase(Locale.ROOT)) ? List.of("draw") : List.of();
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null || match.finished || !match.participants.contains(player.getUniqueId()))
            return args.length == 1 ? (canDraw ? List.of("spectate", "draw") : List.of("spectate"))
                .stream().filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT))).toList() : List.of();
        if (match.eliminated.contains(playerId)) return args.length == 1 && canDraw
            && "draw".startsWith(args[0].toLowerCase(Locale.ROOT)) ? List.of("draw") : List.of();
        Team side = teamFor(match, player.getUniqueId());
        if (match.status != MatchStatus.ACTIVE && (match.status != MatchStatus.LOOT || match.winner == null
            || side == null || !match.winner.id().equals(side.id()))) return args.length == 1 && canDraw
                && "draw".startsWith(args[0].toLowerCase(Locale.ROOT)) ? List.of("draw") : List.of();
        if (args.length == 1) return (match.status == MatchStatus.LOOT && !canDraw ? List.of("leave") : List.of("leave", "draw"))
            .stream().filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        return List.of();
    }

    private boolean publicMatchEnabled(Match match) {
        return matchOption(match, "public-match", "battles.public-match");
    }

    private boolean spectatorsAllowed(Match match) {
        return matchOption(match, "allow-spectators", "battles.allow-spectators");
    }

    private boolean matchOption(Match match, String key, String globalPath) {
        if (match.solo && plugin.getConfig().contains("battles.solo." + key))
            return plugin.getConfig().getBoolean("battles.solo." + key, plugin.getConfig().getBoolean(globalPath, true));
        return plugin.getConfig().getBoolean(globalPath, true);
    }

    private boolean publicAndSpectatable(Match match) {
        return plugin.getConfig().getBoolean("battles.enabled", true) && match != null && !match.finished && match.status == MatchStatus.ACTIVE
            && match.combatStartedAt > 0 && match.world != null && match.center != null
            && publicMatchEnabled(match) && spectatorsAllowed(match);
    }

    /** New joins require active combat; existing spectators may watch the configured loot period. */
    private boolean canRemainSpectating(Match match) {
        return plugin.getConfig().getBoolean("battles.enabled", true) && match != null && !match.finished
            && (match.status == MatchStatus.ACTIVE || match.status == MatchStatus.LOOT)
            && match.world != null && match.center != null && publicMatchEnabled(match) && spectatorsAllowed(match);
    }

    private Map<UUID, MatchTabView> matchTabViews(int rankingRefreshSeconds) {
        if (activeMatches.isEmpty()) return Map.of();
        long now = System.currentTimeMillis();
        if (now >= nextTabRankRefresh) {
            nextTabRankRefresh = now + rankingRefreshSeconds * 1000L;
            Map<UUID, Integer> ranks = new HashMap<>();
            List<Team> ranked = teams.ranked();
            for (int i = 0; i < ranked.size(); i++) ranks.put(ranked.get(i).id(), i + 1);
            tabTeamRanks = Map.copyOf(ranks);
            List<Map.Entry<UUID, TeamService.SoloStats>> solo = teams.soloRanked();
            if (solo != tabSoloRankSource) {
                ranks = new HashMap<>();
                for (int i = 0; i < solo.size(); i++) ranks.put(solo.get(i).getKey(), i + 1);
                tabSoloRanks = Map.copyOf(ranks);
                tabSoloRankSource = solo;
            }
        }
        Map<UUID, MatchTabView> result = new HashMap<>();
        int online = Bukkit.getOnlinePlayers().size();
        double tps = Bukkit.getTPS()[0];
        for (Match match : activeMatches) {
            if (match.finished || match.world == null || match.center == null
                || match.status != MatchStatus.PREPARING && match.status != MatchStatus.ACTIVE && match.status != MatchStatus.LOOT) continue;
            MatchTabView.Side first = tabSide(match, match.teamA), second = tabSide(match, match.teamB);
            List<MatchTabView.Member> watchers = new ArrayList<>();
            Set<UUID> viewers = new HashSet<>();
            for (UUID id : match.enteredParticipants) {
                Player player = Bukkit.getPlayer(id);
                if (player != null && !player.isDead() && match.states.containsKey(id) && !match.eliminated.contains(id)
                    && !match.returningParticipants.contains(id) && !recoveryAttempts.containsKey(id)
                    && byPlayer.get(id) == match && player.getWorld().equals(match.world)) viewers.add(id);
            }
            for (Map.Entry<UUID, SpectatorSession> entry : spectators.entrySet()) {
                Player player = Bukkit.getPlayer(entry.getKey());
                if (entry.getValue().match != match || entry.getValue().returning || !canRemainSpectating(match)
                    || player == null || player.isDead() || !player.getWorld().equals(match.world)) continue;
                viewers.add(entry.getKey());
                watchers.add(new MatchTabView.Member(entry.getKey(), player.getName(), 0, 0, false, false, Math.max(0, player.getPing())));
            }
            watchers.sort(Comparator.comparing(MatchTabView.Member::name, String.CASE_INSENSITIVE_ORDER));
            MatchTabView.Phase phase = match.status == MatchStatus.LOOT ? MatchTabView.Phase.LOOT
                : match.status == MatchStatus.PREPARING ? MatchTabView.Phase.PREPARING
                : match.borderShrinking ? MatchTabView.Phase.OVERTIME : MatchTabView.Phase.ACTIVE;
            long end = match.status == MatchStatus.LOOT ? match.endedAt : now;
            long duration = match.combatStartedAt == 0 ? 0 : Math.max(0, (end - match.combatStartedAt) / 1000);
            long remaining = match.status == MatchStatus.LOOT ? Math.max(0, (match.lootEndsAt - now + 999) / 1000) : 0;
            for (UUID id : viewers) {
                Player player = Bukkit.getPlayer(id);
                if (player == null) continue;
                SpectatorSession session = spectators.get(id);
                Team side = teamFor(match, id);
                List<MatchTabView.Member> visibleWatchers = watchers.stream().filter(member -> tabVisible(player, member.id())).toList();
                result.put(id, new MatchTabView(match.id, match.solo, visibleSide(player, first), visibleSide(player, second),
                    visibleWatchers, phase, duration, remaining, session != null && session.match == match,
                    side != null && side.id().equals(match.teamA.id()), player.getPing(), online, tps));
            }
        }
        return Map.copyOf(result);
    }

    private MatchTabView.Side tabSide(Match match, Team side) {
        List<MatchTabView.Member> members = new ArrayList<>();
        for (UUID id : match.participants) {
            Team actualSide = teamFor(match, id);
            if (actualSide == null || !actualSide.id().equals(side.id()) || !teams.rankingVisible(id)) continue;
            Player player = Bukkit.getPlayer(id);
            Long disconnectedAt = match.disconnected.get(id);
            long disconnectSeconds = disconnectedAt == null || match.eliminated.contains(id) ? -1
                : Math.max(0, (Math.max(0, plugin.getConfig().getLong("battles.disconnect-grace-seconds", 60)) * 1000L
                    - (System.currentTimeMillis() - disconnectedAt) + 999) / 1000);
            if(disconnectSeconds>=0&&combatBodies()!=null)disconnectSeconds=Math.max(disconnectSeconds,(combatBodies().remainingMillis(id)+999)/1000);
            members.add(new MatchTabView.Member(id, player == null ? teams.teamPlayerName(id) : player.getName(),
                competitiveSoloEnabled() ? tabSoloRanks.getOrDefault(id, 0) : 0, teams.soloStats(id).points(),
                match.eliminated.contains(id), player == null || match.disconnected.containsKey(id),
                player == null || match.disconnected.containsKey(id) ? -1 : Math.max(0, player.getPing()), disconnectSeconds));
        }
        members.sort(Comparator.comparingInt((MatchTabView.Member member) -> member.rank() > 0 ? member.rank() : Integer.MAX_VALUE)
            .thenComparing(MatchTabView.Member::name, String.CASE_INSENSITIVE_ORDER));
        return new MatchTabView.Side(side.id(), match.solo ? teams.teamPlayerName(side.owner()) : side.name(),
            match.solo ? (teams.rankingVisible(side.owner()) ? tabSoloRanks.getOrDefault(side.owner(), 0) : 0) : competitiveTeamEnabled() ? tabTeamRanks.getOrDefault(side.id(), 0) : 0,
            match.solo ? teams.soloStats(side.owner()).points() : side.points(), members);
    }

    private boolean tabVisible(Player viewer, UUID targetId) {
        Player target = Bukkit.getPlayer(targetId);
        return target == null || viewer.canSee(target);
    }

    private MatchTabView.Side visibleSide(Player viewer, MatchTabView.Side side) {
        return new MatchTabView.Side(side.id(), side.name(), side.rank(), side.points(),
            side.members().stream().filter(member -> tabVisible(viewer, member.id())).toList());
    }

    private boolean availableForBattleEntry(Player player) {
        return availableForBattleEntry(player, false);
    }

    private boolean availableForBattleEntry(Player player, boolean allowPendingMembership) {
        return availableForBattleEntry(player, allowPendingMembership, false);
    }

    private boolean moleBusy(Player player) {
        return plugin instanceof StrafeSMPCore core && core.getCustomItems() != null && core.getCustomItems().moleBusy(player);
    }

    /** Mole preparation uses this check without rejecting its own short transfer reservation. */
    public boolean canEnterSurvivalAbility(Player player) {
        UUID id = player.getUniqueId();
        return availableForBattleEntry(player, false, true) && !soloQueue.containsKey(id) && !inTeamQueue(id)
            && !awaitingTeamSelection(id) && !accountUpdateLeaseActive(id);
    }

    /** Read-only inventory delivery gate, including recovery, spectators and mole transfers. */
    public boolean canRestoreInventory(Player player) {
        return availableForBattleEntry(player, false, false) && !accountChangeBusy(player.getUniqueId());
    }

    /** Claim validation deliberately excludes its own inventory reservation. */
    public boolean canClaimInventory(Player player) {
        return availableForBattleEntry(player, false, false, true)
            && !accountChangeBusyWithoutProxyLease(player.getUniqueId());
    }

    private boolean availableForBattleEntry(Player player, boolean allowPendingMembership, boolean ownMoleTransfer) {
        return availableForBattleEntry(player, allowPendingMembership, ownMoleTransfer, false);
    }

    private boolean availableForBattleEntry(Player player, boolean allowPendingMembership, boolean ownMoleTransfer, boolean ownClaim) {
        UUID id = player.getUniqueId();
        return (ownClaim || !claimableBusy(id)) && player.isOnline() && !player.isDead() && (combatBodies()==null||!combatBodies().restorePending(id)) && !proxyTransferLeaseActive(id) && !byPlayer.containsKey(id) && !spectators.containsKey(id)
            && (ownMoleTransfer || !moleBusy(player))
            && !pendingSpectatorEntries.containsKey(id) && !pendingBattleEntries.contains(id)
            && !recoveryAttempts.containsKey(id) && !recovery.hasPending(id) && !recovery.hasSpectatorReturn(player)
            && (allowPendingMembership || !teams.membershipChangePending(id)
                && (teams.byPlayer(id) == null || !teams.teamWideChangePending(teams.byPlayer(id))));
    }

    private boolean reserveTeam(Match match, UUID teamId) {
        Match current = reservedTeams.get(teamId);
        if (current != null && current != match) return false;
        reservedTeams.put(teamId, match);
        match.reservedTeamIds.add(teamId);
        return true;
    }

    private void releaseTeamReservations(Match match) {
        for (UUID teamId : match.reservedTeamIds) reservedTeams.remove(teamId, match);
        match.reservedTeamIds.clear();
    }

    private List<String> publicSpectateSuggestions(String prefix, String previous) {
        String needle = prefix.toLowerCase(Locale.ROOT);
        Set<String> candidates = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Match match : activeMatches) {
            if (!publicAndSpectatable(match)) continue;
            if (!match.solo) {
                candidates.add(TeamFormatting.plain(match.teamA.name()));
                candidates.add(TeamFormatting.plain(match.teamB.name()));
            }
            for (UUID id : match.participants) {
                Player target = Bukkit.getPlayer(id);
                if (target != null && !match.eliminated.contains(id)) candidates.add(target.getName());
            }
        }
        return candidates.stream().filter(name -> name.toLowerCase(Locale.ROOT).startsWith(needle))
            .map(name -> name.substring(Math.min(previous.length(), name.length()))).limit(40).toList();
    }

    private SpectateTarget resolveSpectateTarget(String selector) {
        Player targetPlayer = Bukkit.getPlayerExact(selector);
        UUID targetId = targetPlayer == null ? teams.knownPlayerId(selector) : targetPlayer.getUniqueId();
        if (targetId != null) {
            Match match = byPlayer.get(targetId);
            Team side = match == null ? null : teamFor(match, targetId);
            if (publicAndSpectatable(match) && side != null)
                return new SpectateTarget(match, targetId, side.id(), !match.solo || match.eliminated.contains(targetId));
        }
        Team targetTeam = targetId == null ? teams.find(selector) : teams.byPlayer(targetId);
        if (targetTeam == null) targetTeam = teams.find(selector);
        if (targetTeam == null) return null;
        Match match = byTeam.get(targetTeam.id());
        if (match == null) match = reservedTeams.get(targetTeam.id());
        if (match == null) match = matchForTeam(targetTeam);
        if (!publicAndSpectatable(match)) return null;
        UUID sideId = null;
        for (UUID member : targetTeam.members().keySet()) {
            Match memberMatch = byPlayer.get(member);
            if (memberMatch == match) {
                Team side = teamFor(match, member);
                if (side != null) { sideId = side.id(); break; }
            }
        }
        if (sideId == null) return null;
        return new SpectateTarget(match, null, sideId, true);
    }

    private Player currentSpectateTarget(SpectatorSession session) {
        Match match = session.match;
        if (!publicAndSpectatable(match)) return null;
        if (!session.teamTarget) {
            UUID id = session.targetPlayerId;
            Player player = id == null ? null : Bukkit.getPlayer(id);
            return player != null && byPlayer.get(id) == match && !match.eliminated.contains(id)
                && isInBattleArea(match, player) ? player : null;
        }
        for (UUID id : match.participants) {
            Team side = teamFor(match, id);
            Player player = Bukkit.getPlayer(id);
            if (side != null && side.id().equals(session.targetSideId) && player != null
                && !match.eliminated.contains(id) && byPlayer.get(id) == match && isInBattleArea(match, player)) return player;
        }
        return null;
    }

    private void beginSpectating(Player spectator, String selector) {
        beginSpectating(spectator, selector, null);
    }

    private void beginSpectating(Player spectator, String selector, Match administrativeMatch) {
        UUID id = spectator.getUniqueId();
        if (!plugin.getConfig().getBoolean("battles.enabled", true)) { messages.send(spectator, "battle.spectate-disabled"); return; }
        if (spectators.containsKey(id) || pendingSpectatorEntries.containsKey(id)) { messages.send(spectator, "battle.spectator-already"); return; }
        if (!availableForBattleEntry(spectator) || administrativeMatch == null && spectator.getWorld().getName().equalsIgnoreCase(arenaWorldName())
            || soloQueue.containsKey(id) || inTeamQueue(id) || awaitingTeamSelection(id)) {
            messages.send(spectator, "battle.spectator-busy");
            return;
        }
        SpectateTarget resolved = administrativeMatch == null ? resolveSpectateTarget(selector)
            : new SpectateTarget(administrativeMatch, null, administrativeMatch.teamA.id(), true, true);
        if (resolved == null) { messages.send(spectator, "battle.spectate-target-unavailable"); return; }
        UUID requestId = UUID.randomUUID();
        pendingSpectatorEntries.put(id, requestId);
        java.util.concurrent.CompletableFuture<Void> saved;
        try { saved = recovery.saveAsync(spectator); }
        catch (RuntimeException exception) {
            pendingSpectatorEntries.remove(id, requestId);
            plugin.getLogger().warning("Could not queue spectator recovery for " + spectator.getName() + ": " + exception.getMessage());
            messages.send(spectator, "battle.spectator-save-failed");
            return;
        }
        saved.whenComplete((ignored, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> finishSpectatorEntry(spectator, resolved, requestId, error));
        });
        long saveTimeoutSeconds = Math.max(5, Math.min(60, plugin.getConfig().getLong("battles.recovery-save-timeout-seconds", 20)));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!requestId.equals(pendingSpectatorEntries.get(id)) || cancelledSpectatorEntries.contains(requestId)) return;
            cleanupUnusedSpectatorSnapshot(spectator, requestId);
        }, saveTimeoutSeconds * TICKS_PER_SECOND);
        messages.send(spectator, "battle.spectator-saving");
    }

    private void finishSpectatorEntry(Player spectator, SpectateTarget target, UUID requestId, Throwable error) {
        UUID id = spectator.getUniqueId();
        if (!requestId.equals(pendingSpectatorEntries.get(id)) || cancelledSpectatorEntries.contains(requestId)) return;
        if (error != null) {
            pendingSpectatorEntries.remove(id, requestId);
            plugin.getLogger().warning("Could not persist spectator recovery for " + spectator.getName() + ": " + rootMessage(error));
            if (spectator.isOnline()) messages.send(spectator, "battle.spectator-save-failed");
            return;
        }
        if (!spectator.isOnline() || spectator.isDead() || Bukkit.getPlayer(id) != spectator) { cleanupUnusedSpectatorSnapshot(spectator, requestId); return; }
        Match match = target.match;
        Player follow = target.teamTarget ? currentSpectateTarget(new SpectatorSession(match, null, target.targetSideId, true))
            : Bukkit.getPlayer(target.targetPlayerId);
        boolean valid = pendingSpectatorEntries.get(id).equals(requestId) && !spectators.containsKey(id)
            && !byPlayer.containsKey(id) && !soloQueue.containsKey(id)
            && (!inBattleWorld(spectator.getLocation()) || target.administrative)
            && !inTeamQueue(id) && !awaitingTeamSelection(id)
            && (target.administrative ? serverAdmin(spectator) && !match.finished && match.status == MatchStatus.ACTIVE
                : publicAndSpectatable(match) && spectatorsAllowed(match));
        if (!valid || !recovery.markSpectatorEntry(spectator)) {
            cleanupUnusedSpectatorSnapshot(spectator, requestId);
            if (spectator.isOnline()) messages.send(spectator, "battle.spectate-target-unavailable");
            return;
        }
        pendingSpectatorEntries.remove(id, requestId);
        SpectatorSession session = new SpectatorSession(match, target.targetPlayerId, target.targetSideId, target.teamTarget);
        session.administrative = target.administrative;
        spectators.put(id, session);
        spectator.closeInventory();
        spectator.leaveVehicle();
        try {
            restoringStates.add(id);
            try { spectator.setGameMode(GameMode.SPECTATOR); } finally { restoringStates.remove(id); }
            if (spectator.getGameMode() != GameMode.SPECTATOR) throw new IllegalStateException("Spectator mode was rejected");
            spectator.setAllowFlight(true);
            spectator.setFlying(true);
            Location destination = follow != null && insideArenaPlayerBounds(match, follow.getLocation())
                ? follow.getLocation().clone() : match.center.clone();
            if (!teleport(spectator, destination)) throw new IllegalStateException("Spectator teleport was rejected");
            spectator.setWorldBorder(match.border);
            matchTabs.refreshSoon();
            spectator.setSpectatorTarget(null);
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Could not start spectator session for " + spectator.getName() + ": " + exception.getMessage());
            beginSpectatorReturn(spectator, session, false);
            messages.send(spectator, "battle.spectator-save-failed");
            return;
        }
        messages.send(spectator, "battle.spectator-joined", Map.of("target", follow == null ? TeamFormatting.plain(match.teamA.name()) + " vs " + TeamFormatting.plain(match.teamB.name()) : follow.getName()));
    }

    private void cleanupUnusedSpectatorSnapshot(Player player, UUID requestId) {
        UUID id = player.getUniqueId();
        if (!requestId.equals(pendingSpectatorEntries.get(id)) || !cancelledSpectatorEntries.add(requestId)) return;
        // No arena mutation happened. Preserve whatever the player did while the save was pending.
        recovery.clearAsync(id).whenComplete((ignored, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!requestId.equals(pendingSpectatorEntries.get(id))) return;
                if (error == null) {
                    pendingSpectatorEntries.remove(id, requestId);
                    cancelledSpectatorEntries.remove(requestId);
                }
                else {
                    plugin.getLogger().warning("Could not clear canceled spectator snapshot for " + player.getName() + ": " + rootMessage(error));
                    pendingSpectatorEntries.remove(id, requestId);
                    cancelledSpectatorEntries.remove(requestId);
                    if (player.isOnline()) requestRecovery(player, false);
                }
            });
        });
    }

    private String arenaWorldName() { return plugin.getConfig().getString("battles.arena-world", "teambattles"); }

    private boolean inBattleWorld(Location location) {
        return location != null && location.getWorld() != null && location.getWorld().getName().equalsIgnoreCase(arenaWorldName());
    }

    private boolean serverAdmin(Player player) { return player.isOp() || player.hasPermission("strafesmpcore.admin"); }

    private void tickRecoveryAndSpectators() {
        long now = Integer.toUnsignedLong(Bukkit.getCurrentTick());
        if (!stopping && !activeMatches.isEmpty() && now % TICKS_PER_SECOND == 0) tickArenaFloors(now);
        for (Map.Entry<UUID, SpectatorSession> entry : new HashMap<>(spectators).entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || player.isDead()) continue;
            SpectatorSession session = entry.getValue();
            if (session.returning || !(session.administrative ? !session.match.finished
                && (session.match.status == MatchStatus.ACTIVE || session.match.status == MatchStatus.LOOT)
                : canRemainSpectating(session.match))) { beginSpectatorReturn(player, session, false); continue; }
            try {
                if (player.getGameMode() != GameMode.SPECTATOR) { beginSpectatorReturn(player, session, false); continue; }
                if (player.getSpectatorTarget() != null) player.setSpectatorTarget(null);
                if (!insideArenaPlayerBounds(session.match, player.getLocation())) {
                    Location destination = player.getWorld().equals(session.match.world)
                        ? clampToArenaPlayerBounds(session.match, player.getLocation()) : session.match.center.clone();
                    teleport(player, destination);
                }
                WorldBorder expected = session.match.border;
                if (player.getWorldBorder() != expected) player.setWorldBorder(expected);
            } catch (RuntimeException exception) { beginSpectatorReturn(player, session, false); }
        }
    }

    private void beginSpectatorReturn(Player player, SpectatorSession session, boolean announce) {
        if (spectators.get(player.getUniqueId()) != session) return;
        boolean firstReturn = !session.returning;
        session.returning = true;
        if (firstReturn) matchTabs.remove(player.getUniqueId());
        session.announceReturn |= announce;
        startRecovery(player, null, session, session.announceReturn);
    }

    private void restoreSpectatorSynchronously(Player player, SpectatorSession session, boolean announce) {
        restoreSynchronously(player);
    }

    private void requestRecovery(Player player, boolean silent) {
        recoverIfNeeded(player);
    }

    private void announcePublicMatchStart(Match match) {
        if (match.publicAnnounced || !publicMatchEnabled(match)) return;
        String a = match.solo ? playerName(match.teamA.owner()) : TeamFormatting.plain(match.teamA.name());
        String b = match.solo ? playerName(match.teamB.owner()) : TeamFormatting.plain(match.teamB.name());
        Map<String, ?> details = Map.of(
            "rank_a", match.solo ? soloRank(match.teamA.owner()) : rankingText(match.teamA),
            "name_a", match.solo ? a : match.teamA.name(),
            "points_a", match.teamA.points(),
            "rank_b", match.solo ? soloRank(match.teamB.owner()) : rankingText(match.teamB),
            "name_b", match.solo ? b : match.teamB.name(),
            "points_b", match.teamB.points());
        List<String> lines = messages.lines(match.solo ? "battle.public-match-solo-start" : "battle.public-match-team-start", details);
        if (lines.isEmpty()) return;
        Component announcement = Component.empty();
        boolean linksAdded = false;
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) announcement = announcement.append(Component.newline());
            if (!linksAdded && i == lines.size() - 1 && spectatorsAllowed(match)) {
                Component linkA = publicSpectateLink(match, match.teamA, a);
                Component linkB = publicSpectateLink(match, match.teamB, b);
                if (linkA != null || linkB != null) {
                    announcement = announcement.append(linkA != null ? linkA : linkB)
                        .append(Component.text(" or ", NamedTextColor.GRAY));
                    Team first = linkA != null ? match.teamA : match.teamB;
                    String firstName = linkA != null ? a : b;
                    announcement = announcement.append(publicSpectateLink(match, first, firstName, "battle.public-match-spectate-command"));
                    if (linkA != null && linkB != null) announcement = announcement
                        .append(Component.text("/", NamedTextColor.GRAY))
                        .append(publicSpectateLink(match, match.teamB, b, "battle.public-match-spectate-alternative"));
                    announcement = announcement.append(LegacyComponentSerializer.legacySection()
                        .deserialize(messages.text("battle.public-match-spectate-suffix", Map.of())))
                        .append(Component.newline()).append(Component.newline());
                }
                linksAdded = true;
            }
            announcement = announcement.append(LegacyComponentSerializer.legacySection().deserialize(lines.get(i)));
        }
        Bukkit.broadcast(announcement);
        match.publicAnnounced = true;
    }

    private Component publicSpectateLink(Match match, Team side, String displayName) {
        return publicSpectateLink(match, side, displayName, "battle.public-match-spectate-link");
    }

    private Component publicSpectateLink(Match match, Team side, String displayName, String labelKey) {
        String playerName = match.participants.stream()
            .filter(id -> {
                Team participantSide = teamFor(match, id);
                return participantSide != null && participantSide.id().equals(side.id()) && !match.eliminated.contains(id);
            })
            .map(Bukkit::getPlayer)
            .filter(Objects::nonNull)
            .map(Player::getName)
            .findFirst().orElse(null);
        if (playerName == null) return null;
        // The command label is gray, but both clickable target names use the same aqua.
        String targetLabel = labelKey.equals("battle.public-match-spectate-command")
            ? "&b" + displayName + "&7" : displayName;
        String label = messages.text(labelKey, Map.of("target", targetLabel));
        return LegacyComponentSerializer.legacySection().deserialize(label)
            .clickEvent(ClickEvent.runCommand("/match spectate " + playerName));
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
    }

    private void openForfeitMenu(Player player, Match match) {
        Inventory inventory = Bukkit.createInventory(new ForfeitMenu(match.id, player.getUniqueId()), 27, messages.raw("battle.forfeit-title"));
        inventory.setItem(13, item(Material.PAPER, messages.raw("battle.forfeit-warning"), messages.list("battle.forfeit-warning-lore")));
        inventory.setItem(11, item(Material.GREEN_WOOL, messages.raw("battle.forfeit-yes"), List.of()));
        inventory.setItem(15, item(Material.RED_WOOL, messages.raw("battle.forfeit-no"), List.of()));
        player.openInventory(inventory);
    }

    private void confirmForfeit(Player player, UUID matchId) {
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null || !match.id.equals(matchId) || match.status != MatchStatus.ACTIVE
            || match.eliminated.contains(player.getUniqueId()) || player.isDead()) return;
        eliminateByForfeit(match, player.getUniqueId(), player, "battle.forfeit-confirmed");
    }

    private void forfeitForTierBan(Match match, UUID playerId) {
        if (match.status != MatchStatus.ACTIVE || match.eliminated.contains(playerId)) return;
        Player player = Bukkit.getPlayer(playerId);
        eliminateByForfeit(match, playerId, player, "account.banned-forfeit");
    }

    private void eliminateByForfeit(Match match, UUID playerId, Player player, String messageKey) {
        if (match.finished || match.status != MatchStatus.ACTIVE || !match.participants.contains(playerId)
            || !match.eliminated.add(playerId)) return;
        match.disconnected.remove(playerId);
        match.disconnectedNames.remove(playerId);
        match.outsideSinceTick.remove(playerId);
        match.lastBorderDamageTick.remove(playerId);
        invalidateDrawOnElimination(match);
        if (player != null) {
            messages.send(player, messageKey);
            if (!player.isDead()) player.setHealth(0);
        }
        Bukkit.getScheduler().runTask(plugin, () -> checkVictory(match));
    }

    private void proposeDraw(Player proposer, Match match) {
        checkVictory(match);
        if (match.finished || match.status != MatchStatus.ACTIVE) { messages.send(proposer, "battle.match-not-active"); return; }
        long now = System.currentTimeMillis();
        if (match.drawVote != null && now < match.drawVote.expiresAt) {
            messages.send(proposer, "battle.draw-pending"); sendDrawRequest(proposer, match); return;
        }
        if (now < match.nextDrawRequestAt) {
            messages.send(proposer, "battle.draw-cooldown", Map.of("seconds", (match.nextDrawRequestAt - now + 999) / 1000)); return;
        }
        Team side = teamFor(match, proposer.getUniqueId());
        if (side == null) return;
        List<Set<UUID>> groups = match.solo ? List.of(Set.copyOf(alive(match, opponent(match, side))))
            : List.of(originalFighters(match, match.teamA), originalFighters(match, match.teamB));
        Set<UUID> opposingVoters = match.solo ? groups.getFirst() : originalFighters(match, opponent(match, side));
        long onlineVoters = opposingVoters.stream().filter(id -> {
            Player target = Bukkit.getPlayer(id);
            return target != null && target.isOnline();
        }).count();
        if (onlineVoters == 0) { messages.send(proposer, "battle.draw-no-opponents"); return; }
        int timeout = Math.max(5, plugin.getConfig().getInt("battles.draw-request-timeout-seconds", 30));
        int cooldown = Math.max(timeout, plugin.getConfig().getInt("battles.draw-request-cooldown-seconds", 60));
        match.drawVote = new DrawVote(proposer.getUniqueId(), groups, now + timeout * 1000L);
        if (!match.solo) match.drawVote.votes.put(proposer.getUniqueId(), true);
        match.nextDrawRequestAt = now + cooldown * 1000L;
        messages.send(proposer, match.solo ? "battle.draw-proposed" : "battle.draw-team-proposed",
            Map.of("count", match.drawVote.voters.size()));
        for (UUID id : match.drawVote.voters) {
            Player target = Bukkit.getPlayer(id);
            if (target != null && target.isOnline()) sendDrawRequest(target, match);
        }
        announceDrawProgress(match);
    }

    private Set<UUID> originalFighters(Match match, Team side) {
        return match.participants.stream().filter(id -> {
            Team participantSide = teamFor(match, id);
            return participantSide != null && participantSide.id().equals(side.id());
        }).collect(Collectors.toUnmodifiableSet());
    }

    private void sendDrawRequest(Player target, Match match) {
        DrawVote vote = match.drawVote;
        if (vote == null || match.finished || match.status != MatchStatus.ACTIVE || System.currentTimeMillis() >= vote.expiresAt) return;
        if (!vote.voters.contains(target.getUniqueId()) || vote.votes.containsKey(target.getUniqueId())) return;
        long seconds = Math.max(1, (vote.expiresAt - System.currentTimeMillis() + 999) / 1000);
        messages.send(target, match.solo ? "battle.draw-request" : "battle.draw-team-request", Map.of(
            "player", playerName(vote.proposer), "seconds", seconds, "team_a", match.teamA.name(), "team_b", match.teamB.name()));
        // Bind chat buttons to this ballot. An old click must never vote in a new request or match.
        target.sendMessage(Component.text("[Accept]", NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand("/match draw yes " + vote.id))
            .append(Component.space())
            .append(Component.text("[Decline]", NamedTextColor.RED).clickEvent(ClickEvent.runCommand("/match draw no " + vote.id))));
    }

    private void voteDraw(Player voter, Match match, boolean accept) {
        // A final death may have scheduled victory for next tick. Resolve it before
        // allowing a late vote to replace the already decided combat result.
        checkVictory(match);
        if (match.finished || match.status != MatchStatus.ACTIVE) { messages.send(voter, "battle.draw-no-vote"); return; }
        DrawVote vote = match.drawVote;
        long now = System.currentTimeMillis();
        if (vote == null || now >= vote.expiresAt || !vote.voters.contains(voter.getUniqueId())) {
            messages.send(voter, "battle.draw-no-vote"); return;
        }
        if (vote.votes.putIfAbsent(voter.getUniqueId(), accept) != null) { messages.send(voter, "battle.draw-already-voted"); return; }
        messages.send(voter, accept ? "battle.draw-voted-yes" : "battle.draw-voted-no");
        announceDrawProgress(match);
        if (vote.approved()) {
            match.drawVote = null;
            finishMatch(match, null);
        } else if (vote.rejected()) {
            match.drawVote = null;
            announceDrawContinues(match);
        }
    }

    private void announceDrawProgress(Match match) {
        DrawVote vote = match.drawVote;
        if (match.solo || vote == null) return;
        Map<String, ?> progress = Map.of("team_a", match.teamA.name(), "team_b", match.teamB.name(),
            "yes_a", vote.yes(vote.groups.get(0)), "total_a", vote.groups.get(0).size(),
            "required_a", vote.groups.get(0).size() / 2 + 1,
            "yes_b", vote.yes(vote.groups.get(1)), "total_b", vote.groups.get(1).size(),
            "required_b", vote.groups.get(1).size() / 2 + 1);
        for (UUID id : vote.voters) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) messages.send(player, "battle.draw-team-progress", progress);
        }
    }

    private void invalidateDrawOnElimination(Match match) {
        // Team ballots include the original fighters, so elimination does not change their electorate.
        if (match.solo) invalidateDrawVote(match);
    }

    private void invalidateDrawVote(Match match) {
        if (match.drawVote == null) return;
        match.drawVote = null;
        if (match.status == MatchStatus.ACTIVE) announceDrawContinues(match);
    }

    private void announceDrawContinues(Match match) {
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) messages.send(player, "battle.draw-continues");
        }
    }

    private Match matchForTeam(Team team) {
        for (UUID member : team.members().keySet()) {
            Match match = byPlayer.get(member);
            if (match != null) return match;
        }
        return null;
    }

    public long queueSeconds(Team team) {
        Queued queued = queue.get(team.id());
        return queued == null ? 0 : (System.currentTimeMillis() - queued.queuedAt) / 1000;
    }

    public String opponentName(Team team) {
        Match match = byTeam.get(team.id());
        if (match != null) return (match.teamA.id().equals(team.id()) ? match.teamB : match.teamA).name();
        match = matchForTeam(team);
        if (match == null) return "None";
        Match current = match;
        UUID member = team.members().keySet().stream().filter(id -> byPlayer.get(id) == current).findFirst().orElse(null);
        Team side = member == null ? null : teamFor(current, member);
        return side == null ? "None" : opponent(current, side).name();
    }

    public int aliveCount(Team team) {
        Match match = byTeam.get(team.id());
        if (match != null) return alive(match, team).size();
        match = matchForTeam(team);
        if (match == null) return 0;
        Match current = match;
        UUID member = team.members().keySet().stream().filter(id -> byPlayer.get(id) == current).findFirst().orElse(null);
        Team side = member == null ? null : teamFor(current, member);
        return side == null ? 0 : alive(current, side).size();
    }

    public void soloCommand(Player player, String[] args) {
        if (!enabled(player) || !plugin.getConfig().getBoolean("battles.solo.enabled", true)) {
            messages.send(player, "module-disabled"); return;
        }
        if (args.length == 0) { openSoloMain(player); return; }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "queue" -> queueSolo(player);
            case "cancel" -> cancelSoloQueue(player);
            case "history" -> openSoloHistory(player, 0);
            default -> messages.send(player, "battle.duels-usage");
        }
    }

    private void pruneFriendlyRequests() {
        long now = System.currentTimeMillis();
        friendlyRequests.entrySet().removeIf(e -> e.getValue().expiresAt() <= now
            || Bukkit.getPlayer(e.getKey()) == null || Bukkit.getPlayer(e.getValue().target()) == null);
    }

    public List<String> friendlyDuelSenders(Player player) {
        pruneFriendlyRequests();
        return friendlyRequests.entrySet().stream().filter(e -> e.getValue().target().equals(player.getUniqueId()))
            .map(e -> Bukkit.getPlayer(e.getKey())).filter(Objects::nonNull).map(Player::getName).toList();
    }

    private boolean friendlyReady(Player player) {
        UUID id = player.getUniqueId();
        return player.isOnline() && !teams.soloResultPending(id) && !soloQueue.containsKey(id)
            && !pendingSoloQueueRequests.containsKey(id) && !pendingAccountChecks.contains(id)
            && !inTeamQueue(id) && availableForBattleEntry(player);
    }

    public void friendlyDuelCommand(Player player, String[] args) {
        if (!enabled(player) || !plugin.getConfig().getBoolean("battles.solo.enabled", true)) {
            messages.send(player, "module-disabled"); return;
        }
        pruneFriendlyRequests();
        boolean accept = args.length == 2 && args[0].equalsIgnoreCase("accept");
        boolean deny = args.length == 2 && args[0].equalsIgnoreCase("deny");
        if (args.length != 1 && !accept && !deny) {
            player.sendMessage(Component.text("/duel <player> | /duel <accept|deny> <player>", NamedTextColor.RED)); return;
        }
        Player other = Bukkit.getPlayerExact(args[accept || deny ? 1 : 0]);
        if (other == null || other == player || !player.canSee(other)) {
            player.sendMessage(Component.text("Player unavailable.", NamedTextColor.RED)); return;
        }
        if (accept || deny) {
            FriendlyRequest request = friendlyRequests.get(other.getUniqueId());
            if (request == null || !request.target().equals(player.getUniqueId())) {
                player.sendMessage(Component.text("No pending request.", NamedTextColor.RED)); return;
            }
            if (deny) {
                friendlyRequests.remove(other.getUniqueId(), request);
                player.sendMessage(Component.text("Duel declined.", NamedTextColor.GRAY));
                other.sendMessage(Component.text(player.getName() + " declined your duel.", NamedTextColor.GRAY)); return;
            }
            if (!friendlyReady(player) || !friendlyReady(other)) {
                player.sendMessage(Component.text("A player is busy.", NamedTextColor.RED)); return;
            }
            long revision = queueRevision;
            ensureAccountEligible(List.of(player.getUniqueId(), other.getUniqueId()), player, () -> {
                if (stopping || revision != queueRevision || friendlyRequests.get(other.getUniqueId()) != request
                    || request.expiresAt() <= System.currentTimeMillis()) return;
                if (!friendlyReady(player) || !friendlyReady(other) || !startSoloMatch(other, player, false, true)) {
                    player.sendMessage(Component.text("Unable to start duel. Try again shortly.", NamedTextColor.RED)); return;
                }
                Set<UUID> participants = Set.of(player.getUniqueId(), other.getUniqueId());
                friendlyRequests.entrySet().removeIf(e -> participants.contains(e.getKey()) || participants.contains(e.getValue().target()));
            }, () -> {});
            return;
        }
        if (!friendlyReady(player) || !friendlyReady(other)) {
            player.sendMessage(Component.text("A player is busy.", NamedTextColor.RED)); return;
        }
        if (friendlyRequests.containsKey(player.getUniqueId())) {
            player.sendMessage(Component.text("You already have a pending request.", NamedTextColor.RED)); return;
        }
        friendlyRequests.put(player.getUniqueId(), new FriendlyRequest(other.getUniqueId(), System.currentTimeMillis() + 60_000));
        Component divider = Component.text("=======================", NamedTextColor.AQUA);
        other.sendMessage(divider);
        other.sendMessage(Component.text(player.getName() + " has challenged you to a friendly duel", NamedTextColor.WHITE));
        other.sendMessage(Component.text("No MMR will be gained or lost", NamedTextColor.GRAY));
        other.sendMessage(Component.text("[Accept]", NamedTextColor.GREEN)
            .clickEvent(ClickEvent.runCommand("/duel accept " + player.getName()))
            .append(Component.text(" "))
            .append(Component.text("[Deny]", NamedTextColor.RED).clickEvent(ClickEvent.runCommand("/duel deny " + player.getName()))));
        other.sendMessage(divider);
        player.sendMessage(Component.text("Duel request sent.", NamedTextColor.GREEN));
    }

    private void openSoloMain(Player player) {
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.SOLO, null, 0), 27, messages.raw("battle.gui.solo-title"));
        renderSolo(inventory, player);
        player.openInventory(inventory);
    }

    private void renderSolo(Inventory inventory, Player player) {
        inventory.clear();
        TeamService.SoloStats stats = teams.soloStats(player.getUniqueId());
        Match active = byPlayer.get(player.getUniqueId());
        boolean queued = soloQueue.containsKey(player.getUniqueId());
        Material border = active != null ? Material.RED_STAINED_GLASS_PANE : queued ? Material.YELLOW_STAINED_GLASS_PANE : Material.GREEN_STAINED_GLASS_PANE;
        fillBorder(inventory, border, color(active != null ? "&cDuel In Progress" : queued ? "&eSearching for Duel..." : "&aAvailable"));
        inventory.setItem(11, head(player.getUniqueId(), messages.raw("battle.gui.solo-rating-name"), messages.lines("battle.gui.solo-rating-lore", Map.of("points", competitiveSoloEnabled() ? stats.points() : "&8Disabled", "wins", stats.wins(), "losses", stats.losses(), "rank", competitiveSoloEnabled() ? soloRank(player.getUniqueId()) : "&8Disabled"))));
        if (active != null) inventory.setItem(13, item(Material.IRON_SWORD, messages.raw("battle.gui.solo-in-progress-name"), messages.lines("battle.gui.solo-in-progress-lore", Map.of("opponent", opponent(active, teamFor(active, player.getUniqueId())).name(), "points", stats.points()))));
        else if (queued) inventory.setItem(13, item(Material.BARRIER, messages.raw("battle.gui.solo-queued-name"), arenaDemandLore(messages.lines("battle.gui.solo-queued-lore", Map.of("time", formatDuration((int) ((System.currentTimeMillis() - soloQueue.get(player.getUniqueId()).queuedAt) / 1000)))))));
        else if (!queuesEnabled()) inventory.setItem(13, item(Material.BARRIER, messages.raw("battle.gui.queues-disabled-name"), List.of(messages.raw("battle.gui.queues-disabled-description"))));
        else {
            UUID id = player.getUniqueId();
            refreshRosterAccountStates(List.of(id));
            boolean allowed = accountDecision(id) == AccountService.AccountDecision.ALLOWED;
            inventory.setItem(13, item(allowed ? Material.DIAMOND_SWORD : Material.BARRIER, messages.raw("battle.gui.solo-queue-name"),
                accountLore(id, allowed ? arenaDemandLore(messages.lines("battle.gui.solo-queue-lore", Map.of("points", competitiveSoloEnabled() ? stats.points() : "&8Unranked"))) : List.of())));
        }
        inventory.setItem(15, item(Material.BOOK, messages.raw("battle.gui.solo-history-name"), messages.lines("battle.gui.solo-history-lore", Map.of("wins", stats.wins(), "losses", stats.losses()))));
    }

    private void openSoloHistory(Player player, int page) {
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.SOLO_HISTORY, null, page), 54, messages.raw("battle.gui.solo-history-title"));
        fillBorder(inventory, Material.LIGHT_BLUE_STAINED_GLASS_PANE, " ");
        player.openInventory(inventory);
        teams.soloHistory(player.getUniqueId(), page * REQUEST_SLOTS.length, REQUEST_SLOTS.length).whenComplete((rows, error) -> deferHistory(() -> {
            if (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player || player.getOpenInventory().getTopInventory() != inventory) return;
            if (error != null) { messages.send(player, "battle.history-load-failed"); return; }
            for (int i = 0; i < rows.size() && i < REQUEST_SLOTS.length; i++) {
                TeamService.SoloBattleRow row = rows.get(i);
                String opponentId = row.playerA().equals(player.getUniqueId().toString()) ? row.playerB() : row.playerA();
                OfflinePlayer opponent = Bukkit.getOfflinePlayer(UUID.fromString(opponentId));
                String opponentName = Optional.ofNullable(opponent.getName()).orElse(opponentId.substring(0, 8));
                boolean won = player.getUniqueId().toString().equals(row.winner()); boolean draw = row.winner() == null;
                int delta = row.playerA().equals(player.getUniqueId().toString()) ? row.pointsA() : row.pointsB();
                inventory.setItem(REQUEST_SLOTS[i], item(draw ? Material.LIGHT_BLUE_DYE : won ? Material.LIME_DYE : Material.RED_DYE, messages.text(draw ? "battle.gui.solo-history-draw" : won ? "battle.gui.solo-history-win" : "battle.gui.solo-history-loss", Map.of("opponent", opponentName)), messages.lines("battle.gui.solo-history-lore-entry", Map.of("type", row.ranked() ? "Ranked" : "Unranked", "points", row.ranked() ? (delta >= 0 ? "&a+" : "&c") + delta : "&8No Change", "duration", formatDuration(row.duration()), "date", new SimpleDateFormat("dd MMM yyyy").format(new Date(row.endedAt()))))));
            }
            ((BattleMenu) inventory.getHolder()).hasNext = rows.size() == REQUEST_SLOTS.length;
            List<String> pageLore = messages.lines("battle.gui.history-page-lore", Map.of("page", page + 1, "pages", rows.size() == REQUEST_SLOTS.length ? "?" : page + 1));
            inventory.setItem(45, page > 0 ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Previous")), pageLore) : item(Material.ARROW, messages.text("battle.gui.no-page-name", Map.of("direction", "Previous")), List.of()));
            inventory.setItem(53, rows.size() == REQUEST_SLOTS.length ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Next")), pageLore) : item(Material.ARROW, messages.text("battle.gui.no-page-name", Map.of("direction", "Next")), List.of()));
            inventory.setItem(49, item(Material.BARRIER, messages.raw("battle.gui.history-back-name"), List.of()));
        }));
    }

    private String soloRank(UUID player) {
        List<Map.Entry<UUID, TeamService.SoloStats>> ranked = teams.soloRanked();
        int index = -1;
        for (int i = 0; i < ranked.size(); i++) if (ranked.get(i).getKey().equals(player)) { index = i; break; }
        return coloredRank(index + 1);
    }

    private void queueSolo(Player player) {
        if (!queueEntryAllowed(player)) return;
        UUID id = player.getUniqueId();
        if (soloQueue.containsKey(id) || byPlayer.containsKey(id) || awaitingTeamSelection(id)) {
            messages.send(player, "battle.already-queued"); return;
        }
        if (soloQueue.size() >= queueLimit(true)) { messages.send(player, "battle.queue-full"); return; }
        if (pendingAccountChecks.contains(id)) { messages.send(player, "account.checking"); return; }
        UUID requestId = UUID.randomUUID();
        pendingSoloQueueRequests.put(id, requestId);
        long revision = queueRevision;
        ensureAccountEligible(List.of(id), player, () -> {
            if (revision == queueRevision && pendingSoloQueueRequests.remove(id, requestId)) queueSoloAfterAccount(player);
        }, () -> pendingSoloQueueRequests.remove(id, requestId));
    }

    private void queueSoloAfterAccount(Player player) {
        if (!queueEntryAllowed(player)) return;
        if (accountUpdateLeaseActive(player.getUniqueId())) { messages.send(player, "account.change-in-progress"); return; }
        if (!enabled(player) || !plugin.getConfig().getBoolean("battles.solo.enabled", true)) { messages.send(player, "module-disabled"); return; }
        if (teams.soloResultPending(player.getUniqueId())) { messages.send(player, "battle.solo-result-pending"); return; }
        // Waiting entries may finish admission during a membership edit; match assignment still waits for its commit.
        if (!availableForBattleEntry(player, true) || byPlayer.containsKey(player.getUniqueId()) || soloQueue.containsKey(player.getUniqueId())) { messages.send(player, "battle.already-queued"); return; }
        if (soloQueue.size() >= queueLimit(true)) { messages.send(player, "battle.queue-full"); return; }
        // A request begun before team roster selection may finish and wait while that selection is pending.
        soloQueue.put(player.getUniqueId(), new Queued(System.currentTimeMillis()));
        messages.send(player, "battle.solo-queued");
        notifyArenaShortage(player);
        announceQueue(true);
        refreshSoloMenu(player);
    }

    private void cancelSoloQueue(Player player) {
        cancelSoloQueueEntry(player.getUniqueId());
        refreshSoloMenu(player);
    }

    /** Bounds full-pair sorting without changing admitted players' matchmaking priority. */
    private int queueLimit(boolean solo) {
        return Math.max(1, Math.min(300, plugin.getConfig().getInt(solo
            ? "battles.solo.max-waiting-players" : "battles.queue.max-waiting-teams", solo ? 300 : 150)));
    }

    private void announceQueue(boolean solo) {
        long now = System.currentTimeMillis();
        if (now < (solo ? nextSoloQueueAnnouncementAt : nextTeamQueueAnnouncementAt)) return;
        long interval = Math.max(1, Math.min(3600, plugin.getConfig().getLong("battles.queue.announcement-cooldown-seconds", 60))) * 1000L;
        if (solo) nextSoloQueueAnnouncementAt = now + interval; else nextTeamQueueAnnouncementAt = now + interval;
        messages.broadcastWithoutPrefix(solo ? "battle.public-solo-queue-announcement" : "battle.public-queue-announcement");
    }

    private void tickSoloQueue(long now) {
        if (!queuesEnabled()) return;
        long timeout = plugin.getConfig().getLong("battles.solo.queue-timeout-seconds", 0);
        soloQueue.entrySet().removeIf(entry -> {
            Player player = Bukkit.getPlayer(entry.getKey());
            Team team = teams.byPlayer(entry.getKey());
            if (player != null && (teams.membershipChangePending(entry.getKey()) || team != null && teams.rosterChangePending(team))) return false;
            boolean cancel = player == null || byPlayer.containsKey(entry.getKey()) || teams.soloResultPending(entry.getKey())
                || player != null && !availableForBattleEntry(player)
                || timeout > 0 && now - entry.getValue().queuedAt >= timeout * 1000L;
            if (cancel && player != null) { messages.send(player, "battle.solo-queue-cancelled"); refreshSoloMenu(player); }
            return cancel;
        });
        for (var entry : new ArrayList<>(soloQueue.entrySet())) {
            AccountService.AccountDecision accountState = accountDecision(entry.getKey());
            if (accountState == AccountService.AccountDecision.BAN_REQUIRED || accountState == AccountService.AccountDecision.LINK_REQUIRED || accountState == AccountService.AccountDecision.AUTH_REQUIRED) {
                soloQueue.remove(entry.getKey());
                Player player = Bukkit.getPlayer(entry.getKey());
                if (player != null) {
                    sendAccountDecision(player, accountState);
                    messages.send(player, "battle.solo-queue-cancelled");
                    refreshSoloMenu(player);
                }
            } else if (accountState == AccountService.AccountDecision.UNKNOWN) {
                refreshRosterAccountStates(List.of(entry.getKey()));
            }
        }
        // Continue cancellations/account refresh above, but do not build/sort pairs
        // when this sweep cannot reserve an arena for even one match.
        if (!arenaCapacityAvailable()) return;
        if (soloPlan != null) {
            if (!soloPlan.isDone()) return; // At most one bounded planning job; never wait on a worker.
            CompletableFuture<SoloPlan> completed = soloPlan;
            soloPlan = null;
            if (completed.isCancelled()) return;
            if (completed.isCompletedExceptionally()) {
                try { completed.join(); }
                catch (java.util.concurrent.CompletionException error) {
                    plugin.getLogger().log(java.util.logging.Level.WARNING, "Solo matchmaking planning failed", error.getCause());
                }
                return;
            }
            SoloPlan plan = completed.getNow(null);
            if (plan == null || stopping || plan.revision != queueRevision) return;
            int currentLimit = plugin.getConfig().getInt("battles.solo.match-point-difference", 150);
            long currentWait = Math.max(0L, plugin.getConfig().getLong("battles.solo.pool-wait-seconds", 10)) * 1000L;
            if (plan.pointLimit != currentLimit || plan.poolWaitMillis != currentWait) return;
            for (SoloQueuePair pair : plan.pairs) {
                SoloCandidate a = pair.a, b = pair.b;
                // Identity rejects a cancelled/rejoined queue entry, even within the same millisecond.
                if (soloQueue.get(a.id) != a.queued || soloQueue.get(b.id) != b.queued
                    || teams.soloStats(a.id).points() != a.points || teams.soloStats(b.id).points() != b.points) continue;
                if (!arenaCapacityAvailable()) break;
                Player playerA = Bukkit.getPlayer(a.id), playerB = Bukkit.getPlayer(b.id);
                if (playerA == null || playerB == null || !startSoloMatch(playerA, playerB, competitiveSoloEnabled())) continue;
                refreshSoloMenu(playerA); refreshSoloMenu(playerB);
            }
            return;
        }
        int pointLimit = plugin.getConfig().getInt("battles.solo.match-point-difference", 150);
        long poolWaitMillis = Math.max(0L, plugin.getConfig().getLong("battles.solo.pool-wait-seconds", 10)) * 1000L;
        List<SoloCandidate> candidates = new ArrayList<>();
        Map<UUID, Set<UUID>> allies = new HashMap<>();
        for (var entry : soloQueue.entrySet()) {
            UUID id = entry.getKey();
            Player player = Bukkit.getPlayer(id);
            Team team = teams.byPlayer(id);
            if (player == null || !availableForBattleEntry(player) || awaitingTeamSelection(id)
                || team != null && teams.rosterChangePending(team)
                || accountDecision(id) != AccountService.AccountDecision.ALLOWED || accountUpdateLeaseActive(id)) continue;
            UUID teamId = team == null ? null : team.id();
            Set<UUID> friendly = team == null ? Set.of() : allies.computeIfAbsent(teamId,
                ignored -> teams.alliances().allies(team).stream().map(Team::id).collect(java.util.stream.Collectors.toUnmodifiableSet()));
            candidates.add(new SoloCandidate(id, entry.getValue(), teams.soloStats(id).points(), teamId, friendly));
        }
        if (candidates.size() < 2) return;
        List<SoloCandidate> snapshot = List.copyOf(candidates);
        long revision = queueRevision;
        CompletableFuture<SoloPlan> result = new CompletableFuture<>();
        soloPlan = result;
        try {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                try { if (!result.isCancelled()) result.complete(planSolo(snapshot, now, pointLimit, poolWaitMillis, revision)); }
                catch (Throwable error) { result.completeExceptionally(error); }
            });
        } catch (RuntimeException error) { soloPlan = null; throw error; }
    }

    // Pure snapshot computation: no Bukkit, team service, configuration or live queue reads.
    private static SoloPlan planSolo(List<SoloCandidate> snapshot, long now, int pointLimit, long poolWaitMillis, long revision) {
        List<SoloCandidate> pending = new ArrayList<>(snapshot);
        pending.sort(Comparator.comparingLong(candidate -> candidate.queued.queuedAt));
        List<SoloQueuePair> pairs = new ArrayList<>();
        for (int i = 0; i < pending.size(); i++) {
            SoloCandidate a = pending.get(i);
            for (int j = i + 1; j < pending.size(); j++) {
                SoloCandidate b = pending.get(j);
                if (a.team != null && b.team != null && (a.team.equals(b.team) || a.allies.contains(b.team))) continue;
                long difference = Math.abs((long) a.points - b.points);
                boolean immediate = pointLimit <= 0 || difference <= pointLimit;
                if (immediate || now - a.queued.queuedAt >= poolWaitMillis && now - b.queued.queuedAt >= poolWaitMillis)
                    pairs.add(new SoloQueuePair(a, b, difference, immediate));
            }
        }
        pairs.sort(Comparator.comparing(SoloQueuePair::immediate).reversed()
            .thenComparingLong(SoloQueuePair::pointDifference)
            .thenComparingLong(pair -> Math.max(pair.a.queued.queuedAt, pair.b.queued.queuedAt))
            .thenComparingLong(pair -> Math.min(pair.a.queued.queuedAt, pair.b.queued.queuedAt)));
        return new SoloPlan(revision, pointLimit, poolWaitMillis, pairs);
    }

    private boolean startSoloMatch(Player a, Player b, boolean ranked) {
        return startSoloMatch(a, b, ranked, false);
    }

    private boolean startSoloMatch(Player a, Player b, boolean ranked, boolean friendlyDuel) {
        List<UUID> roster = List.of(a.getUniqueId(), b.getUniqueId());
        AccountService.AccountDecision eligibility = accountDecision(roster);
        if (eligibility != AccountService.AccountDecision.ALLOWED || rosterHasAccountLease(roster)) {
            if (eligibility == AccountService.AccountDecision.UNKNOWN) refreshRosterAccountStates(roster);
            else if (eligibility != AccountService.AccountDecision.ALLOWED) {
                for (UUID id : roster) {
                    AccountService.AccountDecision status = accountDecision(id);
                    if (status != AccountService.AccountDecision.BAN_REQUIRED && status != AccountService.AccountDecision.LINK_REQUIRED && status != AccountService.AccountDecision.AUTH_REQUIRED) continue;
                    Player player = Bukkit.getPlayer(id);
                    if (player != null) sendAccountDecision(player, status);
                    soloQueue.remove(id);
                }
            }
            return false;
        }
        if (byPlayer.containsKey(a.getUniqueId()) || byPlayer.containsKey(b.getUniqueId())
            || !availableForBattleEntry(a) || !availableForBattleEntry(b)) return false;
        Team actualA = teams.byPlayer(a.getUniqueId()), actualB = teams.byPlayer(b.getUniqueId());
        if (!friendlyDuel && actualA != null && actualB != null && (actualA.id().equals(actualB.id()) || teams.alliances().areAllied(actualA, actualB))) return false;
        if (awaitingTeamSelection(a.getUniqueId()) || awaitingTeamSelection(b.getUniqueId())
            || actualA != null && teams.rosterChangePending(actualA) || actualB != null && teams.rosterChangePending(actualB)) return false;
        TeamService.SoloStats statsA = teams.soloStats(a.getUniqueId()), statsB = teams.soloStats(b.getUniqueId());
        Team sideA = Team.soloSide(a.getUniqueId(), a.getName(), statsA.points(), statsA.wins(), statsA.losses());
        Team sideB = Team.soloSide(b.getUniqueId(), b.getName(), statsB.points(), statsB.wins(), statsB.losses());
        Match match = new Match(UUID.randomUUID(), sideA, sideB, ranked, 1, System.currentTimeMillis());
        captureLootSettings(match);
        match.solo = true; match.friendlyDuel = friendlyDuel; match.status = MatchStatus.PREPARING;
        if (actualA != null) match.soloParticipantTeams.put(a.getUniqueId(), actualA.id());
        if (actualB != null) match.soloParticipantTeams.put(b.getUniqueId(), actualB.id());
        match.participants.add(a.getUniqueId()); match.participants.add(b.getUniqueId());
        match.participantSides.put(a.getUniqueId(), sideA); match.participantSides.put(b.getUniqueId(), sideB);
        match.candidates.put(sideA.id(), List.of(a)); match.candidates.put(sideB.id(), List.of(b));
        activeMatches.add(match); byPlayer.put(a.getUniqueId(), match); byPlayer.put(b.getUniqueId(), match);
        // Assignment and conflicting queue removals happen together on the server thread.
        soloQueue.remove(a.getUniqueId()); soloQueue.remove(b.getUniqueId());
        pendingSoloQueueRequests.remove(a.getUniqueId()); pendingSoloQueueRequests.remove(b.getUniqueId());
        cancelConflictingTeamQueues(a.getUniqueId(), "battle.queue-other-match");
        cancelConflictingTeamQueues(b.getUniqueId(), "battle.queue-other-match");
        closeSharedStorage(a);
        closeSharedStorage(b);
        messages.send(a, "battle.match-found", Map.of("team", a.getName(), "opponent", b.getName()));
        messages.send(b, "battle.match-found", Map.of("team", b.getName(), "opponent", a.getName()));
        prepareArena(match);
        return true;
    }

    private MatchStatus soloStatus(UUID player) {
        if (soloQueue.containsKey(player)) return MatchStatus.QUEUED;
        Match match = byPlayer.get(player);
        return match != null && match.solo ? match.status : MatchStatus.IDLE;
    }

    private Team teamFor(Match match, UUID player) { return match.participantSides.get(player); }

    private void refreshSoloMenu(Player player) {
        Inventory inventory = player.getOpenInventory().getTopInventory();
        if (inventory.getHolder() instanceof BattleMenu menu && menu.type == MenuType.SOLO) renderSolo(inventory, player);
    }

    public void command(Player player, Team team, String[] args) {
        if (!enabled(player)) return;
        if (team == null) { messages.send(player, "team.no-team"); return; }
        if (args.length == 0) { openMain(player, team, 0); return; }
        if (args[0].equalsIgnoreCase("history")) { openHistory(player, team, 0); return; }
        if (!team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
        Team target = teams.find(args[0]);
        if (target == null) { messages.send(player, "team.not-found"); return; }
        if (target.id().equals(team.id())) { messages.send(player, "battle.opponent-invalid"); return; }
        if (status(team) != MatchStatus.IDLE || status(target) != MatchStatus.IDLE) { messages.send(player, "battle.opponent-invalid"); return; }
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (onlineMembers(team).size() < minimum || onlineMembers(target).size() < minimum) { messages.send(player, "battle.opponent-invalid"); return; }
        LinkedHashMap<UUID, PracticeRequest> requests = incomingRequests.get(target.id());
        if (requests != null && requests.values().stream().anyMatch(existing -> existing.sourceTeam.equals(team.id()))) { messages.send(player, "battle.request-already-sent"); return; }
        if (requests != null && requests.size() >= plugin.getConfig().getInt("battles.max-practice-requests-per-team", 20)) { messages.send(player, "battle.request-limit"); return; }
        openRosterDraft(player, team, DraftPurpose.PRACTICE_REQUEST, onlineMembers(team), 0, target.id(), null);
    }

    public void openMain(Player player, Team team, int page) {
        if (!enabled(player) || team == null) return;
        if (resumeRosterSelection(player, team)) return;
        int pages = Math.max(1, (requestList(team).size() + REQUEST_SLOTS.length - 1) / REQUEST_SLOTS.length);
        int bounded = Math.max(0, Math.min(page, pages - 1));
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.MAIN, team.id(), bounded), 54, messages.raw("battle.gui.main-title"));
        renderMain(inventory, (BattleMenu) inventory.getHolder(), player);
        player.openInventory(inventory);
    }

    private boolean resumeRosterSelection(Player player, Team team) {
        Match match = byTeam.get(team.id());
        if (match == null || match.finished || match.status != MatchStatus.PREPARING
            || !match.rosterRequired.containsKey(team.id()) || !team.hasPermission(player.getUniqueId())) return false;
        openRosterSelection(player, match, team);
        return true;
    }

    public void openHistory(Player player, Team team, int page) {
        if (team == null) return;
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.HISTORY, team.id(), page), 54, messages.raw("battle.gui.history-title"));
        fillBorder(inventory, Material.LIGHT_BLUE_STAINED_GLASS_PANE, " ");
        teams.history(team, page * REQUEST_SLOTS.length, REQUEST_SLOTS.length).whenComplete((rows, error) -> deferHistory(() -> {
            if (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player || player.getOpenInventory().getTopInventory() != inventory) return;
            if (error != null) { messages.send(player, "battle.history-load-failed"); return; }
            for (int i = 0; i < rows.size() && i < REQUEST_SLOTS.length; i++) {
                TeamService.BattleRow row = rows.get(i);
                boolean won = team.id().toString().equals(row.winner());
                boolean draw = row.winner() == null;
                String opponentId = row.teamA().equals(team.id().toString()) ? row.teamB() : row.teamA();
                Team opponent = teams.byId(UUID.fromString(opponentId));
                String opponentName = opponent == null ? "Unknown" : opponent.name();
                int delta = row.teamA().equals(team.id().toString()) ? row.pointsA() : row.pointsB();
                inventory.setItem(REQUEST_SLOTS[i], item(draw ? Material.LIGHT_BLUE_DYE : won ? Material.LIME_DYE : Material.RED_DYE,
                    messages.text(draw ? "battle.gui.history-name-draw" : won ? "battle.gui.history-name-win" : "battle.gui.history-name-loss", Map.of("opponent", opponentName)),
                    messages.lines("battle.gui.history-lore", Map.of("type", row.ranked() ? "Ranked" : "Practice", "size", row.size(), "points", row.ranked() ? (delta >= 0 ? "&a+" : "&c") + delta : "&8No Change", "duration", formatDuration(row.duration()), "date", new SimpleDateFormat("dd MMM yyyy").format(new Date(row.endedAt()))))));
            }
            ((BattleMenu) inventory.getHolder()).hasNext = rows.size() == REQUEST_SLOTS.length;
            List<String> pageLore = messages.lines("battle.gui.history-page-lore", Map.of("page", page + 1, "pages", rows.size() == REQUEST_SLOTS.length ? "?" : page + 1));
            inventory.setItem(45, page > 0 ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Previous")), pageLore) : item(Material.ARROW, messages.text("battle.gui.no-page-name", Map.of("direction", "Previous")), List.of()));
            inventory.setItem(53, rows.size() == REQUEST_SLOTS.length ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Next")), pageLore) : item(Material.ARROW, messages.text("battle.gui.no-page-name", Map.of("direction", "Next")), List.of()));
            inventory.setItem(49, item(Material.BARRIER, messages.raw("battle.gui.history-back-name"), List.of()));
            styleTeamMenu(inventory);
        }));
        player.openInventory(inventory);
    }

    private void renderMain(Inventory inventory, BattleMenu menu, Player viewer) {
        Team team = teams.byId(menu.teamId);
        if (team == null) return;
        inventory.clear(); menu.slotIds.clear();
        MatchStatus state = status(team);
        Material border = switch (state) {
            case QUEUED -> Material.YELLOW_STAINED_GLASS_PANE;
            case PLAYER_BUSY -> Material.YELLOW_STAINED_GLASS_PANE;
            case PREPARING -> Material.ORANGE_STAINED_GLASS_PANE;
            case ACTIVE, LOOT, RESTORING -> Material.RED_STAINED_GLASS_PANE;
            default -> Material.GREEN_STAINED_GLASS_PANE;
        };
        String borderText = switch (state) {
            case QUEUED -> messages.raw("battle.gui.status-queued");
            case PLAYER_BUSY -> messages.raw("battle.gui.status-player-busy");
            case PREPARING -> messages.raw("battle.gui.status-preparing");
            case ACTIVE, LOOT -> messages.raw("battle.gui.status-active");
            case RESTORING -> messages.raw("battle.gui.status-restoring");
            default -> messages.raw("battle.gui.status-idle");
        };
        fillBorder(inventory, border, borderText);
        ItemStack ownerHead = teamBanner(team, messages.text("battle.gui.owner-name", Map.of("team", team.name())), messages.lines("battle.gui.owner-lore", Map.of("prefix", team.prefix(), "owner", playerName(team.owner()), "members", team.members().size(), "limit", teams.memberCap(team), "online", onlineMembers(team).size(), "points", pointsText(team), "rank", rankingText(team), "wins", team.wins(), "losses", team.losses())));
        inventory.setItem(4, ownerHead);
        List<PracticeRequest> requests = requestList(team);
        int start = menu.page * REQUEST_SLOTS.length;
        if (requests.isEmpty()) inventory.setItem(22, item(Material.GRAY_DYE, messages.raw("battle.gui.no-requests-name"), messages.list("battle.gui.no-requests-lore")));
        for (int i = 0; i < REQUEST_SLOTS.length && start + i < requests.size(); i++) {
            PracticeRequest request = requests.get(start + i);
            Team challenger = teams.byId(request.sourceTeam);
            if (challenger == null) continue;
            int size = request.roster.size();
            inventory.setItem(REQUEST_SLOTS[i], teamBanner(challenger, messages.text("battle.gui.request-name", Map.of("team", challenger.name())), messages.lines("battle.gui.request-lore", Map.of("owner", playerName(challenger.owner()), "points", pointsText(challenger), "rank", rankingText(challenger), "their_online", onlineMembers(challenger).size(), "your_online", onlineMembers(team).size(), "size", size))));
            menu.slotIds.put(REQUEST_SLOTS[i], request.id);
        }
        int pages = Math.max(1, (requests.size() + REQUEST_SLOTS.length - 1) / REQUEST_SLOTS.length);
        List<String> pageLore = messages.lines("battle.gui.page-lore", Map.of("page", menu.page + 1, "pages", pages));
        menu.hasNext = menu.page + 1 < pages;
        inventory.setItem(48, menu.page > 0 ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Previous")), pageLore) : item(Material.ARROW, messages.text("battle.gui.no-page-name", Map.of("direction", "Previous")), List.of()));
        inventory.setItem(50, menu.page + 1 < pages ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Next")), pageLore) : item(Material.ARROW, messages.text("battle.gui.no-page-name", Map.of("direction", "Next")), List.of()));
        renderQueueButton(inventory, team, state);
        inventory.setItem(45, item(Material.BOOK, messages.raw("battle.gui.team-history-name"), messages.lines("battle.gui.team-history-lore", Map.of("wins", team.wins(), "losses", team.losses()))));
        inventory.setItem(53, item(Material.BARRIER, "§cBack", List.of("§b➜ Return to Team")));
        styleTeamMenu(inventory);
    }

    private void deferHistory(Runnable action) {
        if (stopping || !plugin.isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!stopping && plugin.isEnabled()) action.run();
            });
        } catch (org.bukkit.plugin.IllegalPluginAccessException shutdown) {
            // An SQL completion racing plugin disable must not schedule a late GUI mutation.
        }
    }

    private void renderQueueButton(Inventory inventory, Team team, MatchStatus state) {
        if (state == MatchStatus.IDLE && !queuesEnabled()) {
            inventory.setItem(49, item(Material.BARRIER, messages.raw("battle.gui.queues-disabled-name"), List.of(messages.raw("battle.gui.queues-disabled-description"))));
            return;
        }
        switch (state) {
            case IDLE -> inventory.setItem(49, item(Material.DIAMOND_SWORD, messages.raw("battle.gui.ranked-name"), arenaDemandLore(messages.lines("battle.gui.ranked-lore", Map.of("online", onlineMembers(team).size(), "minimum", plugin.getConfig().getInt("battles.minimum-players", 2))))));
            case QUEUED -> {
                Queued queued = queue.get(team.id());
                int rosterSize = queued == null ? 0 : queued.roster.size();
                inventory.setItem(49, item(Material.BARRIER, messages.raw("battle.gui.ranked-cancel-name"), arenaDemandLore(messages.lines("battle.gui.ranked-cancel-lore", Map.of("time", formatDuration((int) queueSeconds(team)), "online", onlineMembers(team).size(), "roster", rosterSize)))));
            }
            case PLAYER_BUSY -> inventory.setItem(49, item(Material.CLOCK, messages.raw("battle.gui.player-busy-name"), messages.lines("battle.gui.player-busy-lore", Map.of("opponent", opponentName(team)))));
            case PREPARING -> {
                Match match = byTeam.get(team.id()); if (match == null) match = matchForTeam(team); int size = match == null ? 0 : match.battleSize;
                inventory.setItem(49, item(Material.CLOCK, messages.raw("battle.gui.match-found-name"), messages.lines("battle.gui.match-found-lore", Map.of("opponent", opponentName(team), "size", size))));
            }
            case ACTIVE, LOOT -> inventory.setItem(49, item(Material.IRON_SWORD, messages.raw(state == MatchStatus.LOOT ? "battle.gui.loot-name" : "battle.gui.battle-name"), messages.lines("battle.gui.battle-lore", Map.of("opponent", opponentName(team), "alive", aliveCount(team), "opponent_alive", opponentAlive(team)))));
            case RESTORING -> inventory.setItem(49, item(Material.CLOCK, messages.raw("battle.gui.restoring-name"), messages.list("battle.gui.restoring-lore")));
        }
    }

    private void openRequestConfirmation(Player player, Team team, PracticeRequest request) {
        Team opponent = teams.byId(request.sourceTeam);
        if (opponent == null) return;
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.CONFIRM, team.id(), 0, request.id), 27, messages.raw("battle.gui.request-title"));
        inventory.setItem(11, item(Material.RED_CONCRETE, messages.raw("battle.gui.request-decline-name"), messages.list("battle.gui.request-decline-lore")));
        int size = request.roster.size();
        Map<String, ?> detail = Map.of("owner", playerName(opponent.owner()), "points", pointsText(opponent), "rank", rankingText(opponent), "their_online", onlineMembers(opponent).size(), "your_online", onlineMembers(team).size(), "size", size);
        inventory.setItem(13, teamBanner(opponent, messages.text("battle.gui.request-name", Map.of("team", opponent.name())), messages.lines("battle.gui.request-info-lore", detail)));
        inventory.setItem(15, item(Material.LIME_CONCRETE, messages.raw("battle.gui.request-accept-name"), messages.lines("battle.gui.request-accept-lore", Map.of("size", size))));
        inventory.setItem(26, item(Material.BARRIER, "§cBack", List.of()));
        styleTeamMenu(inventory);
        player.openInventory(inventory);
    }

    private void openRosterView(Player player, Team opponent) { openRosterView(player, opponent, 0); }

    private void openRosterView(Player player, Team opponent, int page) {
        Team own = teams.byPlayer(player.getUniqueId());
        if (own == null || teams.byId(opponent.id()) != opponent) return;
        List<Map.Entry<UUID, Team.Role>> roster = opponent.members().entrySet().stream()
            .sorted(Comparator.comparingInt(entry -> entry.getValue().ordinal())).toList();
        int bounded = Math.max(0, Math.min(page, Math.max(0, (roster.size()-1)/45)));
        BattleMenu menu = new BattleMenu(MenuType.ROSTER_VIEW, own.id(), bounded, opponent.id());
        Inventory inventory = Bukkit.createInventory(menu, 54, messages.text("battle.gui.roster-title", Map.of("team", opponent.name())));
        for (int index = bounded*45; index < Math.min(roster.size(), (bounded+1)*45); index++) {
            UUID member = roster.get(index).getKey(); Team.Role role = roster.get(index).getValue();
            boolean online = Bukkit.getPlayer(member) != null;
            ItemStack head = head(member, messages.text("battle.gui.roster-member-name", Map.of("player", playerName(member))),
                messages.lines("battle.gui.roster-member-lore", Map.of("role", role.name(), "status", online ? "&aOnline" : "&cOffline")));
            var meta = head.getItemMeta(); meta.setEnchantmentGlintOverride(online); head.setItemMeta(meta);
            inventory.setItem(index-bounded*45, head);
        }
        if (bounded > 0) inventory.setItem(48, item(Material.ARROW, "§bPrevious", List.of()));
        menu.hasNext = (bounded+1)*45 < roster.size();
        if (menu.hasNext) inventory.setItem(50, item(Material.ARROW, "§bNext", List.of()));
        inventory.setItem(53, item(Material.BARRIER, "§cBack", List.of()));
        styleTeamMenu(inventory);
        player.openInventory(inventory);
    }

    private boolean enabled(Player player) {
        if (!plugin.getConfig().getBoolean("battles.enabled", true)) { messages.send(player, "module-disabled"); return false; }
        World world = Bukkit.getWorld(plugin.getConfig().getString("battles.arena-world", "teambattles"));
        if (world == null) { messages.send(player, "battle.unavailable"); return false; }
        return true;
    }

    private boolean competitiveSoloEnabled() {
        return plugin.getConfig().getBoolean("competitive.enabled", true)
            && plugin.getConfig().getBoolean("competitive.solo-points", true)
            && plugin.getConfig().getBoolean("battles.points.enabled", true);
    }

    private boolean competitiveTeamEnabled() {
        return plugin.getConfig().getBoolean("competitive.enabled", true)
            && plugin.getConfig().getBoolean("competitive.team-points", true)
            && plugin.getConfig().getBoolean("battles.points.enabled", true);
    }

    private AccountService.AccountDecision accountDecision(UUID playerId) {
        return accounts == null ? AccountService.AccountDecision.ALLOWED : accounts.decision(playerId);
    }

    private AccountService.AccountDecision accountDecision(Collection<UUID> playerIds) {
        if (accounts == null || !accounts.enabled()) return AccountService.AccountDecision.ALLOWED;
        boolean banned = false, linkRequired = false, authRequired = false, unknown = false;
        for (UUID id : playerIds) {
            switch (accountDecision(id)) {
                case ALLOWED -> { }
                case BAN_REQUIRED -> banned = true;
                case LINK_REQUIRED -> linkRequired = true;
                case AUTH_REQUIRED -> authRequired = true;
                case UNKNOWN -> unknown = true;
            }
        }
        if (banned) return AccountService.AccountDecision.BAN_REQUIRED;
        if (unknown) return AccountService.AccountDecision.UNKNOWN;
        if (authRequired) return AccountService.AccountDecision.AUTH_REQUIRED;
        return linkRequired ? AccountService.AccountDecision.LINK_REQUIRED : AccountService.AccountDecision.ALLOWED;
    }

    private void sendAccountDecision(Player player, AccountService.AccountDecision decision) {
        switch (decision) {
            case BAN_REQUIRED -> messages.send(player, "account.banned");
            case LINK_REQUIRED -> messages.send(player, "account.link-required");
            case AUTH_REQUIRED -> messages.send(player, "account.auth-required");
            case UNKNOWN -> messages.send(player, authenticationMessage(player.getUniqueId()));
            case ALLOWED -> { }
        }
    }

    private List<String> accountLore(UUID playerId, List<String> lore) {
        if (accounts == null || !accounts.enabled()) return lore;
        List<String> result = new ArrayList<>(lore);
        switch (accountDecision(playerId)) {
            case BAN_REQUIRED -> result.add(messages.raw("account.banned"));
            case LINK_REQUIRED -> result.add(messages.raw("account.cracked-roster-lore"));
            case AUTH_REQUIRED -> result.add(messages.raw("account.auth-required"));
            case UNKNOWN -> result.add(messages.raw(authenticationMessage(playerId)));
            case ALLOWED -> { }
        }
        return result;
    }

    private String authenticationMessage(UUID playerId) {
        return accounts != null && accounts.authenticationUnavailable(playerId) ? "account.authentication-down" : "account.fetching";
    }

    private List<String> rosterAccountLore(UUID playerId, boolean active) {
        boolean allowed = accountDecision(playerId) == AccountService.AccountDecision.ALLOWED;
        List<String> base = messages.list(active ? "battle.gui.roster-active-lore" : allowed ? "battle.gui.roster-benched-lore" : "battle.gui.roster-blocked-lore");
        return accountLore(playerId, base);
    }

    private void refreshRosterAccountStates(Collection<UUID> playerIds) {
        if (accounts == null || !accounts.enabled()) return;
        for (UUID id : playerIds) {
            if (accountDecision(id) == AccountService.AccountDecision.UNKNOWN) accounts.getOrRefresh(id).exceptionally(error -> null);
        }
    }

    private boolean rosterHasAccountLease(Collection<UUID> playerIds) {
        for (UUID id : playerIds) if (accountUpdateLeaseActive(id)) return true;
        return false;
    }

    private void notifyRoster(AccountService.AccountDecision decision, Collection<UUID> playerIds) {
        for (UUID id : playerIds) {
            if (accountDecision(id) != decision) continue;
            Player player = Bukkit.getPlayer(id);
            if (player != null) sendAccountDecision(player, decision);
        }
    }

    private void notifyRosterAccountFailures(Collection<UUID> playerIds) {
        for (UUID id : playerIds) {
            AccountService.AccountDecision status = accountDecision(id);
            if (status != AccountService.AccountDecision.BAN_REQUIRED && status != AccountService.AccountDecision.LINK_REQUIRED && status != AccountService.AccountDecision.AUTH_REQUIRED) continue;
            Player player = Bukkit.getPlayer(id);
            if (player != null) sendAccountDecision(player, status);
        }
    }

    private void ensureAccountEligible(Collection<UUID> playerIds, Player actor, Runnable onAllowed) {
        ensureAccountEligible(playerIds, actor, onAllowed, () -> {});
    }

    private CompletableFuture<Void> checkAccounts(Collection<UUID> playerIds, boolean refresh) {
        try {
            CompletableFuture<?>[] checks = playerIds.stream().distinct()
                .map(id -> refresh ? accounts.refresh(id) : accounts.getOrRefresh(id)).toArray(CompletableFuture[]::new);
            long timeout = Math.max(5, Math.min(60, plugin.getConfig().getLong("battles.recovery-save-timeout-seconds", 20)));
            // Time out our aggregate, not the shared per-player account requests.
            return CompletableFuture.allOf(checks).orTimeout(timeout, TimeUnit.SECONDS);
        } catch (RuntimeException error) { return CompletableFuture.failedFuture(error); }
    }

    private void ensureAccountEligible(Collection<UUID> playerIds, Player actor, Runnable onAllowed, Runnable onComplete) {
        List<UUID> ids = playerIds.stream().distinct().toList();
        if (ids.isEmpty()) { messages.send(actor, "battle.opponent-invalid"); onComplete.run(); return; }
        if (!(plugin instanceof StrafeSMPCore)) {
            ensureAccountsEligible(ids, actor, onAllowed, onComplete);
            return;
        }
        PointsStore points = competitivePoints();
        if (points != null && !points.competitiveRegionConfigured()) {
            messages.send(actor, "battle.region-config-invalid");
            onComplete.run();
            return;
        }
        if (points == null || !points.competitiveReady()) {
            messages.send(actor, "battle.region-unavailable");
            onComplete.run();
            return;
        }
        UUID actorId = actor.getUniqueId();
        if (!pendingCompetitiveRegionChecks.add(actorId)) {
            messages.send(actor, "battle.region-checking");
            onComplete.run();
            return;
        }
        messages.send(actor, "battle.region-checking");
        points.checkCompetitiveRegions(ids).whenComplete((result, error) -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    pendingCompetitiveRegionChecks.remove(actorId);
                    if (stopping || !actor.isOnline() || Bukkit.getPlayer(actorId) != actor) {
                        onComplete.run();
                        return;
                    }
                    if (error != null) {
                        messages.send(actor, "battle.region-unavailable");
                        onComplete.run();
                        return;
                    }
                    if (!points.configuredRegionMatches(result.serverRegion())) {
                        messages.send(actor, "battle.region-config-mismatch", Map.of(
                            "configured-region", points.configuredCompetitiveRegion(), "api-region", result.serverRegion()));
                        onComplete.run();
                        return;
                    }
                    for (UUID id : ids) {
                        String lockedRegion = result.assignedRegion(id);
                        if (lockedRegion != null && !lockedRegion.equals(result.serverRegion())) {
                            messages.send(actor, "battle.region-mismatch", Map.of(
                                "player", playerName(id), "locked-region", lockedRegion, "server-region", result.serverRegion()));
                            onComplete.run();
                            return;
                        }
                    }
                    ensureAccountsEligible(ids, actor, onAllowed, onComplete);
                });
            } catch (RuntimeException pluginStopping) {
                pendingCompetitiveRegionChecks.remove(actorId);
            }
        });
    }

    private PointsStore competitivePoints() {
        if (!(plugin instanceof StrafeSMPCore core) || core.getDatabase() == null) return null;
        return core.getDatabase().points();
    }

    private void ensureAccountsEligible(Collection<UUID> playerIds, Player actor, Runnable onAllowed, Runnable onComplete) {
        if (accounts == null || !accounts.enabled()) {
            try { onAllowed.run(); } finally { onComplete.run(); }
            return;
        }
        List<UUID> ids = playerIds.stream().distinct().toList();
        if (ids.isEmpty()) { messages.send(actor, "battle.opponent-invalid"); onComplete.run(); return; }
        for (UUID id : ids) {
            if (accountUpdateLeaseActive(id)) { messages.send(actor, "account.change-in-progress"); onComplete.run(); return; }
        }
        if (!pendingAccountChecks.add(actor.getUniqueId())) { messages.send(actor, "account.checking"); onComplete.run(); return; }
        messages.send(actor, "account.checking");
        checkAccounts(ids, true).whenComplete((ignored, error) -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    pendingAccountChecks.remove(actor.getUniqueId());
                    try {
                        if (stopping || !actor.isOnline() || Bukkit.getPlayer(actor.getUniqueId()) != actor) return;
                        if (ids.stream().anyMatch(this::accountUpdateLeaseActive)) { messages.send(actor, "account.change-in-progress"); return; }
                        AccountService.AccountDecision current = accountDecision(ids);
                        AccountService.AccountDecision refreshed = error == null ? current
                            : current == AccountService.AccountDecision.BAN_REQUIRED ? current : AccountService.AccountDecision.UNKNOWN;
                        if (refreshed == AccountService.AccountDecision.ALLOWED) onAllowed.run();
                        else sendAccountDecision(actor, refreshed);
                    } finally { onComplete.run(); }
                });
            } catch (RuntimeException pluginStopping) {
                pendingAccountChecks.remove(actor.getUniqueId());
            }
        });
    }

    private void loadRosterAccounts(Player actor, Team team, List<Player> candidates, Runnable open) {
        if (accounts == null || !accounts.enabled()) { open.run(); return; }
        if (!pendingRosterOpens.add(team.id())) { messages.send(actor, "account.checking"); return; }
        checkAccounts(candidates.stream().map(Player::getUniqueId).toList(), false).whenComplete((ignored, error) -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    pendingRosterOpens.remove(team.id());
                    if (stopping || !actor.isOnline() || Bukkit.getPlayer(actor.getUniqueId()) != actor || teams.byId(team.id()) != team) return;
                    // Unknown/error states remain benched and cannot be activated until a later refresh.
                    open.run();
                });
            } catch (RuntimeException pluginStopping) {
                pendingRosterOpens.remove(team.id());
            }
        });
    }

    private void tick() {
        long now = System.currentTimeMillis();
        updateArenaDemand();
        pollActiveTierBanStatus(now);
        for (var requestMap : incomingRequests.values()) {
            Iterator<PracticeRequest> iterator = requestMap.values().iterator();
            while (iterator.hasNext()) {
                PracticeRequest request = iterator.next();
                Team source = teams.byId(request.sourceTeam);
                boolean sourceRosterUnavailable = teams.byId(request.targetTeam) == null || source == null || !teams.rosterChangePending(source)
                    && !rosterOnlineAndValid(source, request.roster);
                if (request.expiresAt <= now || sourceRosterUnavailable) {
                    iterator.remove();
                    Team target = teams.byId(request.targetTeam);
                    if (target != null) { notifyLeaders(target, "battle.request-expired", Map.of()); refreshOpenMenus(target.id()); }
                    if (source != null) notifyLeaders(source, "battle.request-expired", Map.of());
                }
            }
        }
        incomingRequests.values().removeIf(Map::isEmpty);
        tickQueue(now);
        tickSoloQueue(now);
        for (Match match : new HashSet<>(activeMatches)) tickMatch(match, now);
        enforceArenaPositions();
        if (now >= nextGuiUpdate) { nextGuiUpdate = now + 1000; refreshAllBattleMenus(); }
    }

    public ArenaCellService arenaCells() { return arenaCells; }

    public void visitArenaCell(Player player, String cellId) {
        if (!serverAdmin(player)) return;
        Match active = activeMatches.stream().filter(match -> match.cellLease != null && match.cellLease.id().equals(cellId)).findFirst().orElse(null);
        if (active != null) {
            if (active.status != MatchStatus.ACTIVE) { player.sendMessage(Component.text("This arena is busy preparing or returning its players.", NamedTextColor.RED)); return; }
            beginSpectating(player, null, active);
            return;
        }
        ArenaCellService.CellInfo cell = arenaCells.cells().stream().filter(info -> info.id().equals(cellId)).findFirst().orElse(null);
        if (cell == null || !(cell.state().equals("READY") || cell.state().equals("EDITING") || cell.state().startsWith("DISABLED"))) {
            player.sendMessage(Component.text("This arena is not available for inspection.", NamedTextColor.RED)); return;
        }
        if (!availableForBattleEntry(player) || soloQueue.containsKey(player.getUniqueId())
            || inTeamQueue(player.getUniqueId()) || awaitingTeamSelection(player.getUniqueId())) {
            messages.send(player, "battle.spectator-busy"); return;
        }
        int x = cell.minX() + cell.size() / 2, z = cell.minZ() + cell.size() / 2;
        if (!arenaCells.beginInspection(cellId)) return;
        cell.world().getChunkAtAsync(x >> 4, z >> 4, false, false).whenComplete((chunk, error) -> {
            if (stopping || !plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                ArenaCellService.CellInfo current = arenaCells.cells().stream().filter(info -> info.id().equals(cellId)).findFirst().orElse(null);
                if (!player.isOnline() || error != null || chunk == null || current == null
                    || !(current.state().equals("READY") || current.state().equals("EDITING") || current.state().startsWith("DISABLED")) || !availableForBattleEntry(player)) return;
                if (!cell.world().isChunkLoaded(x >> 4, z >> 4)) return;
                chunk.addPluginChunkTicket(plugin);
                try {
                int y = cell.world().getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                teleport(player, new Location(cell.world(), x + .5, y + 1.1, z + .5));
                } finally { chunk.removePluginChunkTicket(plugin); }
                } finally { arenaCells.endInspection(cellId); }
            });
        });
    }

    private boolean arenaCapacityAvailable() {
        long pending = activeMatches.stream().filter(match -> !match.finished
            && match.status == MatchStatus.PREPARING && match.cellLease == null).count();
        return arenaCells.readyCount() > pending;
    }

    private List<String> arenaDemandLore(List<String> lore) {
        if (!arenaCells.shortage()) return lore;
        List<String> result = new ArrayList<>(lore);
        // Keep the normal tooltip style: warning before points or the final action.
        int insertion = result.size();
        for (int i = 0; i < result.size(); i++) {
            String plain = org.bukkit.ChatColor.stripColor(result.get(i));
            if (plain != null && (plain.startsWith("Your points:") || plain.startsWith("Click to"))) { insertion = i; break; }
        }
        List<String> warning = new ArrayList<>(messages.list("battle.gui.arena-high-demand-lore"));
        warning.add("");
        result.addAll(insertion, warning);
        return result;
    }

    private void notifyArenaShortage(Player player) {
        if (arenaCells.shortage() && shortageNotified.add(player.getUniqueId())) messages.send(player, "battle.arena-high-demand");
    }

    private void updateArenaDemand() {
        Set<UUID> waiting = new HashSet<>(soloQueue.keySet());
        for (Queued queued : queue.values()) waiting.addAll(queued.roster);
        arenaCells.setDemand(soloQueue.size() / 2 + queue.size() / 2);
        shortageNotified.retainAll(waiting);
        if (!arenaCells.shortage()) { shortageNotified.clear(); return; }
        for (UUID id : waiting) { Player player = Bukkit.getPlayer(id); if (player != null) notifyArenaShortage(player); }
    }

    private void pollActiveTierBanStatus(long now) {
        if (accounts == null || !accounts.enabled() || tierBanStatusPollInFlight || now < nextTierBanStatusPollAt) return;
        nextTierBanStatusPollAt = now + TimeUnit.SECONDS.toMillis(5);
        List<UUID> participants = activeMatches.stream()
            .filter(match -> !match.finished && (match.status == MatchStatus.PREPARING || match.status == MatchStatus.ACTIVE))
            .flatMap(match -> match.participants.stream()).distinct().toList();
        if (participants.isEmpty()) return;
        tierBanStatusPollInFlight = true;
        long revision = accounts.moderationRevision();
        accounts.getTierBanned(participants).whenComplete((banned, error) -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    tierBanStatusPollInFlight = false;
                    if (revision != accounts.moderationRevision()) return;
                    if (error != null) {
                        plugin.getLogger().fine("Active tier-ban status check failed; ongoing matches are unchanged until a later check.");
                        return;
                    }
                    for (UUID playerId : banned) enforceTierBan(playerId);
                });
            } catch (RuntimeException pluginStopping) {
                tierBanStatusPollInFlight = false;
            }
        });
    }

    /** Called after moderation refreshes all local account snapshots, including possible captured-Discord alts. */
    public void enforceRefreshedTierBans(Collection<UUID> playerIds) {
        if (accounts == null || !accounts.enabled() || playerIds == null) return;
        for (UUID playerId : playerIds) {
            if (accountDecision(playerId) == AccountService.AccountDecision.BAN_REQUIRED) enforceTierBan(playerId);
        }
    }

    /** Called on the server thread only with a successful authoritative ban result. */
    public void enforceTierBan(UUID playerId) {
        AccountService.AccountDecision state = AccountService.AccountDecision.BAN_REQUIRED;
        nextTabRankRefresh = 0;
        pendingSoloQueueRequests.remove(playerId);
        if (soloQueue.remove(playerId) != null) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) { sendAccountDecision(player, state); messages.send(player, "battle.solo-queue-cancelled"); refreshSoloMenu(player); }
        }
        for (var entry : new ArrayList<>(queue.entrySet())) {
            if (!entry.getValue().roster.contains(playerId)) continue;
            if (queue.remove(entry.getKey(), entry.getValue())) {
                Team team = teams.byId(entry.getKey());
                if (team != null) { notifyLeaders(team, "account.banned", Map.of()); notifyRoster(state, entry.getValue().roster); refreshOpenMenus(team.id()); }
            }
        }
        for (var entry : new ArrayList<>(incomingRequests.entrySet())) {
            for (PracticeRequest request : new ArrayList<>(entry.getValue().values())) {
                if (!request.roster.contains(playerId)) continue;
                removeRequest(teams.byId(request.targetTeam), request);
                Team source = teams.byId(request.sourceTeam), target = teams.byId(request.targetTeam);
                if (source != null) notifyLeaders(source, "account.banned", Map.of());
                if (target != null) notifyLeaders(target, "account.banned", Map.of());
            }
        }
        for (RosterDraft draft : new ArrayList<>(rosterDrafts.values())) {
            if (!draft.activeRoster.remove(playerId)) continue;
            Player leader = Bukkit.getPlayer(draft.initiator);
            Team team = teams.byId(draft.teamId);
            if (leader != null && team != null) {
                messages.send(leader, "account.banned");
                renderRosterDraft(leader, team, draft);
            }
        }
        for (Match match : new HashSet<>(activeMatches)) {
            if (!match.participants.contains(playerId) || match.finished) continue;
            if (match.status == MatchStatus.PREPARING) abort(match, "A banned participant was removed before arena entry.");
            else if (match.status == MatchStatus.ACTIVE) forfeitForTierBan(match, playerId);
        }
        refreshAllBattleMenus();
    }

    private void tickQueue(long now) {
        if (!queuesEnabled()) return;
        Iterator<Map.Entry<UUID, Queued>> iterator = queue.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Team team = teams.byId(entry.getKey());
            long timeout = plugin.getConfig().getLong("battles.queue.match-timeout-seconds", 0);
            if (team == null) { iterator.remove(); continue; }
            // Wait for membership commits before invalidating or matching this queue.
            if (teams.rosterChangePending(team)) continue;
            int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
            AccountService.AccountDecision accountState = accountDecision(entry.getValue().roster);
            if (entry.getValue().roster.size() < minimum || !rosterOnlineAndValid(team, entry.getValue().roster)) {
                iterator.remove(); notifyLeaders(team, "battle.queue-roster-offline", Map.of()); refreshOpenMenus(team.id());
            } else if (accountState == AccountService.AccountDecision.BAN_REQUIRED || accountState == AccountService.AccountDecision.LINK_REQUIRED || accountState == AccountService.AccountDecision.AUTH_REQUIRED) {
                iterator.remove();
                String key = accountState == AccountService.AccountDecision.BAN_REQUIRED ? "account.banned"
                    : accountState == AccountService.AccountDecision.LINK_REQUIRED ? "account.link-required" : "account.auth-required";
                notifyLeaders(team, key, Map.of());
                notifyRosterAccountFailures(entry.getValue().roster);
                refreshOpenMenus(team.id());
            } else if (timeout > 0 && now - entry.getValue().queuedAt >= timeout * 1000L) {
                iterator.remove(); notifyLeaders(team, "battle.queue-cancelled", Map.of()); refreshOpenMenus(team.id());
            } else if (accountState == AccountService.AccountDecision.UNKNOWN) {
                refreshRosterAccountStates(entry.getValue().roster);
            }
        }
        if (!arenaCapacityAvailable()) return;
        List<Map.Entry<UUID, Queued>> pending = new ArrayList<>(queue.entrySet());
        pending.sort(Comparator.comparingLong(e -> e.getValue().queuedAt));
        int pointLimit = plugin.getConfig().getInt("battles.queue.match-point-difference", 150);
        long poolWaitMillis = Math.max(0L, plugin.getConfig().getLong("battles.queue.pool-wait-seconds", 10)) * 1000L;
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        Map<UUID, Team> eligibleTeams = new HashMap<>();
        for (var entry : pending) {
            Team team = teams.byId(entry.getKey());
            Queued queued = entry.getValue();
            if (team == null || teams.rosterChangePending(team) || teams.teamResultPending(team.id()) || queued.roster.size() < minimum
                || accountDecision(queued.roster) != AccountService.AccountDecision.ALLOWED
                || rosterHasAccountLease(queued.roster)) continue;
            eligibleTeams.put(entry.getKey(), team);
        }
        List<TeamQueuePair> pairs = new ArrayList<>();
        for (int i = 0; i < pending.size(); i++) {
            UUID aId = pending.get(i).getKey();
            Team a = eligibleTeams.get(aId);
            if (a == null) continue;
            Queued queuedA = pending.get(i).getValue();
            for (int j = i + 1; j < pending.size(); j++) {
                UUID bId = pending.get(j).getKey();
                Team b = eligibleTeams.get(bId);
                if (b == null) continue;
                Queued queuedB = pending.get(j).getValue();
                if (teams.alliances().areAllied(a, b)) continue;
                int sizeDifference = Math.abs(queuedA.roster.size() - queuedB.roster.size());
                int pointDifference = Math.abs(a.points() - b.points());
                boolean sameSizeWithinThreshold = sizeDifference == 0 && (pointLimit <= 0 || pointDifference <= pointLimit);
                boolean fallbackReady = now - queuedA.queuedAt >= poolWaitMillis && now - queuedB.queuedAt >= poolWaitMillis;
                if (sameSizeWithinThreshold || fallbackReady)
                    pairs.add(new TeamQueuePair(a, b, queuedA, queuedB, sizeDifference, pointDifference, sameSizeWithinThreshold));
            }
        }
        pairs.sort(Comparator
            .comparing(TeamQueuePair::immediate).reversed()
            .thenComparingInt(TeamQueuePair::sizeDifference)
            .thenComparingInt(TeamQueuePair::pointDifference)
            .thenComparingLong(pair -> Math.max(pair.queuedA.queuedAt, pair.queuedB.queuedAt))
            .thenComparingLong(pair -> Math.min(pair.queuedA.queuedAt, pair.queuedB.queuedAt)));
        for (TeamQueuePair pair : pairs) {
            if (!queue.containsKey(pair.a.id()) || !queue.containsKey(pair.b.id())) continue;
            if (teams.alliances().areAllied(pair.a, pair.b) || teams.rosterChangePending(pair.a) || teams.rosterChangePending(pair.b)) continue;
            if (!arenaCapacityAvailable()) break;
            startMatch(pair.a, pair.b, true, null, pair.queuedA.roster, pair.queuedB.roster);
        }
    }

    private void queue(Team team, Player actor) {
        if (!enabled(actor)) return;
        if (!queueEntryAllowed(actor)) return;
        if (team == null) { messages.send(actor, "team.no-team"); return; }
        if (!team.hasPermission(actor.getUniqueId())) { messages.send(actor, "team.manager-required"); return; }
        if (status(team) != MatchStatus.IDLE) { messages.send(actor, "battle.already-queued"); return; }
        if (queue.size() >= queueLimit(false)) { messages.send(actor, "battle.queue-full"); return; }
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (onlineMembers(team).size() < minimum) { messages.send(actor, "battle.insufficient-online", Map.of("minimum", minimum)); return; }
        rosterDrafts.remove(team.id());
        openRosterDraft(actor, team, DraftPurpose.RANKED_QUEUE, onlineMembers(team), 0, null, null);
    }

    private void openRosterDraft(Player player, Team team, DraftPurpose purpose, List<Player> candidates,
                                int requiredCount, UUID targetTeamId, UUID requestId) {
        if (team == null || !team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
        long revision = queueRevision;
        loadRosterAccounts(player, team, candidates, () -> {
            if (purpose == DraftPurpose.RANKED_QUEUE && revision != queueRevision) {
                messages.send(player, queuesEnabled() ? "battle.queue-cancelled" : "battle.queues-disabled");
                return;
            }
            openRosterDraftReady(player, team, purpose, candidates, requiredCount, targetTeamId, requestId);
        });
    }

    private void openRosterDraftReady(Player player, Team team, DraftPurpose purpose, List<Player> candidates,
                                      int requiredCount, UUID targetTeamId, UUID requestId) {
        if (purpose == DraftPurpose.RANKED_QUEUE && !queueEntryAllowed(player)) return;
        if (team == null || !team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
        candidates = candidates.stream().filter(candidate -> team.members().containsKey(candidate.getUniqueId())
            && availableForBattleEntry(candidate)).toList();
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (candidates.size() < Math.max(minimum, requiredCount)) {
            messages.send(player, purpose == DraftPurpose.ACCEPT_PRACTICE ? "battle.opponent-invalid" : "battle.insufficient-online", Map.of("minimum", minimum));
            return;
        }
        RosterDraft draft = new RosterDraft(UUID.randomUUID(), purpose, team.id(), player.getUniqueId(), targetTeamId, requestId,
            candidates.stream().map(Player::getUniqueId).toList(), requiredCount);
        if (requiredCount > 0) {
            for (UUID candidate : draft.candidates) {
                if (accountDecision(candidate) != AccountService.AccountDecision.ALLOWED) continue;
                if (draft.activeRoster.size() >= requiredCount) break;
                draft.activeRoster.add(candidate);
            }
        } else {
            draft.candidates.stream().filter(id -> accountDecision(id) == AccountService.AccountDecision.ALLOWED)
                .forEach(draft.activeRoster::add);
        }
        rosterDrafts.put(team.id(), draft);
        renderRosterDraft(player, team, draft);
    }

    private void renderRosterDraft(Player player, Team team, RosterDraft draft) {
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.ROSTER_DRAFT, team.id(), 0, null, draft.id, draft.requiredCount), 54,
            messages.raw("battle.gui.roster-draft-title"));
        fillBorder(inventory, Material.PURPLE_STAINED_GLASS_PANE, " ");
        inventory.setItem(4, item(Material.LIME_STAINED_GLASS_PANE, messages.raw("battle.gui.roster-available-title"),
            messages.lines("battle.gui.roster-draft-instructions", Map.of("minimum", plugin.getConfig().getInt("battles.minimum-players", 2), "required", draft.requiredCount == 0 ? "Any" : draft.requiredCount))));
        for (int slot = 27; slot <= 35; slot++) inventory.setItem(slot, item(Material.GRAY_STAINED_GLASS_PANE, " ", List.of()));
        inventory.setItem(31, item(Material.GRAY_STAINED_GLASS_PANE, messages.raw("battle.gui.roster-bench-title"), List.of()));

        int[] availableSlots = {10,11,12,13,14,15,16,19,20,21,22,23,24,25};
        int[] benchSlots = {37,38,39,40,41,42,43,46,47,48,50,51,52};
        List<UUID> available = draft.candidates.stream().filter(draft.activeRoster::contains).toList();
        List<UUID> benched = draft.candidates.stream().filter(id -> !draft.activeRoster.contains(id)).toList();
        renderRosterCandidates(inventory, draft, available, availableSlots, true);
        renderRosterCandidates(inventory, draft, benched, benchSlots, false);

        inventory.setItem(45, item(Material.BARRIER, messages.raw("battle.gui.roster-cancel-name"), messages.list("battle.gui.roster-cancel-lore")));
        inventory.setItem(49, item(Material.LIME_CONCRETE, messages.raw("battle.gui.roster-confirm-name"), messages.lines("battle.gui.roster-confirm-draft-lore", Map.of(
            "active", draft.activeRoster.size(), "minimum", plugin.getConfig().getInt("battles.minimum-players", 2),
            "required", draft.requiredCount == 0 ? "Any" : draft.requiredCount))));
        inventory.setItem(53, item(Material.BOOK, messages.raw("battle.gui.roster-count-name"), messages.lines("battle.gui.roster-count-lore", Map.of(
            "active", draft.activeRoster.size(), "benched", draft.candidates.size() - draft.activeRoster.size()))));
        styleTeamMenu(inventory);
        player.openInventory(inventory);
    }

    private void renderRosterCandidates(Inventory inventory, RosterDraft draft, List<UUID> candidateIds, int[] slots, boolean active) {
        for (int i = 0; i < candidateIds.size() && i < slots.length; i++) {
            UUID id = candidateIds.get(i);
            Player candidate = Bukkit.getPlayer(id);
            if (candidate == null) continue;
            int slot = slots[i];
            String name = messages.text(active ? "battle.gui.roster-active-name" : "battle.gui.roster-benched-name", Map.of("player", candidate.getName()));
            List<String> lore = rosterAccountLore(id, active);
            inventory.setItem(slot, head(id, name, lore));
            ((BattleMenu) inventory.getHolder()).slotIds.put(slot, id);
        }
    }

    private void confirmRosterDraft(Player player, BattleMenu menu, RosterDraft draft) {
        if (draft.purpose == DraftPurpose.RANKED_QUEUE && !queueEntryAllowed(player)) return;
        Team team = teams.byId(draft.teamId);
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (team == null || !team.hasPermission(player.getUniqueId()) || !draft.initiator.equals(player.getUniqueId())) {
            messages.send(player, "team.manager-required"); return;
        }
        if (draft.activeRoster.size() < minimum || !rosterOnlineAndValid(team, List.copyOf(draft.activeRoster))) {
            messages.send(player, "battle.roster-draft-invalid", Map.of("minimum", minimum));
            renderRosterDraft(player, team, draft);
            return;
        }
        if (draft.requiredCount > 0 && draft.activeRoster.size() != draft.requiredCount) {
            messages.send(player, "battle.roster-count-invalid", Map.of("count", draft.requiredCount));
            renderRosterDraft(player, team, draft);
            return;
        }
        List<UUID> selected = List.copyOf(draft.activeRoster);
        List<UUID> checkIds = selected;
        if (draft.purpose == DraftPurpose.ACCEPT_PRACTICE) {
            PracticeRequest request = requestById(team, draft.requestId);
            if (request != null) checkIds = java.util.stream.Stream.concat(selected.stream(), request.roster.stream()).distinct().toList();
        }
        ensureAccountEligible(checkIds, player, () -> confirmRosterDraftReady(player, draft, selected));
    }

    private void confirmRosterDraftReady(Player player, RosterDraft draft, List<UUID> selected) {
        if (rosterDrafts.get(draft.teamId) != draft) return;
        if (!viewingRoster(player, MenuType.ROSTER_DRAFT, draft.id)) {
            rosterDrafts.remove(draft.teamId, draft);
            return;
        }
        if (draft.purpose == DraftPurpose.RANKED_QUEUE && !queueEntryAllowed(player)) return;
        Team team = teams.byId(draft.teamId);
        if (team == null || !team.hasPermission(player.getUniqueId()) || !draft.initiator.equals(player.getUniqueId())) return;
        if (!draft.activeRoster.equals(new LinkedHashSet<>(selected))) {
            messages.send(player, "battle.roster-draft-invalid", Map.of("minimum", plugin.getConfig().getInt("battles.minimum-players", 2)));
            renderRosterDraft(player, team, draft);
            return;
        }
        if (selected.stream().anyMatch(this::accountUpdateLeaseActive)) { messages.send(player, "account.change-in-progress"); return; }
        if (!rosterOnlineAndValid(team, selected) || accountDecision(selected) != AccountService.AccountDecision.ALLOWED) {
            sendAccountDecision(player, accountDecision(selected));
            return;
        }
        switch (draft.purpose) {
            case RANKED_QUEUE -> {
                if (status(team) != MatchStatus.IDLE) {
                    messages.send(player, "battle.already-queued"); return;
                }
                if (queue.size() >= queueLimit(false)) { messages.send(player, "battle.queue-full"); return; }
                rosterDrafts.remove(team.id(), draft);
                queue.put(team.id(), new Queued(System.currentTimeMillis(), selected));
                for (UUID id : selected) { Player member = Bukkit.getPlayer(id); if (member != null) notifyArenaShortage(member); }
                notifyLeaders(team, "battle.queued", Map.of("roster", selected.size()));
                announceQueue(false);
                refreshOpenMenus(team.id());
                player.closeInventory();
            }
            case PRACTICE_REQUEST -> {
                if (sendPracticeRequest(player, team, teams.byId(draft.targetTeamId), selected)) rosterDrafts.remove(team.id(), draft);
            }
            case ACCEPT_PRACTICE -> {
                if (acceptPracticeRoster(player, team, draft, selected)) rosterDrafts.remove(team.id(), draft);
            }
        }
    }

    private boolean sendPracticeRequest(Player player, Team team, Team target, List<UUID> roster) {
        AccountService.AccountDecision eligibility = accountDecision(roster);
        if (eligibility != AccountService.AccountDecision.ALLOWED) {
            sendAccountDecision(player, eligibility);
            return false;
        }
        if (rosterHasAccountLease(roster)) { messages.send(player, "account.change-in-progress"); return false; }
        if (target == null || status(team) != MatchStatus.IDLE || status(target) != MatchStatus.IDLE) { messages.send(player, "battle.opponent-invalid"); return false; }
        LinkedHashMap<UUID, PracticeRequest> requests = incomingRequests.get(target.id());
        if (requests != null && requests.values().stream().anyMatch(existing -> existing.sourceTeam.equals(team.id()))) { messages.send(player, "battle.request-already-sent"); return false; }
        if (requests != null && requests.size() >= plugin.getConfig().getInt("battles.max-practice-requests-per-team", 20)) { messages.send(player, "battle.request-limit"); return false; }
        PracticeRequest request = new PracticeRequest(UUID.randomUUID(), team.id(), target.id(), player.getUniqueId(), roster,
            System.currentTimeMillis() + plugin.getConfig().getLong("battles.practice-request-timeout-seconds", 120) * 1000L);
        incomingRequests.computeIfAbsent(target.id(), ignored -> new LinkedHashMap<>()).put(request.id, request);
        messages.send(player, "battle.challenge-sent", Map.of("team", target.name(), "size", roster.size()));
        notifyLeaders(target, "battle.request-received", Map.of("team", team.name(), "size", roster.size()));
        for (Player member : onlineMembers(target)) if (!target.hasPermission(member.getUniqueId())) messages.send(member, "battle.request-received", Map.of("team", team.name(), "size", roster.size()));
        refreshOpenMenus(target.id());
        player.closeInventory();
        return true;
    }

    private boolean acceptPracticeRoster(Player player, Team receiving, RosterDraft draft, List<UUID> selected) {
        PracticeRequest request = requestById(receiving, draft.requestId);
        Team opponent = request == null ? null : teams.byId(request.sourceTeam);
        if (request == null || opponent == null || request.expiresAt <= System.currentTimeMillis()
            || status(receiving) != MatchStatus.IDLE || status(opponent) != MatchStatus.IDLE
            || teams.byId(receiving.id()) != receiving
            || !canStartTeamMatch(opponent, false, request.roster) || !canStartTeamMatch(receiving, false, selected)
            || !rosterOnlineAndValid(opponent, request.roster)) { messages.send(player, "battle.opponent-invalid"); return false; }
        AccountService.AccountDecision sourceState = accountDecision(request.roster);
        if (sourceState != AccountService.AccountDecision.ALLOWED) { sendAccountDecision(player, sourceState); return false; }
        AccountService.AccountDecision targetState = accountDecision(selected);
        if (targetState != AccountService.AccountDecision.ALLOWED) { sendAccountDecision(player, targetState); return false; }
        List<UUID> allParticipants = java.util.stream.Stream.concat(request.roster.stream(), selected.stream()).distinct().toList();
        if (rosterHasAccountLease(allParticipants)) { messages.send(player, "account.change-in-progress"); return false; }
        player.closeInventory();
        return startMatch(opponent, receiving, false, request, request.roster, selected);
    }

    private boolean rosterOnlineAndValid(Team team, Collection<UUID> roster) {
        if (roster == null || roster.isEmpty()) return false;
        for (UUID id : roster) {
            Player player = Bukkit.getPlayer(id);
            if (!team.members().containsKey(id) || player == null || !availableForBattleEntry(player)) return false;
        }
        return roster.size() == new HashSet<>(roster).size();
    }

    private List<Player> rosterPlayers(Team team, Collection<UUID> roster) {
        if (team == null || roster == null) return List.of();
        List<Player> players = new ArrayList<>();
        for (UUID id : roster) {
            if (!team.members().containsKey(id)) continue;
            Player player = Bukkit.getPlayer(id);
            if (player != null && availableForBattleEntry(player)) players.add(player);
        }
        return players;
    }

    private void cancelQueue(Team team, Player actor) {
        if (team == null || !team.hasPermission(actor.getUniqueId())) { messages.send(actor, "team.manager-required"); return; }
        if (queue.remove(team.id()) != null) { notifyLeaders(team, "battle.queue-cancelled", Map.of()); refreshOpenMenus(team.id()); }
    }

    private boolean startMatch(Team a, Team b, boolean ranked, PracticeRequest acceptedRequest, List<UUID> rosterA, List<UUID> rosterB) {
        if (a == null || b == null || a.id().equals(b.id())
            || teams.byId(a.id()) != a || teams.byId(b.id()) != b
            || !canStartTeamMatch(a, ranked, rosterA) || !canStartTeamMatch(b, ranked, rosterB)) return false;
        if (ranked && teams.alliances().areAllied(a, b)) return false;
        List<UUID> matchIds = java.util.stream.Stream.concat(rosterA.stream(), rosterB.stream()).distinct().toList();
        if (matchIds.size() != rosterA.size() + rosterB.size()) return false;
        AccountService.AccountDecision eligibility = accountDecision(matchIds);
        if (eligibility != AccountService.AccountDecision.ALLOWED || rosterHasAccountLease(matchIds)) {
            if (eligibility == AccountService.AccountDecision.UNKNOWN) refreshRosterAccountStates(matchIds);
            notifyRosterAccountFailures(matchIds);
            if (acceptedRequest != null) {
                Player requester = Bukkit.getPlayer(acceptedRequest.requester);
                if (requester != null) {
                    if (eligibility == AccountService.AccountDecision.ALLOWED) messages.send(requester, "account.change-in-progress");
                    else sendAccountDecision(requester, eligibility);
                }
            } else {
                if (eligibility == AccountService.AccountDecision.BAN_REQUIRED || eligibility == AccountService.AccountDecision.LINK_REQUIRED || eligibility == AccountService.AccountDecision.AUTH_REQUIRED) {
                    String key = eligibility == AccountService.AccountDecision.BAN_REQUIRED ? "account.banned"
                        : eligibility == AccountService.AccountDecision.LINK_REQUIRED ? "account.link-required" : "account.auth-required";
                    notifyLeaders(a, key, Map.of()); notifyLeaders(b, key, Map.of());
                } else if (eligibility == AccountService.AccountDecision.UNKNOWN) {
                    notifyLeaders(a, "account.unavailable", Map.of()); notifyLeaders(b, "account.unavailable", Map.of());
                } else {
                    notifyLeaders(a, "account.change-in-progress", Map.of()); notifyLeaders(b, "account.change-in-progress", Map.of());
                }
            }
            return false;
        }
        List<Player> onlineA = rosterPlayers(a, rosterA), onlineB = rosterPlayers(b, rosterB);
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (onlineA.size() < minimum || onlineB.size() < minimum || onlineA.size() != rosterA.size() || onlineB.size() != rosterB.size()) {
            if (acceptedRequest != null) {
                Player requester = Bukkit.getPlayer(acceptedRequest.requester);
                if (requester != null) messages.send(requester, "battle.opponent-invalid");
            } else {
                notifyLeaders(a, "battle.insufficient-online", Map.of("minimum", minimum));
                notifyLeaders(b, "battle.insufficient-online", Map.of("minimum", minimum));
            }
            return false;
        }
        int size = Math.min(onlineA.size(), onlineB.size());
        // A manager is needed only for a roster choice, not to keep an already confirmed queue alive.
        if (onlineA.size() > size && onlineManager(a) == null || onlineB.size() > size && onlineManager(b) == null) return false;
        Match match = new Match(UUID.randomUUID(), a, b, ranked, size, System.currentTimeMillis());
        captureLootSettings(match);
        if (!reserveTeam(match, a.id())) return false;
        if (!reserveTeam(match, b.id())) { releaseTeamReservations(match); return false; }
        if (acceptedRequest != null) removeRequest(b, acceptedRequest);
        queue.remove(a.id()); queue.remove(b.id());
        match.status = MatchStatus.PREPARING;
        match.candidates.put(a.id(), new ArrayList<>(onlineA)); match.candidates.put(b.id(), new ArrayList<>(onlineB));
        match.selections.put(a.id(), onlineA.size() <= size ? onlineA.stream().map(Player::getUniqueId).collect(Collectors.toCollection(LinkedHashSet::new)) : new LinkedHashSet<>());
        match.selections.put(b.id(), onlineB.size() <= size ? onlineB.stream().map(Player::getUniqueId).collect(Collectors.toCollection(LinkedHashSet::new)) : new LinkedHashSet<>());
        byTeam.put(a.id(), match); byTeam.put(b.id(), match);
        activeMatches.add(match);
        for (Player player : onlineA) messages.send(player, "battle.match-found", Map.of("team", a.name(), "opponent", b.name()));
        for (Player player : onlineB) messages.send(player, "battle.match-found", Map.of("team", b.name(), "opponent", a.name()));
        for (Team team : List.of(a, b)) {
            if (match.selections.get(team.id()).isEmpty()) {
                Player leader = onlineManager(team);
                if (leader == null) { abort(match, "No team owner or manager is online to choose the battle roster."); return true; }
                match.rosterRequired.put(team.id(), size);
                match.rosterDeadline = System.currentTimeMillis() + Math.max(10, plugin.getConfig().getInt("battles.roster-selection-timeout-seconds", 90)) * 1000L;
                openRosterSelection(leader, match, team);
                messages.send(leader, "battle.roster-prompt", Map.of("count", size));
            } else {
                activateRoster(match, team, match.selections.get(team.id()));
            }
        }
        if (match.rosterRequired.isEmpty()) prepareArena(match);
        refreshOpenMenus(a.id()); refreshOpenMenus(b.id());
        return true;
    }

    private void activateRoster(Match match, Team team, Collection<UUID> roster) {
        match.participants.addAll(roster);
        for (UUID id : roster) {
            byPlayer.put(id, match);
            match.participantSides.put(id, team);
            cancelSoloQueueEntry(id);
            Player player = Bukkit.getPlayer(id);
            if (player != null) closeSharedStorage(player);
        }
    }

    private boolean canStartTeamMatch(Team team, boolean ranked, List<UUID> roster) {
        if (teams.rosterChangePending(team) || teams.teamResultPending(team.id()) || byTeam.containsKey(team.id()) || reservedTeams.containsKey(team.id())) return false;
        // Recovery may have released a fighter before their previous solo result commits.
        // Keep ranked waiting entries intact until that transaction completes.
        if (roster.stream().anyMatch(teams::soloResultPending)) return false;
        Queued queued = queue.get(team.id());
        return queued == null || ranked && queued.roster.equals(roster);
    }

    private void openRosterSelection(Player player, Match match, Team team) {
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.ROSTER_SELECT, team.id(), 0, null, match.id, match.battleSize), 54,
            messages.raw("battle.gui.roster-draft-title"));
        fillBorder(inventory, Material.PURPLE_STAINED_GLASS_PANE, " ");
        inventory.setItem(4, item(Material.LIME_STAINED_GLASS_PANE, messages.raw("battle.gui.roster-available-title"),
            messages.lines("battle.gui.roster-match-instructions", Map.of("count", match.battleSize))));
        for (int slot = 27; slot <= 35; slot++) inventory.setItem(slot, item(Material.GRAY_STAINED_GLASS_PANE, " ", List.of()));
        inventory.setItem(31, item(Material.GRAY_STAINED_GLASS_PANE, messages.raw("battle.gui.roster-bench-title"), List.of()));
        int[] activeSlots = {10,11,12,13,14,15,16,19,20,21,22,23,24,25};
        int[] benchSlots = {37,38,39,40,41,42,43,46,47,48,50,51,52};
        List<Player> candidates = match.candidates.getOrDefault(team.id(), List.of());
        Set<UUID> selected = match.selections.get(team.id());
        List<Player> active = candidates.stream().filter(candidate -> selected.contains(candidate.getUniqueId())).toList();
        List<Player> benched = candidates.stream().filter(candidate -> !selected.contains(candidate.getUniqueId())).toList();
        renderMatchRosterCandidates(inventory, active, activeSlots, true);
        renderMatchRosterCandidates(inventory, benched, benchSlots, false);
        boolean canAbandon = canAbandonUnbalancedRankedMatch(match, team);
        inventory.setItem(45, item(Material.BARRIER,
            messages.raw(canAbandon ? "battle.gui.roster-abandon-name" : "battle.gui.roster-cancel-name"),
            messages.list(canAbandon ? "battle.gui.roster-abandon-lore" : "battle.gui.roster-cancel-lore")));
        inventory.setItem(49, item(Material.LIME_CONCRETE, messages.raw("battle.gui.roster-confirm-name"), messages.lines("battle.gui.roster-confirm-lore", Map.of("selected", selected.size(), "required", match.battleSize))));
        inventory.setItem(53, item(Material.BOOK, messages.raw("battle.gui.roster-count-name"), messages.lines("battle.gui.roster-count-lore", Map.of("active", selected.size(), "benched", candidates.size() - selected.size()))));
        styleTeamMenu(inventory);
        player.openInventory(inventory);
    }

    private boolean canAbandonUnbalancedRankedMatch(Match match, Team team) {
        if (match == null || team == null || !match.ranked || match.finished || match.status != MatchStatus.PREPARING) return false;
        Integer required = match.rosterRequired.get(team.id());
        List<Player> candidates = match.candidates.get(team.id());
        return required != null && candidates != null && candidates.size() > required;
    }

    private void renderMatchRosterCandidates(Inventory inventory, List<Player> candidates, int[] slots, boolean active) {
        BattleMenu menu = (BattleMenu) inventory.getHolder();
        for (int i = 0; i < candidates.size() && i < slots.length; i++) {
            Player candidate = candidates.get(i);
            int slot = slots[i];
            inventory.setItem(slot, head(candidate.getUniqueId(), messages.text(active ? "battle.gui.roster-active-name" : "battle.gui.roster-benched-name", Map.of("player", candidate.getName())),
                rosterAccountLore(candidate.getUniqueId(), active)));
            menu.slotIds.put(slot, candidate.getUniqueId());
        }
    }

    private void confirmRoster(Player player, BattleMenu menu) {
        Match match = matchesById(menu.matchId);
        Team team = teams.byId(menu.teamId);
        if (match == null || team == null || !team.hasPermission(player.getUniqueId())) return;
        LinkedHashSet<UUID> selected = match.selections.get(team.id());
        if (selected.size() != match.battleSize) { messages.send(player, "battle.roster-count-invalid", Map.of("count", match.battleSize)); return; }
        if (!rosterOnlineAndValid(team, selected)) {
            messages.send(player, "battle.roster-player-offline");
            abort(match, "A selected participant became unavailable.");
            return;
        }
        List<UUID> checkedSelection = List.copyOf(selected);
        ensureAccountEligible(checkedSelection, player, () -> confirmRosterReady(player, match, team, checkedSelection));
    }

    private void confirmRosterReady(Player player, Match match, Team team, List<UUID> selected) {
        if (!viewingRoster(player, MenuType.ROSTER_SELECT, match.id)) return;
        if (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player || !team.hasPermission(player.getUniqueId())) {
            if (player.isOnline()) messages.send(player, "team.manager-required");
            return;
        }
        if (!match.rosterRequired.containsKey(team.id()) || !new LinkedHashSet<>(selected).equals(match.selections.get(team.id()))) {
            messages.send(player, "battle.roster-count-invalid", Map.of("count", match.battleSize));
            return;
        }
        if (match.finished || match.status != MatchStatus.PREPARING || teams.byId(team.id()) != team || matchesById(match.id) != match
            || accountDecision(selected) != AccountService.AccountDecision.ALLOWED || rosterHasAccountLease(selected)) {
            if (accountDecision(selected) != AccountService.AccountDecision.ALLOWED) sendAccountDecision(player, accountDecision(selected));
            else messages.send(player, "account.change-in-progress");
            return;
        }
        if (!rosterOnlineAndValid(team, selected)) {
            messages.send(player, "battle.roster-player-offline");
            abort(match, "A selected participant became unavailable.");
            return;
        }
        activateRoster(match, team, selected);
        match.rosterRequired.remove(team.id());
        player.closeInventory();
        if (match.rosterRequired.isEmpty()) prepareArena(match);
    }

    private void prepareArena(Match match) {
        if (match.finished) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (match.finished || match.status != MatchStatus.PREPARING || !activeMatches.contains(match)
                || !match.enteredParticipants.isEmpty()) return;
            String phase = match.recoverySnapshotInFlight ? "SAVING_RECOVERY"
                : match.recoverySnapshotReady ? "VERIFYING_ACCOUNTS_OR_ENTERING_ARENA"
                : match.arenaAcquiring ? "RESERVING_CELL"
                : match.cellLease == null ? "WAITING_FOR_CELL"
                : match.arenaPreloadPausedAtNanos != 0 ? "PRELOAD_PAUSED_FOR_SERVER_TICK_LOAD"
                : "PRELOADING_CELL";
            plugin.getLogger().info("Match preparation is still in progress after 30 seconds (matchId=" + match.id
                + ", phase=" + phase + ", cell=" + (match.cellLease == null ? "none" : match.cellLease.id()) + ").");
        }, 30L * TICKS_PER_SECOND);
        if (match.participants.size() != match.battleSize * 2) { abort(match, "Battle roster was incomplete."); return; }
        if (accounts != null && accounts.enabled()) {
            if (!pendingMatchAccountChecks.add(match.id)) return;
            checkAccounts(match.participants, true).whenComplete((ignored, error) -> {
                try {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        pendingMatchAccountChecks.remove(match.id);
                        if (match.finished || match.status == MatchStatus.RESTORING || matchesById(match.id) != match) return;
                        AccountService.AccountDecision state = accountDecision(match.participants);
                        if (error != null && state != AccountService.AccountDecision.BAN_REQUIRED) state = AccountService.AccountDecision.UNKNOWN;
                        if (state != AccountService.AccountDecision.ALLOWED || rosterHasAccountLease(match.participants)) {
                            notifyRoster(state, match.participants);
                            if (state == AccountService.AccountDecision.ALLOWED) {
                                for (UUID id : match.participants) { Player player = Bukkit.getPlayer(id); if (player != null) messages.send(player, "account.change-in-progress"); }
                            }
                            abort(match, "A battle participant's account could not be verified before arena entry.");
                            return;
                        }
                        prepareArenaVerified(match);
                    });
                } catch (RuntimeException pluginStopping) {
                    pendingMatchAccountChecks.remove(match.id);
                }
            });
            return;
        }
        prepareArenaVerified(match);
    }

    private void prepareArenaVerified(Match match) {
        if (match.finished || match.status == MatchStatus.RESTORING || match.arenaAcquiring) return;
        if (match.participants.size() != match.battleSize * 2) { abort(match, "Battle roster was incomplete."); return; }
        match.arenaAcquiring = true;
        match.arenaFuture = arenaCells.acquire();
        long reservationTimeout = Math.max(10, Math.min(3600, plugin.getConfig().getLong("battles.arena-preload-timeout-seconds", 120)));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!match.finished && match.status == MatchStatus.PREPARING && match.arenaAcquiring && match.cellLease == null)
                abort(match, "A clean arena could not be reserved before the preparation deadline.");
        }, reservationTimeout * TICKS_PER_SECOND);
        match.arenaFuture.whenComplete((lease, error) -> {
            if (stopping || !plugin.isEnabled()) return; // Engine retains dirty state across shutdown.
            Bukkit.getScheduler().runTask(plugin, () -> {
                match.arenaAcquiring = false;
                if (match.finished || match.status == MatchStatus.RESTORING) {
                    if (lease != null) arenaCells.release(lease);
                    return;
                }
                if (error != null || lease == null) { abort(match, "Could not reserve a clean arena."); return; }
                match.cellLease = lease;
                match.world = lease.world();
                match.arenaSize = lease.playableSize();
                match.floor = new ArenaFloor(lease);
                long budget = Math.max(10, Math.min(3600, plugin.getConfig().getLong("battles.arena-preload-timeout-seconds", 120)));
                match.arenaPreloadDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(budget);
                preloadCell(match, 0);
            });
        });
    }

    private void preloadCell(Match match, int index) {
        if (stopping || match.finished || match.status != MatchStatus.PREPARING || match.cellLease == null) return;
        long now = System.nanoTime();
        if (Bukkit.getAverageTickTime() > 40) {
            if (match.arenaPreloadPausedAtNanos == 0) match.arenaPreloadPausedAtNanos = now;
            Bukkit.getScheduler().runTaskLater(plugin, () -> preloadCell(match, index), 20);
            return;
        }
        // The total budget bounds preparation, not matchmaking or intentional performance pauses.
        if (match.arenaPreloadPausedAtNanos != 0) {
            match.arenaPreloadDeadlineNanos += now - match.arenaPreloadPausedAtNanos;
            match.arenaPreloadPausedAtNanos = 0;
        }
        if (now >= match.arenaPreloadDeadlineNanos) { abort(match, "Arena preparation exceeded its loading time budget."); return; }
        ArenaCellService.CellLease lease = match.cellLease;
        int width = lease.size() / 16;
        if (index == width * width) {
            try { arenaCells.activate(lease); }
            catch (RuntimeException error) { abort(match, "Arena reservation changed before entry."); return; }
            int x = (int) Math.floor(lease.centerX()), z = (int) Math.floor(lease.centerZ());
            int y = match.world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            match.center = new Location(match.world, lease.centerX(), y + 1.1, lease.centerZ());
            beginCountdown(match);
            return;
        }
        int cx = (lease.minX() >> 4) + index / width, cz = (lease.minZ() >> 4) + index % width;
        CompletableFuture<Chunk> loaded;
        try { loaded = match.world.getChunkAtAsync(cx, cz, false, false); }
        catch (RuntimeException error) { abort(match, "Arena chunk loading could not be started."); return; }
        loaded.orTimeout(
            Math.max(5, Math.min(15, plugin.getConfig().getLong("battles.arena-preload-timeout-seconds", 120))), TimeUnit.SECONDS)
            .whenComplete((chunk, error) -> {
            if (stopping || !plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (match.finished || match.status != MatchStatus.PREPARING) return;
                if (error != null || chunk == null) { abort(match, "Arena chunks could not be loaded."); return; }
                if (!match.world.isChunkLoaded(cx, cz)) { preloadCell(match, index); return; }
                chunk.addPluginChunkTicket(plugin);
                match.ticketWorld = match.world;
                match.ticketedChunks.add(new ChunkCell(cx, cz));
                try { match.floor.sampleChunk(cx, cz); }
                catch (RuntimeException surveyFailure) { abort(match, "Arena floor height could not be surveyed."); return; }
                Bukkit.getScheduler().runTask(plugin, () -> preloadCell(match, index + 1));
            });
        });
    }

    private void releaseArenaTickets(Match match) {
        World world = match.ticketWorld;
        if (world != null) for (ChunkCell chunk : match.ticketedChunks)
            world.removePluginChunkTicket(chunk.x, chunk.z, plugin);
        match.ticketedChunks.clear();
        match.ticketWorld = null;
    }

    private void beginCountdown(Match match) {
        if (match.finished || match.recoverySnapshotInFlight || match.recoverySnapshotReady) return;
        if (match.participants.size() != match.battleSize * 2) { abort(match, "Battle roster was incomplete."); return; }
        match.status = MatchStatus.PREPARING;
        match.startedAt = System.currentTimeMillis();
        if (!reserveCurrentTeams(match)) { abort(match, "A participant's team is already reserved by another match."); return; }
        List<Player> participants = new ArrayList<>();
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || player.isDead() || spectators.containsKey(id) || pendingSpectatorEntries.containsKey(id)
                || recovery.hasPending(id) || recoveryAttempts.containsKey(id)) {
                abort(match, "A selected participant is unavailable or still being recovered.");
                return;
            }
            participants.add(player);
        }
        match.recoverySnapshotInFlight = true;
        match.recoverySnapshotToken = UUID.randomUUID();
        List<CompletableFuture<Void>> saves = new ArrayList<>(participants.size());
        for (Player player : participants) {
            UUID id = player.getUniqueId();
            PlayerState state = new PlayerState(player.getLocation().clone(), player.getGameMode(), player.getAllowFlight(), player.isFlying(), player.getWorldBorder(), player.getHealth(), player.getFoodLevel(), player.getSaturation(), player.getFireTicks(), player.getFallDistance(), player.isGlowing());
            match.states.put(id, state);
            pendingBattleEntries.add(id);
            try { saves.add(recovery.saveAsync(player)); }
            catch (RuntimeException exception) { saves.add(CompletableFuture.failedFuture(exception)); }
        }
        UUID snapshotToken = match.recoverySnapshotToken;
        CompletableFuture.allOf(saves.toArray(CompletableFuture[]::new)).whenComplete((ignored, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> finishRecoverySnapshot(match, snapshotToken, error));
        });
        long timeout = Math.max(5, Math.min(60, plugin.getConfig().getLong("battles.recovery-save-timeout-seconds", 20)));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!match.finished && match.recoverySnapshotInFlight && snapshotToken.equals(match.recoverySnapshotToken))
                abort(match, "Recovery storage did not finish before the arena entry deadline.");
        }, timeout * TICKS_PER_SECOND);
    }

    private void finishRecoverySnapshot(Match match, UUID snapshotToken, Throwable error) {
        if (!snapshotToken.equals(match.recoverySnapshotToken)) return;
        match.recoverySnapshotInFlight = false;
        if (match.finished || match.status == MatchStatus.RESTORING || !activeMatches.contains(match)) {
            clearUnenteredSnapshots(match);
            return;
        }
        if (error != null) {
            plugin.getLogger().severe("Could not persist battle recovery before arena entry (matchId=" + match.id + "): " + rootMessage(error));
            abort(match, "Player recovery state could not be saved safely.");
            return;
        }
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            PlayerState state = match.states.get(id);
            if (player == null || player.isDead() || byPlayer.get(id) != match || state == null || !recovery.hasPending(id)
                || teams.membershipChangePending(id) || !matchesCapturedState(player, state)) {
                abort(match, "A selected participant changed state before arena entry.");
                return;
            }
        }
        if (!reserveCurrentTeams(match)) {
            abort(match, "A participant's team changed before arena entry.");
            return;
        }
        for (UUID id : match.participants) pendingBattleEntries.remove(id);
        match.recoverySnapshotReady = true;
        enterArenaAndStartCountdown(match);
    }

    private void clearUnenteredSnapshots(Match match) {
        if (match.unenteredSnapshotsCleared) return;
        match.unenteredSnapshotsCleared = true;
        for (UUID id : new HashSet<>(match.states.keySet())) {
            if (match.enteredParticipants.contains(id)) continue;
            recovery.clearAsync(id).whenComplete((ignored, error) -> {
                if (error != null) plugin.getLogger().warning("Could not clear unentered battle recovery for " + id + ": " + rootMessage(error));
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> pendingBattleEntries.remove(id));
            });
            match.states.remove(id);
        }
    }

    private boolean matchesCapturedState(Player player, PlayerState state) {
        Location current = player.getLocation();
        return current.getWorld().equals(state.location.getWorld()) && !inBattleWorld(current) && player.getGameMode() == state.gameMode
            && player.getAllowFlight() == state.allowFlight && player.isFlying() == state.flying
            && player.isGlowing() == state.glowing && player.getWorldBorder() == state.border;
    }

    private boolean reserveCurrentTeams(Match match) {
        for (UUID id : match.participants) {
            if (teams.membershipChangePending(id) || byPlayer.get(id) != match) return false;
            Team team = teams.byPlayer(id);
            if (match.solo && !Objects.equals(match.soloParticipantTeams.get(id), team == null ? null : team.id())) return false;
            if (team == null) continue;
            if (teams.teamWideChangePending(team)) return false;
            if (match.solo) {
                if (!Objects.equals(match.soloParticipantTeams.get(id), team.id()) || awaitingTeamSelection(id)) return false;
                continue;
            }
            Match reservation = reservedTeams.get(team.id());
            if (reservation != null && reservation != match) return false;
            Match other = byTeam.get(team.id());
            if (other != null && other != match) return false;
            if (!reserveTeam(match, team.id())) return false;
        }
        return true;
    }

    private void enterArenaAndStartCountdown(Match match) {
        verifyMatchAccounts(match, () -> enterArenaAndStartCountdownVerified(match));
    }

    private void verifyMatchAccounts(Match match, Runnable action) {
        if (match.finished || !activeMatches.contains(match)) return;
        if (accounts == null || !accounts.enabled()) { action.run(); return; }
        if (!pendingMatchAccountChecks.add(match.id)) return;
        checkAccounts(match.participants, true).whenComplete((ignored, error) -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    pendingMatchAccountChecks.remove(match.id);
                    if (match.finished || !activeMatches.contains(match)) return;
                    AccountService.AccountDecision decision = accountDecision(match.participants);
                    if (error != null || decision != AccountService.AccountDecision.ALLOWED || rosterHasAccountLease(match.participants)) {
                        notifyRoster(error != null ? AccountService.AccountDecision.UNKNOWN : decision, match.participants);
                        abort(match, "Participant eligibility could not be verified before combat.");
                        return;
                    }
                    action.run();
                });
            } catch (RuntimeException stopping) { pendingMatchAccountChecks.remove(match.id); }
        });
    }

    private void activateCombat(Match match) {
        cancelCountdown(match);
        verifyMatchAccounts(match, () -> {
            if (match.status != MatchStatus.PREPARING) return;
            if (!(plugin instanceof StrafeSMPCore)) {
                activateCombatVerified(match);
                return;
            }
            PointsStore points = competitivePoints();
            if (points != null && !points.competitiveRegionConfigured()) {
                notifyMatchParticipants(match, "battle.region-config-invalid");
                abort(match, "Competitive region is missing or invalid.");
                return;
            }
            if (points == null || !points.competitiveReady()) {
                notifyMatchParticipants(match, "battle.region-unavailable");
                abort(match, "Competitive region could not be verified before combat.");
                return;
            }
            if (!participantsReadyForCombat(match)) {
                abort(match, "A participant became unavailable during the countdown.");
                return;
            }
            if (!pendingMatchRegionClaims.add(match.id)) return;
            notifyMatchParticipants(match, "battle.region-start-checking");
            match.regionClaimRequested = true;
            points.authorizeCompetitiveMatch(match.id, match.participants, match.solo ? "player" : "team",
                match.solo ? match.teamA.owner() : match.teamA.id(),
                match.solo ? match.teamB.owner() : match.teamB.id()).whenComplete((claim, error) -> {
                try {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        pendingMatchRegionClaims.remove(match.id);
                        if (error != null) {
                            Throwable cause = unwrapMatchCompletion(error);
                            boolean canContinue = !match.finished && match.status == MatchStatus.PREPARING && activeMatches.contains(match);
                            if (cause instanceof PointsStore.CompetitiveRegionMismatchException mismatch) {
                                match.regionClaimRejected = true;
                                if (canContinue) notifyRegionMatchMismatch(match, mismatch.playerId(), mismatch.lockedRegion(), mismatch.serverRegion());
                            } else if (cause instanceof PointsStore.CompetitiveRegionConfigurationMismatchException mismatch) {
                                match.regionClaimRejected = true;
                                if (canContinue) {
                                    Map<String, Object> values = Map.of(
                                        "configured-region", mismatch.configuredRegion(), "api-region", mismatch.apiRegion());
                                    notifyMatchParticipants(match, "battle.region-config-mismatch", values);
                                }
                            } else {
                                if (canContinue) notifyMatchParticipants(match, "battle.region-unavailable");
                            }
                            if (!canContinue) return;
                            abort(match, "Competitive region authorization failed before combat.");
                            return;
                        }
                        match.regionClaimConfirmed = true;
                        if (match.finished || match.status != MatchStatus.PREPARING || !activeMatches.contains(match)) {
                            logLateConfirmedCompetitiveClaim(match);
                            return;
                        }
                        activateCombatVerified(match);
                    });
                } catch (RuntimeException stopping) {
                    pendingMatchRegionClaims.remove(match.id);
                    if (error == null) {
                        match.regionClaimConfirmed = true;
                        logLateConfirmedCompetitiveClaim(match);
                    } else if (!(unwrapMatchCompletion(error) instanceof PointsStore.CompetitiveRegionMismatchException)
                        && !(unwrapMatchCompletion(error) instanceof PointsStore.CompetitiveRegionConfigurationMismatchException)) {
                        logCompetitiveClaimReview(match, "The authorization callback could not be delivered; the claim outcome may be unknown.");
                    }
                }
            });
        });
    }

    private Throwable unwrapMatchCompletion(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof java.util.concurrent.CompletionException
            || cause instanceof java.util.concurrent.ExecutionException) && cause.getCause() != null) cause = cause.getCause();
        return cause;
    }

    private boolean participantsReadyForCombat(Match match) {
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player == null && match.disconnected.containsKey(id)) continue;
            if (player == null || player.isDead() || byPlayer.get(id) != match || !isAuthorizedInArena(match, id)
                || !isInBattleArea(match, player) || player.getGameMode() != GameMode.SURVIVAL) return false;
        }
        return true;
    }

    private void logCompetitiveClaimReview(Match match, String detail) {
        if (match.regionClaimReviewLogged) return;
        match.regionClaimReviewLogged = true;
        plugin.getLogger().severe("Competitive region claim needs review (match=" + match.id + ", participants="
            + List.copyOf(match.participants) + "): " + detail
            + " Do not clear the assignment directly; use the audited support transfer procedure in REGIONAL_POINTS.md.");
    }

    private void logLateConfirmedCompetitiveClaim(Match match) {
        if (match.regionClaimLateConfirmedLogged) return;
        match.regionClaimLateConfirmedLogged = true;
        plugin.getLogger().severe("Competitive region claim was confirmed after its match stopped preparing (match=" + match.id
            + ", participants=" + List.copyOf(match.participants)
            + "). The region assignment was retained. Review this match and use the audited support transfer procedure in REGIONAL_POINTS.md if combat never started.");
    }

    private void notifyMatchParticipants(Match match, String messageKey, Map<String, Object> values) {
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) messages.send(player, messageKey, values);
        }
    }

    private void activateCombatVerified(Match match) {
        if (match.finished || match.status != MatchStatus.PREPARING || !activeMatches.contains(match)) return;
        long graceMillis = Math.max(0, plugin.getConfig().getLong("battles.disconnect-grace-seconds", 60)) * 1000L;
        if (!participantsReadyForCombat(match)) {
            abort(match, "A participant became unavailable during the countdown.");
            return;
        }
        match.status = MatchStatus.ACTIVE;
        match.combatStartedAt = System.currentTimeMillis();
        for (UUID id : new HashSet<>(match.disconnected.keySet())) {
            Player reconnected = Bukkit.getPlayer(id);
            if (reconnected != null) {
                match.disconnected.remove(id);
                match.disconnectedNames.remove(id);
                continue;
            }
            if (graceMillis <= 0) {
                match.eliminated.add(id);
                match.disconnected.remove(id);
                match.disconnectedNames.remove(id);
                continue;
            }
            match.disconnected.put(id, match.combatStartedAt);
            String name = match.disconnectedNames.getOrDefault(id, "A player");
            Map<String, Object> values = Map.of("player", name,
                "seconds", plugin.getConfig().getInt("battles.disconnect-grace-seconds", 60));
            Set<UUID> recipients = new HashSet<>(match.participants);
            for (var entry : spectators.entrySet())
                if (entry.getValue().match == match && !entry.getValue().returning) recipients.add(entry.getKey());
            for (UUID recipientId : recipients) {
                Player recipient = Bukkit.getPlayer(recipientId);
                if (recipient != null) messages.send(recipient, "battle.player-disconnected", values);
            }
        }
        showCountdownGo(match);
        Set<UUID> hornListeners = new HashSet<>(match.participants);
        for (var entry : spectators.entrySet())
            if (entry.getValue().match == match && !entry.getValue().returning) hornListeners.add(entry.getKey());
        for (UUID id : hornListeners) {
            Player listener = Bukkit.getPlayer(id);
            if (listener != null)
                listener.playSound(listener.getLocation(), "minecraft:item.goat_horn.sound.0",
                    org.bukkit.SoundCategory.RECORDS, 1.0f, 1.0f);
        }
        announcePublicMatchStart(match);
        matchTabs.refreshSoon();
    }

    private void notifyMatchParticipants(Match match, String messageKey) {
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) messages.send(player, messageKey);
        }
    }

    private void notifyRegionMatchMismatch(Match match, UUID playerId, String lockedRegion, String serverRegion) {
        String affected = playerId == null ? "a participant" : playerName(playerId);
        Map<String, Object> values = Map.of("player", affected,
            "locked-region", lockedRegion == null ? "another region" : lockedRegion,
            "server-region", serverRegion == null ? "this region" : serverRegion);
        notifyMatchParticipants(match, "battle.region-start-blocked");
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null && (playerId == null || id.equals(playerId)))
                messages.send(player, "battle.region-mismatch", values);
        }
    }

    private void enterArenaAndStartCountdownVerified(Match match) {
        if (match.finished || match.status != MatchStatus.PREPARING || !activeMatches.contains(match) || !match.recoverySnapshotReady) return;
        if (!reserveCurrentTeams(match)) { abort(match, "A participant's team changed before arena entry."); return; }
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            PlayerState state = match.states.get(id);
            if (player == null || player.isDead() || byPlayer.get(id) != match || state == null || !recovery.hasPending(id)
                || !matchesCapturedState(player, state)) {
                abort(match, "A selected participant changed state before arena entry.");
                return;
            }
        }
        double size = match.arenaSize;
        match.border = Bukkit.createWorldBorder();
        match.border.setCenter(match.center.getX(), match.center.getZ()); match.border.setSize(size); match.border.setDamageBuffer(0); match.border.setDamageAmount(0); match.border.setWarningDistance(8); match.border.setWarningTimeTicks(160);
        int teamIndex = 0;
        for (Team team : List.of(match.teamA, match.teamB)) {
            List<UUID> members = match.participants.stream().filter(id -> teamFor(match, id) != null && teamFor(match, id).id().equals(team.id())).toList();
            double baseAngle = teamIndex++ == 0 ? 0 : Math.PI;
            for (int i = 0; i < members.size(); i++) {
                UUID id = members.get(i); Player player = Bukkit.getPlayer(id);
                if (player == null) { abort(match, "A selected participant disconnected before battle start."); return; }
                PlayerState state = match.states.get(id);
                if (state == null || !recovery.hasPending(id)) { abort(match, "A participant recovery snapshot is missing."); return; }
                double angle = baseAngle + (i - (members.size() - 1) / 2.0) * 0.22;
                double edgeBuffer = Math.max(0, plugin.getConfig().getInt("battles.arena-edge-buffer", 8));
                double radius = Math.max(1, Math.min(size * 0.42, size / 2.0 - edgeBuffer - 2));
                double spawnX = match.center.getX() + Math.cos(angle) * radius;
                double spawnZ = match.center.getZ() + Math.sin(angle) * radius;
                Location spawn = safeArenaSpawn(match, spawnX, spawnZ);
                if (spawn == null) {
                    arenaCells.invalidate(match.cellLease, "No safe dry spawn could be found.");
                    abort(match, "No safe dry spawn could be found in the reserved arena."); return;
                }
                spawn.setDirection(match.center.toVector().subtract(spawn.toVector()));
                player.leaveVehicle();
                match.enteredParticipants.add(id); // State is now being changed; every abort must restore it.
                player.setGameMode(GameMode.SURVIVAL);
                if (player.getGameMode() != GameMode.SURVIVAL) { abort(match, "A participant's game mode change was rejected."); return; }
                player.setFallDistance(0);
                if (!teleport(player, spawn)) { abort(match, "Could not teleport a participant into the arena."); return; }
                match.floor.rememberSpawn(spawn);
                applyBattleBorder(match, player);
            }
        }
        matchTabs.refreshSoon();
        int countdown = Math.max(0, plugin.getConfig().getInt("battles.starting-countdown-seconds", 10));
        sendMatchStartInfo(match);
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                if (countdown > 0) showCountdown(player, countdown);
            }
        }
        if (countdown > 0) {
            int[] secondsRemaining = {countdown - 1};
            match.countdownTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
                if (match.finished || match.status != MatchStatus.PREPARING) {
                    cancelCountdown(match);
                    return;
                }
                if (secondsRemaining[0] <= 0) {
                    activateCombat(match);
                    return;
                }
                for (UUID id : match.participants) {
                    Player player = Bukkit.getPlayer(id);
                    if (player != null) showCountdown(player, secondsRemaining[0]);
                }
                secondsRemaining[0]--;
            }, TICKS_PER_SECOND, TICKS_PER_SECOND);
        } else {
            activateCombat(match);
        }
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
    }

    private Location safeArenaSpawn(Match match, double desiredX, double desiredZ) {
        int baseX = (int) Math.floor(desiredX), baseZ = (int) Math.floor(desiredZ);
        // Loaded, ticketed chunks only. Bounded search avoids generation and unsafe water/lava spawns.
        for (int radius = 0; radius <= 8; radius += 2) {
            for (int dx = -radius; dx <= radius; dx += 2) for (int dz = -radius; dz <= radius; dz += 2) {
                if (radius > 0 && Math.abs(dx) != radius && Math.abs(dz) != radius) continue;
                int x = baseX + dx, z = baseZ + dz;
                if (Math.abs(x + .5 - match.center.getX()) > match.arenaSize / 2 - 2
                    || Math.abs(z + .5 - match.center.getZ()) > match.arenaSize / 2 - 2) continue;
                if (!match.world.isChunkLoaded(x >> 4, z >> 4)) continue;
                int y = match.world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                if (y + 2 >= match.world.getMaxHeight()) continue;
                Block ground = match.world.getBlockAt(x, y, z), feet = match.world.getBlockAt(x, y + 1, z), head = match.world.getBlockAt(x, y + 2, z);
                if (!ground.getType().isSolid() || !feet.isPassable() || !head.isPassable()
                    || ArenaFloor.unsafeSpawnBlock(ground) || ArenaFloor.unsafeSpawnBlock(feet) || ArenaFloor.unsafeSpawnBlock(head)) continue;
                return new Location(match.world, x + .5, y + 1.1, z + .5);
            }
        }
        return null;
    }

    private void showCountdown(Player player, int seconds) {
        player.sendTitle(messages.raw("battle.title"),
            messages.text("battle.countdown-subtitle", Map.of("seconds", seconds)), 0, 25, 5);
        float pitch = Math.max(0.5f, Math.min(2.0f, 0.5f + (10 - Math.min(10, seconds)) * 0.15f));
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f, pitch);
    }

    private void sendMatchStartInfo(Match match) {
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player == null) continue;
            Map<String, Object> details = new HashMap<>();
            String key;
            if (match.solo) {
                Team yourSide = teamFor(match, id);
                Team otherSide = opponent(match, yourSide);
                key = "battle.solo-match-start-info";
                details.put("opponent", otherSide.name());
                details.put("opponent_points", otherSide.points());
                details.put("you", yourSide.name());
                details.put("your_points", yourSide.points());
            } else {
                key = "battle.match-start-info";
                details.put("team_a", "&f" + match.teamA.name());
                details.put("points_a", match.teamA.points());
                details.put("members_a", matchMembers(match, match.teamA));
                details.put("team_b", "&f" + match.teamB.name());
                details.put("points_b", match.teamB.points());
                details.put("members_b", matchMembers(match, match.teamB));
            }
            messages.lines(key, details).forEach(player::sendMessage);
        }
    }

    private String matchMembers(Match match, Team team) {
        return match.participants.stream()
            .filter(id -> teamFor(match, id) == team)
            .sorted(Comparator.comparingInt(id -> {
                Team.Role role = team.role(id);
                return role == null ? Team.Role.MEMBER.ordinal() : role.ordinal();
            }))
            .map(id -> {
                Team.Role role = team.role(id);
                String roleName = role == null ? "Member" : role.name().charAt(0) + role.name().substring(1).toLowerCase(Locale.ROOT);
                return "&8• &7" + roleName + ": &f" + playerName(id);
            })
            .collect(Collectors.joining("\n"));
    }

    private void announceMatchResults(Match match, int deltaA, int deltaB) {
        if (match.resultAnnounced) return;
        match.resultAnnounced = true;
        Team winner = match.winner;
        Team loser = winner == null ? null : losingTeam(match, winner);
        int pointsA = match.solo ? teams.soloStats(match.teamA.owner()).points() : match.teamA.points();
        int pointsB = match.solo ? teams.soloStats(match.teamB.owner()).points() : match.teamB.points();
        String deltaAText = !match.ranked || winner == null ? "&7—" : (deltaA >= 0 ? "&a+" : "&c") + deltaA;
        String deltaBText = !match.ranked || winner == null ? "&7—" : (deltaB >= 0 ? "&a+" : "&c") + deltaB;
        Map<String, Object> details = new HashMap<>();
        details.put("team_a", "&f" + match.teamA.name()); details.put("points_a", pointsA); details.put("delta_a", deltaAText);
        details.put("team_b", "&f" + match.teamB.name()); details.put("points_b", pointsB); details.put("delta_b", deltaBText);
        details.put("winner", winner == null ? "&7Draw" : "&f" + winner.name());
        details.put("winner_points", winner == null ? "—" : winner == match.teamA ? pointsA : pointsB);
        details.put("winner_delta", winner == null ? "&7—" : winner == match.teamA ? deltaAText : deltaBText);
        details.put("loser", loser == null ? "&7Draw" : "&f" + loser.name());
        details.put("loser_points", loser == null ? "—" : loser == match.teamA ? pointsA : pointsB);
        details.put("loser_delta", loser == null ? "&7—" : loser == match.teamA ? deltaAText : deltaBText);
        details.put("seconds", match.lootSeconds);
        String key = winner == null ? "battle.match-result-draw" : "battle.match-result-team";
        List<Component> lines = messages.componentLines(key, details).stream()
            .map(cerberooz.cerberooz.strafeSMPCore.message.MatchResultIcons::render).toList();
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player == null) continue;
            String personalKey = winner == null ? "battle.match-result-draw-personal"
                : teamFor(match, id) == winner
                    ? (match.solo ? "battle.match-result-solo-winner-personal" : "battle.match-result-winner-personal")
                    : (match.solo ? "battle.match-result-solo-loser-personal" : "battle.match-result-loser-personal");
            // Winners need the leave command; a draw needs the no-rating-change confirmation.
            // The immediate outcome already told losers they lost.
            List<String> personal = winner == null || match.lootSeconds > 0 && teamFor(match, id) == winner && byPlayer.get(id) == match && match.status == MatchStatus.LOOT
                ? messages.lines(personalKey, details) : messages.list("battle.match-result-footer");
            lines.forEach(player::sendMessage);
            personal.forEach(player::sendMessage);
        }
    }

    private void showCountdownGo(Match match) {
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) player.sendTitle(messages.raw("battle.title"), messages.text("battle.countdown-go", Map.of()), 0, 30, 5);
        }
    }

    private void cancelCountdown(Match match) {
        if (match.countdownTask == null) return;
        match.countdownTask.cancel();
        match.countdownTask = null;
    }

    private void tickMatch(Match match, long now) {
        if (match.finished) return;
        if (match.status == MatchStatus.RESTORING) { releaseWhenRecovered(match); return; }
        if (match.status == MatchStatus.PREPARING && !match.rosterRequired.isEmpty() && match.rosterDeadline > 0 && now >= match.rosterDeadline) {
            abort(match, "The battle roster was not selected in time.");
            return;
        }
        if (match.status == MatchStatus.PREPARING && match.combatStartedAt == 0 && match.center != null) return;
        if (match.status == MatchStatus.ACTIVE) {
            if (match.drawVote != null && now >= match.drawVote.expiresAt) invalidateDrawVote(match);
            int disconnectGrace = Math.max(0, plugin.getConfig().getInt("battles.disconnect-grace-seconds", 60));
            for (var entry : new ArrayList<>(match.disconnected.entrySet())) {
                if ((combatBodies()==null||!combatBodies().ownsDisconnect(entry.getKey())) && now - entry.getValue() >= disconnectGrace * 1000L) {
                    match.eliminated.add(entry.getKey()); match.disconnected.remove(entry.getKey());
                    match.disconnectedNames.remove(entry.getKey());
                    invalidateDrawOnElimination(match);
                }
            }
            long configuredGlowAfter = plugin.getConfig().getLong("battles.glow-after-seconds", -1);
            boolean glowEnabled = configuredGlowAfter >= 0;
            long glowAfter = Math.max(0, configuredGlowAfter);
            long shrinkAfter = Math.max(glowEnabled ? glowAfter + 1 : 0,
                plugin.getConfig().getLong("battles.border-shrink-after-seconds", 300));
            if (!glowEnabled && match.glowTriggered) {
                match.glowTriggered = false;
                for (UUID id : match.participants) {
                    Player player = Bukkit.getPlayer(id);
                    if (player != null && byPlayer.get(id) == match) player.setGlowing(false);
                }
            }
            if (glowEnabled && match.combatStartedAt > 0 && !match.glowTriggered && now - match.combatStartedAt >= glowAfter * 1000L) {
                match.glowTriggered = true;
                for (UUID id : match.participants) { Player p = Bukkit.getPlayer(id); if (p != null && byPlayer.get(id) == match && !match.eliminated.contains(id)) { p.setGlowing(true); messages.send(p, "battle.glowing"); } }
            }
            if (match.combatStartedAt > 0 && !match.borderShrinking && now - match.combatStartedAt >= shrinkAfter * 1000L) {
                match.borderShrinking = true;
                long duration = Math.min(Integer.MAX_VALUE / TICKS_PER_SECOND,
                    Math.max(1, plugin.getConfig().getLong("battles.border-shrink-duration-seconds", 300)));
                match.borderShrinkStartedTick = Integer.toUnsignedLong(Bukkit.getCurrentTick());
                match.borderShrinkDurationTicks = duration * TICKS_PER_SECOND;
                match.borderShrinkStartingSize = match.border.getSize();
                match.borderShrinkMinimumSize = minimumSuddenDeathBorderSize(match);
                match.suddenDeathStarted = false;
                match.border.changeSize(match.borderShrinkMinimumSize, duration * TICKS_PER_SECOND);
                for (UUID id : match.participants) {
                    Player p = Bukkit.getPlayer(id);
                    if (p != null && byPlayer.get(id) == match && isConfined(match, id)) {
                        applyBattleBorder(match, p);
                        messages.send(p, "battle.border-shrinking");
                    }
                }
            }
            startSuddenDeathIfReady(match);
            tickBorderDamage(match);
            Team winner = remainingTeam(match);
            if (winner != null) finishMatch(match, winner);
            else if (alive(match, match.teamA).isEmpty() && alive(match, match.teamB).isEmpty()) finishMatch(match, null);
        } else if (match.status == MatchStatus.LOOT && now >= match.lootEndsAt) {
            endLoot(match);
        }
    }

    private void tickArenaFloors(long now) {
        for (Match match : List.copyOf(activeMatches)) {
            if (match.finished || match.status != MatchStatus.ACTIVE || !match.borderShrinking || match.floor == null) continue;
            double floorY = match.floor.height(borderShrinkProgress(match, now));
            for (UUID id : match.participants) {
                if (match.finished || match.status != MatchStatus.ACTIVE) break;
                Player player = Bukkit.getPlayer(id);
                if (player == null || !player.isOnline() || player.isDead() || byPlayer.get(id) != match
                    || !isConfined(match, id) || !match.world.equals(player.getWorld())
                    || (combatBodies() != null && combatBodies().restorePending(id))) {
                    match.floorWarnings.remove(id);
                    match.floorRescueAttempts.remove(id);
                    continue;
                }
                Location location = player.getLocation();
                double distance = location.getY() - floorY;
                if (distance <= FLOOR_WARNING_DISTANCE) {
                    if (match.floorWarnings.add(id)) player.showTitle(FLOOR_WARNING);
                } else {
                    match.floorWarnings.remove(id);
                }
                if (distance > 0) {
                    match.floorRescueAttempts.remove(id);
                    if (distance <= 8) showArenaFloor(match, player, location, floorY);
                    continue;
                }
                Long attempted = match.floorRescueAttempts.get(id);
                if (attempted != null && elapsedBorderTicks(now, attempted) < TICKS_PER_SECOND) continue;
                match.floorRescueAttempts.put(id, now);
                Location surface = match.floor.rescueLocation(location, floorY);
                if (surface != null && teleport(player, surface)) {
                    player.setVelocity(new Vector());
                    player.setFallDistance(0);
                }
            }
        }
    }

    private void showArenaFloor(Match match, Player player, Location origin, double floorY) {
        double halfSize = match.arenaSize / 2.0;
        for (int dx = -2; dx <= 2; dx += 2) {
            for (int dz = -2; dz <= 2; dz += 2) {
                double x = origin.getX() + dx, z = origin.getZ() + dz;
                if (Math.abs(x - match.center.getX()) <= halfSize && Math.abs(z - match.center.getZ()) <= halfSize)
                    player.spawnParticle(Particle.DUST, x, floorY + .05, z, 1, 0, 0, 0, 0, FLOOR_DUST);
            }
        }
    }

    private void tickBorderDamage(Match match) {
        if (stopping || !plugin.isEnabled() || match.finished || match.status != MatchStatus.ACTIVE
            || !match.borderShrinking || match.border == null || match.world == null) return;
        long now = Integer.toUnsignedLong(Bukkit.getCurrentTick());
        double starting = Math.max(0.5, borderDamageSetting("starting-damage", 1.0));
        double increase = Math.max(0, borderDamageSetting("increase-amount", 1.0));
        double maximum = Math.max(starting, borderDamageSetting("max-damage", 20.0));
        for (UUID id : match.participants) {
            if (match.finished || match.status != MatchStatus.ACTIVE) break;
            Player player = Bukkit.getPlayer(id);
            if (player == null || !player.isOnline() || player.isDead() || byPlayer.get(id) != match || match.eliminated.contains(id)
                || !player.getWorld().equals(match.world)) {
                if(combatBodies()==null||!combatBodies().ownsDisconnect(id)){
                    match.outsideSinceTick.remove(id);
                    match.lastBorderDamageTick.remove(id);
                }
                continue;
            }
            boolean insideBorder = isInsideShrinkingBorder(match, player.getLocation());
            if (insideBorder) {
                match.outsideSinceTick.remove(id);
                match.lastBorderDamageTick.remove(id);
                continue;
            }
            long outsideSinceTick = match.outsideSinceTick.computeIfAbsent(id, ignored -> now);
            long lastDamage = match.lastBorderDamageTick.computeIfAbsent(id, ignored -> outsideSinceTick);
            if (elapsedBorderTicks(now, lastDamage) < BORDER_DAMAGE_INTERVAL_TICKS) continue;
            long escalationTicks = Math.max(0L, elapsedBorderTicks(now, outsideSinceTick) - TICKS_PER_SECOND);
            double damage = Math.min(maximum, starting + (escalationTicks / BORDER_DAMAGE_INCREASE_TICKS) * increase);
            applyBorderDamage(match, player, id, damage, now);
        }
    }

    private void applyBorderDamage(Match match, Player player, UUID playerId, double damage, long now) {
        // Fail closed if a match ended or the plugin began shutting down between
        // the periodic scan and this pulse. This also prevents stale callbacks
        // from applying battle damage after a participant has been detached.
        if (stopping || !plugin.isEnabled() || match.finished || match.status != MatchStatus.ACTIVE
            || byPlayer.get(playerId) != match || !match.participants.contains(playerId)
            || match.eliminated.contains(playerId) || !match.borderShrinking
            || !player.isOnline() || player.isDead() || !player.getWorld().equals(match.world)
            || isInsideShrinkingBorder(match, player.getLocation())) return;
        double before = player.getHealth() + player.getAbsorptionAmount();
        match.applyingBorderDamage.put(playerId, damage);
        try {
            player.damage(damage, org.bukkit.damage.DamageSource.builder(org.bukkit.damage.DamageType.OUTSIDE_BORDER).build());
        } finally {
            match.applyingBorderDamage.remove(playerId);
        }
        // A recent PvP hit can temporarily absorb this pulse through hurt immunity.
        // Retry next sample instead of treating a suppressed pulse as damage delivered.
        if (player.isDead() || player.getHealth() + player.getAbsorptionAmount() < before) {
            match.lastBorderDamageTick.put(playerId, now);
        } else if (match.blockedBorderDamageWarnings.add(playerId)) {
            plugin.getLogger().warning("Border damage did not reduce health for " + player.getName()
                + " in match " + match.id + "; check god mode/damage protection. Invulnerable="
                + player.isInvulnerable() + ", game mode=" + player.getGameMode());
        }
    }

    private void startSuddenDeathIfReady(Match match) {
        if (!match.borderShrinking || match.suddenDeathStarted || match.border == null || match.borderShrinkDurationTicks <= 0) return;
        long now = Integer.toUnsignedLong(Bukkit.getCurrentTick());
        if (elapsedBorderTicks(now, match.borderShrinkStartedTick) < match.borderShrinkDurationTicks) return;
        match.suddenDeathStarted = true;
        match.border.setSize(match.borderShrinkMinimumSize);
        String radius = formatBorderRadius(match.borderShrinkMinimumSize / 2.0);
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null && byPlayer.get(id) == match && !match.eliminated.contains(id))
                messages.send(player, "battle.sudden-death", Map.of("radius", radius));
        }
    }

    private double suddenDeathMinimumRadius(Match match) {
        double configured = plugin.getConfig().getDouble("battles.sudden-death.minimum-radius", 8.0);
        if (!Double.isFinite(configured)) configured = 8.0;
        double maxRadius = Math.max(0.5, match.borderShrinkStartingSize / 2.0);
        return Math.max(0.5, Math.min(maxRadius, Math.min(10_000.0, configured)));
    }

    private double minimumSuddenDeathBorderSize(Match match) {
        return Math.max(1.0, Math.min(match.borderShrinkStartingSize, suddenDeathMinimumRadius(match) * 2.0));
    }

    private static String formatBorderRadius(double radius) {
        if (radius == Math.rint(radius)) return Long.toString((long) radius);
        return Double.toString(radius);
    }

    private double borderDamageSetting(String key, double fallback) {
        double value = plugin.getConfig().getDouble("battles.border-damage." + key, fallback);
        return Double.isFinite(value) ? Math.min(1_000_000, value) : fallback;
    }

    private static long elapsedBorderTicks(long now, long then) { return (now - then) & 0xffff_ffffL; }

    private double shrinkingBorderSize(Match match, long now) {
        if (!match.borderShrinking || match.borderShrinkDurationTicks <= 0) return match.arenaSize;
        double minimumSize = match.borderShrinkMinimumSize;
        return Math.max(minimumSize, match.borderShrinkStartingSize + (minimumSize - match.borderShrinkStartingSize)
            * borderShrinkProgress(match, now));
    }

    private static double borderShrinkProgress(Match match, long now) {
        return Math.min(1.0, (double) elapsedBorderTicks(now, match.borderShrinkStartedTick) / match.borderShrinkDurationTicks);
    }

    private boolean isInsideShrinkingBorder(Match match, Location location) {
        if (match.border == null || match.center == null || location == null || location.getWorld() != match.world) return false;
        double size = shrinkingBorderSize(match, Integer.toUnsignedLong(Bukkit.getCurrentTick()));
        double half = size / 2.0;
        return Math.abs(location.getX() - match.center.getX()) < half
            && Math.abs(location.getZ() - match.center.getZ()) < half;
    }

    private void finishMatch(Match match, Team winner) {
        if(combatBodies()!=null&&combatBodies().pendingLoot(match.id))return;
        if (match.finished || match.status == MatchStatus.LOOT || match.status == MatchStatus.RESTORING) return;
        cancelCountdown(match);
        match.drawVote = null;
        clearBorderDamageState(match);
        match.status = MatchStatus.LOOT;
        if(combatBodies()!=null)combatBodies().endMatch(match.id,match.participants);
        if (match.border != null) match.border.setSize(match.arenaSize);
        match.winner = winner;
        long endedAt = System.currentTimeMillis();
        match.endedAt = endedAt;
        match.lootEndsAt = endedAt + match.lootSeconds * 1000L;
        // Combat is over even while the winners collect loot. PvPManager must not
        // retain a tag that blocks their later PLUGIN return teleport.
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null && byPlayer.get(id) == match) combatTags.clearCombat(player);
        }
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            Team memberSide = teamFor(match, id);
            if (player == null || memberSide == null) continue;
            String otherSide = opponent(match, memberSide).name();
            if (winner == null) messages.send(player, match.solo ? "battle.solo-draw" : "battle.battle-draw", Map.of());
            else if (memberSide.id().equals(winner.id())) {
                messages.send(player, match.lootSeconds > 0 ? (match.solo ? "battle.solo-win" : "battle.loot")
                    : (match.solo ? "battle.solo-win-immediate" : "battle.win-immediate"), Map.of("opponent", otherSide, "seconds", match.lootSeconds));
            } else {
                messages.send(player, match.solo ? "battle.solo-loss" : "battle.eliminated", Map.of("opponent", otherSide));
                PlayerState state = match.states.get(id);
                if (state != null) returnPlayerWhenReady(match, player, state, false, 0);
            }
        }
        MatchRating rating = matchRating(match, winner, endedAt);
        // Submit count lookup, rating, history and outbox together before recovery
        // can release anyone. No second main-thread dispatch is needed to save.
        if (match.solo) saveSoloResult(match, winner == null ? null : winner.owner(), rating, endedAt);
        else saveTeamResult(match, winner, rating, endedAt);
        if (winner == null) { match.lootEndsAt = endedAt; endLoot(match); }
        else {
            if (match.lootSeconds == 0) endLoot(match);
        }
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
        if (match.solo) for (UUID id : match.participants) { Player player = Bukkit.getPlayer(id); if (player != null) refreshSoloMenu(player); }
        matchTabs.refreshSoon();
    }

    private void captureLootSettings(Match match) {
        match.lootSeconds = Math.max(0, plugin.getConfig().getInt("battles.loot-duration-seconds", 60));
    }

    private void saveSoloResult(Match match, UUID winnerId, MatchRating rating, long endedAt) {
        UUID playerA = match.teamA.owner(), playerB = match.teamB.owner();
        teams.updateSoloMatchResult(playerA, playerB, winnerId, rating, match.ranked, match.startedAt, endedAt, match.id).whenComplete((deltas, error) -> {
            if (error != null) {
                reportUnpersistedMatch(match, "player", playerA, playerB, endedAt, error);
                return;
            }
            int deltaA = deltas.sideA(), deltaB = deltas.sideB();
            announceMatchResults(match, deltaA, deltaB);
        });
    }

    private void saveTeamResult(Match match, Team winner, MatchRating rating, long endedAt) {
        teams.updateMatchResult(match.teamA, match.teamB, winner, match.ranked, rating, match.battleSize, match.startedAt, endedAt, match.id)
            .whenComplete((deltas, error) -> {
                if (error != null) {
                    reportUnpersistedMatch(match, "team", match.teamA.id(), match.teamB.id(), endedAt, error);
                    return;
                }
                int deltaA = deltas.sideA(), deltaB = deltas.sideB();
                announceMatchResults(match, deltaA, deltaB);
            });
    }

    private void reportUnpersistedMatch(Match match, String subjectType, UUID sideA, UUID sideB, long endedAt, Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        plugin.getLogger().severe("Match result was not persisted (matchId=" + match.id + ", subjectType=" + subjectType
            + ", sideA=" + sideA + ", sideB=" + sideB + ", ranked=" + match.ranked + ", startedAt=" + match.startedAt
            + ", endedAt=" + endedAt + "): " + cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage()));
        for (UUID playerId : match.participants) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) messages.send(player, "battle.result-not-persisted", Map.of("match_id", match.id.toString()));
        }
    }

    private MatchRating matchRating(Match match, Team winner, long endedAt) {
        double k = Math.max(1, plugin.getConfig().getDouble("battles.points.rating-k", plugin.getConfig().getDouble("competitive.rating-k", 32)));
        double minMultiplier = Math.max(0.0, Math.min(1.0, plugin.getConfig().getDouble("competitive.repeat-match-dampening", 0.15)));
        long window = Math.max(0, plugin.getConfig().getLong("competitive.repeat-match-window-hours", 24)) * 3600_000L;
        boolean enabled = match.ranked && winner != null && (match.solo ? competitiveSoloEnabled() : competitiveTeamEnabled());
        return new MatchRating(enabled, winner != null && winner.id().equals(match.teamA.id()),
            match.teamA.points(), match.teamB.points(), k, minMultiplier, endedAt - window);
    }

    private Team losingTeam(Match match, Team winner) { return winner.id().equals(match.teamA.id()) ? match.teamB : match.teamA; }

    private void endLoot(Match match) {
        if (match.finished || match.status == MatchStatus.RESTORING) return;
        match.status = MatchStatus.RESTORING;
        matchTabs.refreshSoon();
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id); PlayerState state = match.states.get(id);
            if (player != null && state != null) returnPlayerWhenReady(match, player, state, match.lootSeconds > 0, 0);
            // Offline players already have the full durable snapshot saved before arena entry.
        }
        for (Map.Entry<UUID, SpectatorSession> entry : new HashMap<>(spectators).entrySet()) {
            if (entry.getValue().match != match) continue;
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null) beginSpectatorReturn(player, entry.getValue(), false);
        }
        match.blocksRestored = true;
        releaseWhenRecovered(match);
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
    }

    private void releaseWhenRecovered(Match match) {
        if (match.finished || match.status != MatchStatus.RESTORING || !match.blocksRestored) return;
        // Keep the arena reserved until online participants and spectators have
        // returned. A cancelled teleport must not allow a new match over them.
        for (UUID id : match.enteredParticipants) if (Bukkit.getPlayer(id) != null) return;
        for (RecoveryAttempt attempt : recoveryAttempts.values())
            if (attempt.match == match && attempt.player.isOnline()) return;
        for (Map.Entry<UUID, SpectatorSession> entry : spectators.entrySet())
            if (entry.getValue().match == match && Bukkit.getPlayer(entry.getKey()) != null) return;
        release(match);
    }

    private void release(Match match) {
        if(combatBodies()!=null&&combatBodies().pendingLoot(match.id))return;
        if(combatBodies()!=null)combatBodies().endMatch(match.id,match.participants);
        cancelCountdown(match);
        match.drawVote = null;
        clearBorderDamageState(match);
        for (Map.Entry<UUID, SpectatorSession> entry : new HashMap<>(spectators).entrySet()) {
            if (entry.getValue().match == match) {
                Player spectator = Bukkit.getPlayer(entry.getKey());
                if (spectator != null) beginSpectatorReturn(spectator, entry.getValue(), false);
                else spectators.remove(entry.getKey(), entry.getValue());
            }
        }
        match.finished = true;
        if (match.arenaFuture != null) match.arenaFuture.cancel(false);
        if (!stopping && match.cellLease != null) { arenaCells.release(match.cellLease); match.cellLease = null; }
        releaseArenaTickets(match);
        releaseTeamReservations(match);
        activeMatches.remove(match);
        pendingMatchAccountChecks.remove(match.id);
        pendingMatchRegionClaims.remove(match.id);
        byTeam.remove(match.teamA.id(), match); byTeam.remove(match.teamB.id(), match);
        for (UUID id : new HashSet<>(byPlayer.keySet())) if (byPlayer.get(id) == match) byPlayer.remove(id);
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
    }

    private void abort(Match match, String reason) {
        if (match.finished || match.status == MatchStatus.RESTORING) return;
        plugin.getLogger().warning("Match startup/operation aborted (matchId=" + match.id + ", status=" + match.status
            + ", cell=" + (match.cellLease == null ? "none" : match.cellLease.id()) + "): " + reason);
        if (match.regionClaimConfirmed) {
            logCompetitiveClaimReview(match, "Combat did not start after the API committed the participant assignment.");
        } else if (match.regionClaimRequested && !match.regionClaimRejected) {
            logCompetitiveClaimReview(match, "Combat did not start while region authorization was pending or its response was ambiguous; the API may have committed the participant assignment.");
        }
        cancelCountdown(match);
        match.drawVote = null;
        clearBorderDamageState(match);
        match.status = MatchStatus.RESTORING;
        if (match.arenaFuture != null) match.arenaFuture.cancel(false);
        clearUnenteredSnapshots(match);
        for (UUID id : new HashSet<>(match.candidates.values().stream().flatMap(Collection::stream).map(Player::getUniqueId).toList())) {
            Player player = Bukkit.getPlayer(id); PlayerState state = match.states.get(id);
            if (player != null && state != null) returnPlayerWhenReady(match, player, state, false, 0);
            if (player != null) messages.send(player, "battle.cancelled", Map.of("reason", reason));
        }
        for (Map.Entry<UUID, SpectatorSession> entry : new HashMap<>(spectators).entrySet()) {
            if (entry.getValue().match != match) continue;
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null) beginSpectatorReturn(player, entry.getValue(), false);
        }
        match.blocksRestored = true;
        releaseWhenRecovered(match);
    }

    private void clearBorderDamageState(Match match) {
        match.outsideSinceTick.clear();
        match.lastBorderDamageTick.clear();
        match.applyingBorderDamage.clear();
        match.floorWarnings.clear();
        match.floorRescueAttempts.clear();
    }

    private void returnPlayerWhenReady(Match match, Player player, PlayerState state, boolean announce, int attempt) {
        UUID id = player.getUniqueId();
        if (match.states.get(id) != state || !match.enteredParticipants.contains(id)) return;
        Match current = byPlayer.get(id);
        if (current != null && current != match) return;
        match.returningParticipants.add(id);
        startRecovery(player, match, null, announce);
    }

    private boolean teleport(Player player, Location destination) {
        teleports.add(player.getUniqueId());
        try {
            boolean moved = player.teleport(destination, TeleportCause.PLUGIN);
            if (!moved) {
                Location from = player.getLocation();
                plugin.getLogger().warning("Teleport was rejected (player=" + player.getName() + ", cause=PLUGIN, from="
                    + from.getWorld().getName() + ", to=" + destination.getWorld().getName() + " "
                    + destination.getBlockX() + "," + destination.getBlockY() + "," + destination.getBlockZ() + ").");
            }
            return moved;
        } finally { teleports.remove(player.getUniqueId()); }
    }

    private void applyBattleBorder(Match match, Player player) {
        if (match.finished || byPlayer.get(player.getUniqueId()) != match || !isConfined(match, player.getUniqueId())
            || !player.getWorld().equals(match.world)) return;
        player.setWorldBorder(match.border);
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!match.finished && byPlayer.get(player.getUniqueId()) == match && player.isOnline() && isConfined(match, player.getUniqueId())
                && player.getWorld().equals(match.world)) player.setWorldBorder(match.border);
        });
    }

    private void checkVictory(Match match) {
        if (match.finished || match.status != MatchStatus.ACTIVE) return;
        Team winner = remainingTeam(match);
        if (winner != null) finishMatch(match, winner);
        else if (alive(match, match.teamA).isEmpty() && alive(match, match.teamB).isEmpty()) finishMatch(match, null);
    }

    private Team remainingTeam(Match match) {
        boolean aliveA = !alive(match, match.teamA).isEmpty(); boolean aliveB = !alive(match, match.teamB).isEmpty();
        if (aliveA && !aliveB) return match.teamA;
        if (aliveB && !aliveA) return match.teamB;
        return null;
    }

    private List<UUID> alive(Match match, Team team) {
        return match.participants.stream().filter(id -> {
            Team owner = teamFor(match, id);
            return owner != null && owner.id().equals(team.id()) && !match.eliminated.contains(id);
        }).toList();
    }

    private int opponentAlive(Team team) {
        Match match = byTeam.get(team.id());
        if (match != null) return alive(match, team.id().equals(match.teamA.id()) ? match.teamB : match.teamA).size();
        match = matchForTeam(team);
        if (match == null) return 0;
        Match current = match;
        UUID member = team.members().keySet().stream().filter(id -> byPlayer.get(id) == current).findFirst().orElse(null);
        Team side = member == null ? null : teamFor(current, member);
        return side == null ? 0 : alive(current, opponent(current, side)).size();
    }

    private int[] deltaFor(Team team, Match match, int[] deltas) { return deltas; }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDeathLoot(PlayerDeathEvent event) {
        Match match = byPlayer.get(event.getEntity().getUniqueId());
        if (match != null && match.status == MatchStatus.ACTIVE && match.cellLease != null
            && match.participants.contains(event.getEntity().getUniqueId())
            && isInBattleArea(match, event.getEntity()))
            deathBarrels.store(match.id, event, () -> !stopping && !match.finished && match.cellLease != null
                && (match.status == MatchStatus.ACTIVE || match.status == MatchStatus.LOOT));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Match match = byPlayer.get(event.getEntity().getUniqueId());
        if (match != null || spectators.containsKey(event.getEntity().getUniqueId())) matchTabs.remove(event.getEntity().getUniqueId());
        if (match != null && match.status == MatchStatus.PREPARING) {
            abort(match, "A participant died during preparation.");
            return;
        }
        if (match == null || match.status != MatchStatus.ACTIVE) return;
        if (event.getEntity().getOpenInventory().getTopInventory().getHolder() instanceof ForfeitMenu) event.getEntity().closeInventory();
        match.eliminated.add(event.getEntity().getUniqueId());
        match.outsideSinceTick.remove(event.getEntity().getUniqueId());
        match.lastBorderDamageTick.remove(event.getEntity().getUniqueId());
        match.disconnected.remove(event.getEntity().getUniqueId());
        match.disconnectedNames.remove(event.getEntity().getUniqueId());
        invalidateDrawOnElimination(match);
        Bukkit.getScheduler().runTask(plugin, () -> checkVictory(match));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Match match = byPlayer.get(id);
        PlayerState state = match != null && match.eliminated.contains(id) ? match.states.get(id) : null;
        Location destination = state == null ? recovery.peek(id) : state.location;
        SpectatorSession spectator = spectators.get(id);
        if (spectator != null) { spectator.returning = true; matchTabs.remove(id); }
        if (!validReturnLocation(destination)) {
            boolean orphan = inBattleWorld(event.getRespawnLocation()) && !serverAdmin(event.getPlayer());
            if (recovery.hasPending(id) || orphan) destination = safeLocationFor(event.getPlayer());
            else destination = null;
        }
        if (destination == null) {
            if (matchAt(event.getRespawnLocation()) != null && !serverAdmin(event.getPlayer())) {
                Location safe = safeLocationFor(event.getPlayer());
                if (safe != null) event.setRespawnLocation(safe);
            }
            return;
        }
        event.setRespawnLocation(destination);
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = event.getPlayer();
            if (!player.isOnline() || player.isDead()) return;
            if (spectator != null) beginSpectatorReturn(player, spectator, false);
            else if (state != null) returnPlayerWhenReady(match, player, state, false, 0);
            else recoverIfNeeded(player);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        proxyTransferLeases.remove(playerId);
        friendlyRequests.entrySet().removeIf(e -> e.getKey().equals(playerId) || e.getValue().target().equals(playerId));
        cancelWaitingQueues(playerId, "battle.queue-roster-offline");
        rosterDrafts.values().removeIf(draft -> draft.initiator.equals(playerId));
        lastSafeLocations.remove(playerId);
        recoveryAttempts.remove(playerId); nextRecoveryAttemptAt.remove(playerId);
        SpectatorSession spectator = spectators.get(playerId);
        if (spectator != null) {
            spectator.returning = true;
            restoreSynchronously(event.getPlayer());
            spectators.remove(playerId, spectator);
            return;
        }
        UUID request = pendingSpectatorEntries.get(playerId);
        if (request != null) cleanupUnusedSpectatorSnapshot(event.getPlayer(), request);
        Match match = byPlayer.get(playerId);
        if (match == null) return;
        if (match.status == MatchStatus.PREPARING) {
            abort(match, "A participant disconnected during preparation.");
            return;
        }
        if (match.status == MatchStatus.ACTIVE) {
            if (match.eliminated.contains(playerId)) return;
            if (match.solo && match.drawVote != null && match.drawVote.proposer.equals(playerId)) invalidateDrawVote(match);
            int grace=Math.max(0,plugin.getConfig().getInt("battles.disconnect-grace-seconds",60));
            long bodySeconds=combatBodies()==null?0:(combatBodies().remainingMillis(playerId)+999)/1000;
            if(grace==0&&(combatBodies()==null||!combatBodies().ownsDisconnect(playerId))){
                match.eliminated.add(playerId); invalidateDrawOnElimination(match); checkVictory(match);
            }else{
                match.disconnected.put(playerId, System.currentTimeMillis());
                match.disconnectedNames.put(playerId, event.getPlayer().getName());
                Map<String, Object> values = Map.of("player", event.getPlayer().getName(),
                    "seconds", Math.max(grace,bodySeconds));
                Set<UUID> recipients = new HashSet<>(match.participants);
                for (var entry : spectators.entrySet())
                    if (entry.getValue().match == match && !entry.getValue().returning) recipients.add(entry.getKey());
                for (UUID id : recipients) {
                    if (id.equals(playerId)) continue;
                    Player recipient = Bukkit.getPlayer(id);
                    if (recipient != null) messages.send(recipient, "battle.player-disconnected", values);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if(combatBodies()!=null&&combatBodies().restorePending(player.getUniqueId()))return;
        resumeJoin(player);
    }

    public void resumeJoin(Player player) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player || combatBodies()!=null&&combatBodies().restorePending(player.getUniqueId())) return;
            for (Match votingMatch : drawMatches(player.getUniqueId(), true)) sendDrawRequest(player, votingMatch);
            Match match = byPlayer.get(player.getUniqueId());
            if (match != null && match.status == MatchStatus.ACTIVE) {
                Long disconnectedAt = match.disconnected.get(player.getUniqueId());
                long grace = Math.max(0, plugin.getConfig().getLong("battles.disconnect-grace-seconds", 60)) * 1000L;
                if (disconnectedAt != null && (combatBodies()==null||!combatBodies().ownsDisconnect(player.getUniqueId())) && System.currentTimeMillis() - disconnectedAt >= grace) {
                    match.eliminated.add(player.getUniqueId()); match.disconnected.remove(player.getUniqueId());
                    match.disconnectedNames.remove(player.getUniqueId());
                    invalidateDrawOnElimination(match); checkVictory(match);
                }
            }
            if (match != null && match.status == MatchStatus.ACTIVE && !match.eliminated.contains(player.getUniqueId())) {
                match.disconnected.remove(player.getUniqueId());
                match.disconnectedNames.remove(player.getUniqueId());
                if ((!player.getWorld().equals(match.world) || !insideArenaPlayerBounds(match, player.getLocation()))
                    && !teleport(player, match.center.clone())) {
                    plugin.getLogger().warning("Could not return " + player.getName() + " to the active battle.");
                    return;
                }
                applyBattleBorder(match, player);
            } else {
                recoverIfNeeded(player);
            }
        }, 1L);
    }

    private void recoverIfNeeded(Player player) {
        UUID id = player.getUniqueId();
        if (pendingBattleEntries.contains(id) || pendingSpectatorEntries.containsKey(id) || spectators.containsKey(id)) return;
        Match match = byPlayer.get(id);
        if (match != null && !match.finished && (match.status == MatchStatus.PREPARING
            || isAuthorizedInArena(match, id) && !match.returningParticipants.contains(id))) return;
        if (recovery.hasPending(id) || recovery.hasSpectatorReturn(player)
            || inBattleWorld(player.getLocation()) && !serverAdmin(player))
            startRecovery(player, match, null, false);
    }

    private boolean isSpectatorReturn(Player player) {
        UUID id = player.getUniqueId();
        return spectators.containsKey(id) || recovery.hasSpectatorReturn(player)
            || player.getGameMode() == GameMode.SPECTATOR && recovery.hasPending(id);
    }

    private void startRecovery(Player player, Match match, SpectatorSession spectator, boolean announce) {
        UUID id = player.getUniqueId();
        long now = System.currentTimeMillis();
        if (!player.isOnline() || player.isDead() || recoveryAttempts.containsKey(id) || pendingBattleEntries.contains(id)
            || pendingSpectatorEntries.containsKey(id) || now < nextRecoveryAttemptAt.getOrDefault(id, 0L)) return;
        Location destination = safeLocationFor(player);
        if (destination == null) { nextRecoveryAttemptAt.put(id, now + 5000L); return; }
        RecoveryAttempt request = new RecoveryAttempt(player, match, spectator, recovery.snapshotToken(id), destination, announce);
        matchTabs.remove(id);
        loadRecoveryDestination(request);
    }

    private void loadRecoveryDestination(RecoveryAttempt request) {
        UUID id = request.player.getUniqueId();
        recoveryAttempts.put(id, request);
        World world = request.destination.getWorld();
        int x = request.destination.getBlockX() >> 4, z = request.destination.getBlockZ() >> 4;
        if (world.isChunkLoaded(x, z)) finishRecovery(request);
        else {
            CompletableFuture<Chunk> loaded;
            try { loaded = world.getChunkAtAsync(x, z, true, true); }
            catch (RuntimeException error) { failRecovery(request, error); return; }
            loaded.whenComplete((chunk, error) -> {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!validRecovery(request)) return;
                    if (error != null || chunk == null) failRecovery(request, error);
                    else finishRecovery(request);
                });
            });
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (recoveryAttempts.get(id) == request && !request.clearing) failRecovery(request, null);
            }, 200L);
        }
    }

    private boolean validRecovery(RecoveryAttempt request) {
        Player player = request.player;
        UUID id = player.getUniqueId();
        Match current = byPlayer.get(id);
        boolean valid = recoveryAttempts.get(id) == request && player.isOnline() && !player.isDead()
            && Bukkit.getPlayer(id) == player && !pendingBattleEntries.contains(id) && !pendingSpectatorEntries.containsKey(id)
            && (current == null || current == request.match)
            && (request.spectator == null ? !spectators.containsKey(id) : spectators.get(id) == request.spectator)
            && recovery.snapshotToken(id) == request.snapshot;
        if (!valid) recoveryAttempts.remove(id, request);
        return valid;
    }

    private void finishRecovery(RecoveryAttempt request) {
        if (!validRecovery(request) || request.clearing) return;
        UUID id = request.player.getUniqueId();
        try {
            request.player.leaveVehicle(); request.player.eject();
            combatTags.clearCombat(request.player);
            boolean spectatorReturn = isSpectatorReturn(request.player);
            if (!returnToSafeLocation(request.player, request.destination, spectatorReturn)) {
                Location spawn = spectatorReturn ? safeRecoverySpawn() : null;
                if (spawn != null && !spawn.equals(request.destination)) {
                    loadRecoveryDestination(new RecoveryAttempt(request.player, request.match, request.spectator,
                        request.snapshot, spawn, request.announce));
                    return;
                }
                failRecovery(request, null); return;
            }
            restoringStates.add(id);
            try { recovery.restoreState(request.player); } finally { restoringStates.remove(id); }
            if (request.match != null) {
                request.match.states.remove(id); request.match.enteredParticipants.remove(id);
                request.match.returningParticipants.remove(id);
            }
            request.clearing = true;
            recovery.clearAsync(id).whenComplete((ignored, error) -> {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null) {
                        if (recoveryAttempts.get(id) == request) failRecovery(request, error);
                        else plugin.getLogger().warning("Could not complete disconnected player's recovery for " + id + ": " + rootMessage(error));
                        return;
                    }
                    // Disconnect removes the live attempt, but a durable completion
                    // must still detach that player's old match/session. Identity
                    // removals cannot clear a newer match or spectator session.
                    if (recoveryAttempts.remove(id, request)) nextRecoveryAttemptAt.remove(id);
                    if (request.spectator != null) spectators.remove(id, request.spectator);
                    if (request.match != null) {
                        request.match.states.remove(id); request.match.enteredParticipants.remove(id);
                        request.match.returningParticipants.remove(id);
                        // Personal recovery is complete even if the old arena is still in its loot/cleanup phase.
                        byPlayer.remove(id, request.match);
                        if (request.match.solo) {
                            UUID teamId = request.match.soloParticipantTeams.remove(id);
                            if (teamId != null) {
                                refreshOpenMenus(teamId);
                            }
                        }
                        Player online = Bukkit.getPlayer(id);
                        if (online != null) refreshSoloMenu(online);
                        releaseWhenRecovered(request.match);
                    }
                    if (request.spectator != null) releaseWhenRecovered(request.spectator.match);
                    if (request.announce && Bukkit.getPlayer(id) == request.player && request.player.isOnline()) messages.send(request.player,
                        request.spectator == null ? "battle.battle-end" : "battle.spectator-left");
                });
            });
        } catch (RuntimeException exception) { failRecovery(request, exception); }
    }

    private void failRecovery(RecoveryAttempt request, Throwable error) {
        UUID id = request.player.getUniqueId();
        if (!recoveryAttempts.remove(id, request)) return;
        nextRecoveryAttemptAt.put(id, System.currentTimeMillis() + 5000L);
        plugin.getLogger().warning("Could not return " + request.player.getName() + "; recovery retained for retry"
            + (error == null ? "." : ": " + rootMessage(error)));
    }

    private boolean restoreSynchronously(Player player) {
        UUID id = player.getUniqueId();
        boolean spectatorReturn = isSpectatorReturn(player);
        Location destination = safeLocationFor(player);
        if (player.isDead() || destination == null) return false;
        try {
            combatTags.clearCombat(player);
            if (!returnToSafeLocation(player, destination, spectatorReturn)) return false;
            restoringStates.add(id);
            try { recovery.restoreState(player); } finally { restoringStates.remove(id); }
            recovery.clearAsync(id).whenComplete((ignored, error) -> {
                if (error != null) plugin.getLogger().warning("Could not persist completed battle recovery for "
                    + id + "; record retained for retry: " + rootMessage(error));
            });
            return true;
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Could not restore " + player.getName() + "; recovery retained: " + rootMessage(exception));
            return false;
        }
    }

    private boolean returnToSafeLocation(Player player, Location destination, boolean spectatorReturn) {
        if (spectatorReturn) {
            Location current = player.getLocation();
            Location anchor = recovery.previousLocation(player.getUniqueId());
            if (anchor != null && validReturnLocation(current) && current.getWorld().equals(anchor.getWorld())
                && current.distanceSquared(anchor) == 0.0) return true;
        }
        return teleport(player, destination) && validReturnLocation(player.getLocation());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        if (teleports.contains(playerId) || event.getTo() == null) return;
        SpectatorSession spectator = spectators.get(playerId);
        if (spectator != null) {
            if (spectator.returning) { event.setCancelled(true); return; }
            if (!insideArenaPlayerBounds(spectator.match, event.getTo())) event.setCancelled(true);
            return;
        }
        Match match = byPlayer.get(playerId);
        Match destination = matchAt(event.getTo());
        if (destination != null && (destination != match || !isAuthorizedInArena(destination, playerId)) && !(match == null && serverAdmin(event.getPlayer()))) {
            event.setCancelled(true);
            return;
        }
        if (!isConfined(match, playerId)) {
            if (destination == null && !inBattleWorld(event.getTo())) lastSafeLocations.put(playerId, event.getTo().clone());
            return;
        }
        if (match.world == null || match.center == null) return;
        if (!match.world.equals(event.getTo().getWorld())) { event.setCancelled(true); return; }
        if (match.status == MatchStatus.PREPARING && match.combatStartedAt == 0) {
            Location from = event.getFrom();
            Location to = event.getTo();
            if (Double.compare(from.getX(), to.getX()) != 0
                    || Double.compare(from.getY(), to.getY()) != 0
                    || Double.compare(from.getZ(), to.getZ()) != 0) {
                Location stationary = from.clone();
                stationary.setYaw(to.getYaw());
                stationary.setPitch(to.getPitch());
                event.setTo(stationary);
                return;
            }
        }
        if (!insideArenaPlayerBounds(match, event.getTo())) event.setTo(clampToArenaPlayerBounds(match, event.getTo()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAcceptedBorderMove(PlayerMoveEvent event) {
        trackBorderExposure(event.getPlayer(), event.getTo());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAcceptedBorderTeleport(PlayerTeleportEvent event) {
        trackBorderExposure(event.getPlayer(), event.getTo());
    }

    private void trackBorderExposure(Player player, Location to) {
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null || match.status != MatchStatus.ACTIVE || !match.borderShrinking || to == null) return;
        UUID playerId = player.getUniqueId();
        if (isInsideShrinkingBorder(match, to)) {
            match.outsideSinceTick.remove(playerId);
            match.lastBorderDamageTick.remove(playerId);
            return;
        }
        match.outsideSinceTick.putIfAbsent(playerId, Integer.toUnsignedLong(Bukkit.getCurrentTick()));
    }

    private boolean isAuthorizedInArena(Match match, UUID playerId) {
        if (match == null || !match.participants.contains(playerId) || !match.enteredParticipants.contains(playerId)
            || !match.states.containsKey(playerId) || match.eliminated.contains(playerId) || match.returningParticipants.contains(playerId)) return false;
        if (match.status == MatchStatus.PREPARING || match.status == MatchStatus.ACTIVE || match.status == MatchStatus.RESTORING) return true;
        if (match.status != MatchStatus.LOOT || match.winner == null) return false;
        Team side = teamFor(match, playerId);
        return side != null && side.id().equals(match.winner.id());
    }

    private boolean isConfined(Match match, UUID playerId) {
        if (match == null || match.border == null || !isAuthorizedInArena(match, playerId)) return false;
        if (match.status == MatchStatus.PREPARING || match.status == MatchStatus.ACTIVE) return true;
        return match.status == MatchStatus.LOOT;
    }

    private void enforceArenaPositions() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.isDead()) continue;
            UUID id = player.getUniqueId();
            SpectatorSession spectator = spectators.get(id);
            if (spectator != null || pendingBattleEntries.contains(id) || pendingSpectatorEntries.containsKey(id)) continue;
            Match assigned = byPlayer.get(id);
            if (isConfined(assigned, id) && !insideArenaPlayerBounds(assigned, player.getLocation())) {
                player.leaveVehicle();
                if (teleport(player, assigned.center.clone())) applyBattleBorder(assigned, player);
                else plugin.getLogger().warning("Could not return " + player.getName() + " to their active arena.");
                continue;
            }
            WorldBorder expectedBorder = assigned == null ? null : assigned.border;
            if (isConfined(assigned, id) && player.getWorldBorder() != expectedBorder) applyBattleBorder(assigned, player);
            recoverIfNeeded(player);
            if (recoveryAttempts.containsKey(id) || assigned == null && serverAdmin(player)) continue;
            Match occupying = matchAt(player.getLocation());
            if (occupying != null && (occupying != assigned || !isAuthorizedInArena(occupying, id))) {
                moveIntruderOut(player);
            } else if (occupying == null && !isConfined(assigned, id)) {
                if (assigned == null && spectators.get(id) == null && player.getWorld().getName().equalsIgnoreCase(arenaWorldName())) {
                    moveIntruderOut(player); continue;
                }
                if (!inBattleWorld(player.getLocation())) lastSafeLocations.put(id, player.getLocation().clone());
            }
        }
    }

    private void moveIntruderOut(Player player) {
        if (!serverAdmin(player)) startRecovery(player, byPlayer.get(player.getUniqueId()), null, false);
    }

    private Location safeLocationFor(Player player) {
        Location durable = recovery.previousLocation(player.getUniqueId());
        if (validReturnLocation(durable)) return durable;
        Location remembered = lastSafeLocations.get(player.getUniqueId());
        if (validReturnLocation(remembered)) return remembered.clone();
        return safeRecoverySpawn();
    }

    private Location safeRecoverySpawn() {
        for (World world : Bukkit.getWorlds()) {
            if (world.getName().equalsIgnoreCase(arenaWorldName())) continue;
            Location spawn = world.getSpawnLocation();
            if (matchAt(spawn) == null) return spawn;
        }
        return null;
    }

    private boolean validReturnLocation(Location location) {
        return location != null && location.getWorld() != null && Bukkit.getWorld(location.getWorld().getUID()) != null
            && !inBattleWorld(location) && matchAt(location) == null;
    }

    private boolean mountCrossesArena(Entity mount, Location from, Location to) {
        for (Entity passenger : mount.getPassengers()) {
            if (passenger instanceof Player player) {
                UUID id = player.getUniqueId();
                Match assigned = byPlayer.get(id);
                Match destination = matchAt(to);
                if (destination != null && (destination != assigned || !isAuthorizedInArena(destination, id))) return true;
                if (isConfined(assigned, id) && !insideArenaPlayerBounds(assigned, to)) return true;
            }
            if (mountCrossesArena(passenger, from, to)) return true;
        }
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMount(EntityMountEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (spectators.containsKey(player.getUniqueId())) { event.setCancelled(true); return; }
        Match assigned = byPlayer.get(player.getUniqueId());
        if (isConfined(assigned, player.getUniqueId()) || matchAt(event.getMount().getLocation()) != null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityMove(EntityMoveEvent event) {
        if (mountCrossesArena(event.getEntity(), event.getFrom(), event.getTo())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent event) {
        if (event.getTo() != null && mountCrossesArena(event.getEntity(), event.getFrom(), event.getTo())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onVehicleMove(VehicleMoveEvent event) {
        Entity vehicle = event.getVehicle();
        if (rewindingVehicles.contains(vehicle.getUniqueId()) || !mountCrossesArena(vehicle, event.getFrom(), event.getTo())) return;
        rewindingVehicles.add(vehicle.getUniqueId());
        try {
            vehicle.setVelocity(new Vector());
            if (!vehicle.teleport(event.getFrom())) {
                for (Entity passenger : vehicle.getPassengers()) if (passenger instanceof Player player) {
                    player.leaveVehicle();
                    teleport(player, event.getFrom());
                }
            }
        } finally { rewindingVehicles.remove(vehicle.getUniqueId()); }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        if (teleports.contains(playerId)) return;
        SpectatorSession spectator = spectators.get(playerId);
        if (spectator != null) {
            if (spectator.returning || !insideArenaPlayerBounds(spectator.match, event.getTo())) event.setCancelled(true);
            return;
        }
        Match match = byPlayer.get(playerId);
        Location to = event.getTo();
        Match destination = to == null ? null : matchAt(to);
        if (destination != null && (destination != match || !isAuthorizedInArena(destination, playerId)) && !(match == null && serverAdmin(event.getPlayer()))) {
            event.setCancelled(true);
            return;
        }
        if (!isConfined(match, playerId)) {
            if (to != null && destination == null && !inBattleWorld(to)) lastSafeLocations.put(playerId, to.clone());
            if (inBattleWorld(to) && !serverAdmin(event.getPlayer()) && !isAuthorizedInArena(match, playerId)) {
                event.setCancelled(true);
                Bukkit.getScheduler().runTask(plugin, () -> recoverIfNeeded(event.getPlayer()));
            }
            return;
        }
        if (to == null || !match.world.equals(to.getWorld())) {
            event.setCancelled(true);
            messages.send(event.getPlayer(), "battle.arena-confined");
            return;
        }
        if (!insideArenaPlayerBounds(match, to)) {
            if (event.getCause() == TeleportCause.ENDER_PEARL) {
                to = clampToArenaPlayerBounds(match, to);
                event.setTo(to);
            } else {
                event.setCancelled(true);
                messages.send(event.getPlayer(), "battle.arena-confined");
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        UUID attackerId = combatOwner(event.getDamager());
        if (attackerId == null) attackerId = combatOwner(event.getDamageSource().getCausingEntity());
        Player attackerPlayer = attackerId == null ? null : Bukkit.getPlayer(attackerId);
        if (event.getEntity() instanceof Player victimPlayer && spectators.containsKey(victimPlayer.getUniqueId())
            || attackerId != null && spectators.containsKey(attackerId)) { event.setCancelled(true); return; }
        if (!(event.getEntity() instanceof Player victim)) return;
        Match match = byPlayer.get(victim.getUniqueId());
        Player attacker = attackerPlayer;
        if (blocksFriendlyFire(victim, attackerId)) {
            event.setCancelled(true);
            return;
        }
        if (match == null) {
            Match attackerMatch = attacker == null ? null : byPlayer.get(attacker.getUniqueId());
            if (attackerMatch != null && (attackerMatch.status == MatchStatus.PREPARING || isInBattleArea(attackerMatch, attacker) && attackerMatch.status == MatchStatus.ACTIVE && !attackerMatch.eliminated.contains(attacker.getUniqueId()) || isProtectedWinner(attackerMatch, attacker))) event.setCancelled(true);
            return;
        }
        if (match.status == MatchStatus.ACTIVE && !isInBattleArea(match, victim)) {
            Match attackerMatch = attacker == null ? null : byPlayer.get(attacker.getUniqueId());
            if (attackerMatch != null && attackerMatch.status == MatchStatus.ACTIVE && isInBattleArea(attackerMatch, attacker)) event.setCancelled(true);
            return;
        }
        if (match.status != MatchStatus.ACTIVE) {
            if (isProtectedWinner(match, victim)) event.setCancelled(true);
            return;
        }
        if (attacker == null) return;
        if (byPlayer.get(attacker.getUniqueId()) != match || match.eliminated.contains(attacker.getUniqueId()) || !isInBattleArea(match, attacker)) { event.setCancelled(true); return; }
        Team victimTeam = teamFor(match, victim.getUniqueId()), attackerTeam = teamFor(match, attacker.getUniqueId());
        if (victimTeam != null && attackerTeam != null && victimTeam.id().equals(attackerTeam.id()) && !victimTeam.friendlyFire()) event.setCancelled(true);
    }

    /** Resolve ownership without requiring the owner of a pet/cloud to be online. */
    public UUID combatOwner(Entity source) {
        for (int depth = 0; source != null && depth < 4; depth++) {
            if (source instanceof Player player) return player.getUniqueId();
            if (source instanceof org.bukkit.entity.Tameable pet)
                return pet.getOwner() == null ? null : pet.getOwner().getUniqueId();
            if (source instanceof org.bukkit.entity.AreaEffectCloud cloud) return cloud.getOwnerUniqueId();
            if (source instanceof org.bukkit.entity.Projectile projectile) {
                source = projectile.getShooter() instanceof Entity shooter ? shooter : null;
            } else if (source instanceof org.bukkit.entity.TNTPrimed tnt) {
                source = tnt.getSource();
            } else return null;
        }
        return null;
    }

    private boolean blocksFriendlyFire(Player victim, UUID attackerId) {
        if (attackerId == null || attackerId.equals(victim.getUniqueId())) return false;
        Team victimTeam = teams.byPlayer(victim.getUniqueId()), attackerTeam = teams.byPlayer(attackerId);
        Match match = byPlayer.get(victim.getUniqueId());
        Player attacker = Bukkit.getPlayer(attackerId);
        boolean opponents = attacker != null && areActiveMatchOpponents(match, victim, attacker);
        boolean allied = teams.alliances().areAllied(victimTeam, attackerTeam);
        boolean protectedTeammate = victimTeam != null && attackerTeam != null
            && victimTeam.id().equals(attackerTeam.id()) && !victimTeam.friendlyFire();
        boolean regionExemption = (allied || protectedTeammate) && friendlyFireRegions.allows(victim, attacker);
        if (allied && !regionExemption) {
            // Outside opted-in regions, only an accepted practice battle enables ally damage.
            return !(opponents && !match.ranked && (!match.solo || match.friendlyDuel));
        }
        if (protectedTeammate && !opponents && !regionExemption) return true;
        // Match sides also cover temporary rosters that do not share a permanent team.
        if (attacker != null && match != null && match.status == MatchStatus.ACTIVE
            && byPlayer.get(attackerId) == match && isInBattleArea(match, victim) && isInBattleArea(match, attacker)) {
            Team victimSide = teamFor(match, victim.getUniqueId()), attackerSide = teamFor(match, attackerId);
            return victimSide != null && attackerSide != null && victimSide.id().equals(attackerSide.id())
                && !victimSide.friendlyFire();
        }
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFriendlyCombust(org.bukkit.event.entity.EntityCombustByEntityEvent event) {
        if (event.getEntity() instanceof Player victim && blocksFriendlyFire(victim, combatOwner(event.getCombuster())))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFriendlyPotionSplash(org.bukkit.event.entity.PotionSplashEvent event) {
        UUID attackerId = combatOwner(event.getEntity());
        if (attackerId == null || !hasHarmfulEffects(event.getEntity().getEffects())) return;
        for (org.bukkit.entity.LivingEntity affected : event.getAffectedEntities()) {
            if (affected instanceof Player victim && blocksFriendlyFire(victim, attackerId)) event.setIntensity(victim, 0);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFriendlyCloudApply(org.bukkit.event.entity.AreaEffectCloudApplyEvent event) {
        UUID attackerId = combatOwner(event.getEntity());
        if (attackerId == null) return;
        org.bukkit.potion.PotionType base = event.getEntity().getBasePotionType();
        if (!hasHarmfulEffects(event.getEntity().getCustomEffects())
            && (base == null || !hasHarmfulEffects(base.getPotionEffects()))) return;
        event.getAffectedEntities().removeIf(affected -> affected instanceof Player victim && blocksFriendlyFire(victim, attackerId));
    }

    private boolean hasHarmfulEffects(Collection<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            if (effect.getType().getEffectCategory() == org.bukkit.potion.PotionEffectType.Category.HARMFUL) return true;
        }
        return false;
    }

    private boolean areActiveMatchOpponents(Match match, Player victim, Player attacker) {
        if (match == null || match.status != MatchStatus.ACTIVE || byPlayer.get(attacker.getUniqueId()) != match
            || match.eliminated.contains(victim.getUniqueId()) || match.eliminated.contains(attacker.getUniqueId())
            || !isInBattleArea(match, victim) || !isInBattleArea(match, attacker)) return false;
        Team victimSide = teamFor(match, victim.getUniqueId()), attackerSide = teamFor(match, attacker.getUniqueId());
        return victimSide != null && attackerSide != null && !victimSide.id().equals(attackerSide.id());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (spectators.containsKey(event.getPlayer().getUniqueId())) { event.setCancelled(true); return; }
        Match playerMatch = byPlayer.get(event.getPlayer().getUniqueId());
        Match arena = matchAt(event.getBlock().getLocation());
        if (arena != null && (arena != playerMatch || !arena.participants.contains(event.getPlayer().getUniqueId()))) { event.setCancelled(true); return; }
        Match match = playerMatch;
        if (match == null || !event.getBlock().getWorld().equals(match.world) || match.status != MatchStatus.ACTIVE && match.status != MatchStatus.LOOT) return;
        if (!insideArena(match, event.getBlock().getLocation())) { event.setCancelled(true); return; }
        if (!rememberBlock(match, event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (spectators.containsKey(event.getPlayer().getUniqueId())) { event.setCancelled(true); return; }
        if (matchBlocksRestricted(event.getPlayer()) && (disabledMatchBlocks.contains(event.getBlockPlaced().getType())
                || event instanceof org.bukkit.event.block.BlockMultiPlaceEvent multi
                    && multi.getReplacedBlockStates().stream().anyMatch(block -> disabledMatchBlocks.contains(block.getBlock().getType())))) {
            event.setCancelled(true); return;
        }
        Match playerMatch = byPlayer.get(event.getPlayer().getUniqueId());
        Match arena = matchAt(event.getBlock().getLocation());
        if (arena != null && (arena != playerMatch || !arena.participants.contains(event.getPlayer().getUniqueId()))) { event.setCancelled(true); return; }
        Match match = playerMatch;
        if (match == null || !event.getBlock().getWorld().equals(match.world) || match.status != MatchStatus.ACTIVE && match.status != MatchStatus.LOOT) return;
        if (!insideArena(match, event.getBlock().getLocation())) { event.setCancelled(true); return; }
        if (!rememberBlock(match, event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockFlow(BlockFromToEvent event) {
        Match from = matchAt(event.getBlock().getLocation());
        Match to = matchAt(event.getToBlock().getLocation());
        if (from == null && to == null) return;
        if (from == null || from != to || !canChangeArena(from, event.getToBlock().getLocation())) { event.setCancelled(true); return; }
        if (!rememberBlock(from, event.getToBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPhysics(BlockPhysicsEvent event) {
        Match match = matchAtBlock(event.getBlock());
        if (match != null && !trackWorldChange(match, event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent event) {
        Match source = matchAt(event.getSource().getLocation());
        Match destination = matchAt(event.getBlock().getLocation());
        if (source == null && destination == null) return;
        if (source == null || source != destination || !trackWorldChange(source, event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent event) { trackSingleWorldChange(event, event.getBlock()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockGrow(BlockGrowEvent event) { trackSingleWorldChange(event, event.getBlock()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) { trackSingleWorldChange(event, event.getBlock()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) { trackSingleWorldChange(event, event.getBlock()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) { trackSingleWorldChange(event, event.getBlock()); }

    private void trackSingleWorldChange(Cancellable event, Block block) {
        Match match = matchAt(block.getLocation());
        if (match != null && !trackWorldChange(match, block)) event.setCancelled(true);
    }

    private boolean trackWorldChange(Match match, Block block) {
        return canChangeArena(match, block.getLocation()) && rememberBlock(match, block);
    }

    private boolean canChangeArena(Match match, Location location) {
        return (match.status == MatchStatus.ACTIVE || match.status == MatchStatus.LOOT) && insideArena(match, location);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) { trackPiston(event, event.getBlocks(), false); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) { trackPiston(event, event.getBlocks(), true); }

    private void trackPiston(BlockPistonEvent event, List<Block> blocks, boolean retract) {
        Match match = matchAt(event.getBlock().getLocation());
        if (match == null) {
            for (Block moved : blocks) {
                match = matchAt(moved.getLocation());
                if (match != null) break;
                Block destination = moved.getRelative(retract ? event.getDirection().getOppositeFace() : event.getDirection());
                match = matchAt(destination.getLocation());
                if (match != null) break;
            }
        }
        if (match == null) return;
        if (matchAt(event.getBlock().getLocation()) != match || !canChangeArena(match, event.getBlock().getLocation()) || !rememberBlock(match, event.getBlock())) { event.setCancelled(true); return; }
        for (Block moved : blocks) {
            Block destination = moved.getRelative(retract ? event.getDirection().getOppositeFace() : event.getDirection());
            if (!canChangeArena(match, moved.getLocation()) || !canChangeArena(match, destination.getLocation())
                || !rememberBlock(match, moved) || !rememberBlock(match, destination)) { event.setCancelled(true); return; }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplosion(BlockExplodeEvent event) {
        Match origin = matchAt(event.getBlock().getLocation());
        Iterator<Block> iterator = event.blockList().iterator();
        while (iterator.hasNext()) {
            Block block = iterator.next(); Match affected = matchAt(block.getLocation());
            if (affected == null) { if (origin != null) iterator.remove(); continue; }
            if (origin != affected || !canChangeArena(affected, block.getLocation()) || !rememberBlock(affected, block)) iterator.remove();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplosion(EntityExplodeEvent event) {
        Match origin = matchAt(event.getLocation());
        Iterator<Block> iterator = event.blockList().iterator();
        while (iterator.hasNext()) {
            Block block = iterator.next(); Match affected = matchAt(block.getLocation());
            if (affected == null) { if (origin != null) iterator.remove(); continue; }
            if (origin != affected || !canChangeArena(affected, block.getLocation()) || !rememberBlock(affected, block)) iterator.remove();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(org.bukkit.event.entity.EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (spectators.containsKey(player.getUniqueId())) { event.setCancelled(true); return; }
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null) {
            if (matchAt(player.getLocation()) != null) event.setCancelled(true);
            return;
        }
        if (!player.getWorld().equals(match.world) || !insideArena(match, player.getLocation())) return;
        if (match.status != MatchStatus.LOOT) { if (!match.participants.contains(player.getUniqueId())) event.setCancelled(true); return; }
        Team side = teamFor(match, player.getUniqueId());
        if (match.winner == null || side == null || !side.id().equals(match.winner.id())) event.setCancelled(true);
    }

    private Match matchAt(Location location) {
        if (location == null || activeMatches.isEmpty()) return null;
        return matchAtCoordinates(location.getWorld(), location.getX(), location.getZ());
    }

    private Match matchAtBlock(Block block) {
        if (activeMatches.isEmpty()) return null;
        return matchAtCoordinates(block.getWorld(), block.getX(), block.getZ());
    }

    private Match matchAtCoordinates(World world, double x, double z) {
        if (world == null) return null;
        // Event lookups run on the server thread and do not mutate the match set.
        for (Match match : activeMatches) {
            if (match.finished || match.world == null || !world.equals(match.world) || match.center == null) continue;
            double half = match.arenaSize / 2.0;
            if (Math.abs(x - match.center.getX()) <= half && Math.abs(z - match.center.getZ()) <= half) return match;
        }
        return null;
    }

    private boolean insideArena(Match match, Location location) {
        if (match == null || match.center == null || location == null || location.getWorld() == null || !location.getWorld().equals(match.world)) return false;
        double half = match.arenaSize / 2.0;
        return Math.abs(location.getX() - match.center.getX()) <= half && Math.abs(location.getZ() - match.center.getZ()) <= half;
    }

    private boolean insideArenaPlayerBounds(Match match, Location location) {
        if (!insideArena(match, location)) return false;
        double half = match.arenaSize / 2.0;
        double margin = Math.min(0.3, Math.max(0.01, half * 0.5));
        double maxOffset = Math.max(0.0, half - margin);
        return Math.abs(location.getX() - match.center.getX()) <= maxOffset
            && Math.abs(location.getZ() - match.center.getZ()) <= maxOffset;
    }

    private Location clampToArenaPlayerBounds(Match match, Location location) {
        Location clamped = location.clone();
        double half = match.arenaSize / 2.0;
        double margin = Math.min(0.3, Math.max(0.01, half * 0.5));
        double maxOffset = Math.max(0.0, half - margin);
        clamped.setX(Math.max(match.center.getX() - maxOffset, Math.min(match.center.getX() + maxOffset, clamped.getX())));
        clamped.setZ(Math.max(match.center.getZ() - maxOffset, Math.min(match.center.getZ() + maxOffset, clamped.getZ())));
        return clamped;
    }

    private boolean isProtectedWinner(Match match, Player player) {
        if (match.status != MatchStatus.LOOT || match.winner == null || match.world == null || !player.getWorld().equals(match.world) || !insideArena(match, player.getLocation())) return false;
        Team side = teamFor(match, player.getUniqueId());
        return side != null && side.id().equals(match.winner.id()) && !match.eliminated.contains(player.getUniqueId());
    }

    private boolean isInBattleArea(Match match, Player player) {
        return match.world != null && player.getWorld().equals(match.world) && insideArena(match, player.getLocation());
    }

    private boolean rememberBlock(Match match, Block block) {
        // The durable clean template covers all block data; no per-event BlockState allocations.
        return match.cellLease != null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamageDuringPreparationOrLoot(org.bukkit.event.entity.EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (spectators.containsKey(player.getUniqueId())) { event.setCancelled(true); return; }
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null) return;
        Double borderDamage = match.applyingBorderDamage.get(player.getUniqueId());
        if (borderDamage != null && event.getDamageSource().getDamageType().equals(org.bukkit.damage.DamageType.OUTSIDE_BORDER)
                && !stopping && byPlayer.get(player.getUniqueId()) == match
                && match.status == MatchStatus.ACTIVE && !match.finished && match.borderShrinking
                && !match.eliminated.contains(player.getUniqueId()) && player.getWorld().equals(match.world)
                && !isInsideShrinkingBorder(match, player.getLocation())) {
            // Arena outside-border pulses are mandatory; only our synchronous
            // generated pulse may override external region protection. Ordinary damage is unaffected.
            event.setCancelled(false);
            event.setDamage(borderDamage);
            return;
        }
        if (match.status == MatchStatus.PREPARING) { event.setCancelled(true); return; }
        if ((match.status == MatchStatus.LOOT || match.status == MatchStatus.RESTORING) && isProtectedWinner(match, player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        Inventory top = event.getView().getTopInventory();
        if (spectators.containsKey(player.getUniqueId())) { event.setCancelled(true); return; }
        if (!(top.getHolder() instanceof BattleMenu) && !(top.getHolder() instanceof ForfeitMenu)) return;
        event.setCancelled(true);
        if (!event.isLeftClick() && !event.isRightClick()) return;
        // Opening/closing inventories from inside InventoryClickEvent is unsafe on Paper.
        // The original menu and player connection must still own this deferred action.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!stopping && player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player
                && player.getOpenInventory().getTopInventory() == top) handleInventoryClick(event);
        });
    }

    private void handleInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && spectators.containsKey(player.getUniqueId())) {
            event.setCancelled(true);
            return;
        }
        Inventory top = event.getView().getTopInventory();
        if (top.getHolder() instanceof ForfeitMenu menu) {
            event.setCancelled(true);
            if (!(event.getWhoClicked() instanceof Player player) || !menu.playerId.equals(player.getUniqueId())) return;
            int slot = event.getRawSlot();
            if (slot == 11 || slot == 15) {
                player.closeInventory();
                if (slot == 11) Bukkit.getScheduler().runTask(plugin, () -> confirmForfeit(player, menu.matchId));
            }
            return;
        }
        if (!(top.getHolder() instanceof BattleMenu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= top.getSize()) return;
        if (menu.type == MenuType.SOLO) {
            if (slot == 13) {
                if (soloStatus(player.getUniqueId()) == MatchStatus.IDLE) queueSolo(player);
                else if (soloStatus(player.getUniqueId()) == MatchStatus.QUEUED) cancelSoloQueue(player);
            } else if (slot == 15) openSoloHistory(player, 0);
            return;
        }
        if (menu.type == MenuType.SOLO_HISTORY) {
            if (slot == 45 && menu.page > 0) openSoloHistory(player, menu.page - 1);
            else if (slot == 53 && top.getItem(53) != null && menu.hasNext) openSoloHistory(player, menu.page + 1);
            else if (slot == 49) openSoloMain(player);
            return;
        }
        Team team = teams.byId(menu.teamId);
        if (team == null) return;
        switch (menu.type) {
            case MAIN -> {
                if (slot == 48 && menu.page > 0) openMain(player, team, menu.page - 1);
                else if (slot == 50 && menu.hasNext) openMain(player, team, menu.page + 1);
                else if (slot == 49) {
                    if (resumeRosterSelection(player, team)) return;
                    if (status(team) == MatchStatus.IDLE) queue(team, player);
                    else if (status(team) == MatchStatus.QUEUED) cancelQueue(team, player);
                } else if (slot == 45) openHistory(player, team, 0);
                else if (slot == 53) player.performCommand("team");
                else {
                    UUID requestId = menu.slotIds.get(slot);
                    if (requestId != null) {
                        PracticeRequest request = requestById(team, requestId);
                        if (request == null) { messages.send(player, "battle.no-request"); refreshOpenMenus(team.id()); }
                        else if (event.isRightClick()) { Team opponent = teams.byId(request.sourceTeam); if (opponent != null) openRosterView(player, opponent); }
                        else if (event.isLeftClick() && team.hasPermission(player.getUniqueId())) openRequestConfirmation(player, team, request);
                        else if (!team.hasPermission(player.getUniqueId())) messages.send(player, "team.manager-required");
                    }
                }
            }
            case CONFIRM -> {
                if (slot == 26) { openMain(player, team, 0); return; }
                if (!team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
                PracticeRequest request = requestById(team, menu.requestId);
                if (request == null) { messages.send(player, "battle.no-request"); openMain(player, team, 0); return; }
                if (slot == 11) declineRequest(player, team, request);
                else if (slot == 15) acceptRequest(player, team, request);
            }
            case ROSTER_DRAFT -> {
                RosterDraft draft = rosterDrafts.get(team.id());
                if (draft == null || !draft.id.equals(menu.matchId) || !team.hasPermission(player.getUniqueId())
                    || !draft.initiator.equals(player.getUniqueId())) return;
                if (slot == 45) {
                    rosterDrafts.remove(team.id(), draft);
                    player.closeInventory();
                    messages.send(player, "battle.roster-draft-cancelled");
                    return;
                }
                if (slot == 49) { confirmRosterDraft(player, menu, draft); return; }
                UUID candidate = menu.slotIds.get(slot);
                if (candidate != null && draft.candidates.contains(candidate)) {
                    AccountService.AccountDecision eligibility = accountDecision(candidate);
                    if (eligibility != AccountService.AccountDecision.ALLOWED) {
                        sendAccountDecision(player, eligibility);
                        if (eligibility == AccountService.AccountDecision.UNKNOWN && accounts != null) accounts.getOrRefresh(candidate).exceptionally(error -> null);
                        return;
                    }
                    if (accountUpdateLeaseActive(candidate)) { messages.send(player, "account.change-in-progress"); return; }
                    if (!draft.activeRoster.remove(candidate)) draft.activeRoster.add(candidate);
                    renderRosterDraft(player, team, draft);
                }
            }
            case ROSTER_SELECT -> {
                Match match = matchesById(menu.matchId);
                if (match == null || !team.hasPermission(player.getUniqueId())) return;
                if (slot == 45) {
                    if (!match.rosterRequired.containsKey(team.id())) { player.closeInventory(); return; }
                    abort(match, canAbandonUnbalancedRankedMatch(match, team)
                        ? messages.raw("battle.roster-abandoned-reason")
                        : "Roster selection was canceled.");
                    player.closeInventory();
                    return;
                }
                if (slot == 49) { confirmRoster(player, menu); return; }
                UUID candidate = menu.slotIds.get(slot);
                if (candidate != null) {
                    if (!team.members().containsKey(candidate) || teams.membershipChangePending(candidate)) {
                        messages.send(player, "battle.roster-player-offline");
                        openRosterSelection(player, match, team);
                        return;
                    }
                    AccountService.AccountDecision eligibility = accountDecision(candidate);
                    if (eligibility != AccountService.AccountDecision.ALLOWED) {
                        sendAccountDecision(player, eligibility);
                        if (eligibility == AccountService.AccountDecision.UNKNOWN && accounts != null) accounts.getOrRefresh(candidate).exceptionally(error -> null);
                        return;
                    }
                    if (accountUpdateLeaseActive(candidate)) { messages.send(player, "account.change-in-progress"); return; }
                    LinkedHashSet<UUID> selection = match.selections.get(team.id());
                    if (selection.contains(candidate)) selection.remove(candidate);
                    else if (selection.size() < match.battleSize) selection.add(candidate);
                    openRosterSelection(player, match, team);
                }
            }
            case HISTORY -> {
                if (slot == 45 && menu.page > 0) openHistory(player, team, menu.page - 1);
                else if (slot == 53 && top.getItem(53) != null && menu.hasNext) openHistory(player, team, menu.page + 1);
                else if (slot == 49) openMain(player, team, 0);
            }
            case ROSTER_VIEW -> {
                Team opponent = teams.byId(menu.requestId);
                if (slot == 53) openMain(player, team, 0);
                else if (opponent != null && slot == 48 && menu.page > 0) openRosterView(player, opponent, menu.page-1);
                else if (opponent != null && slot == 50 && menu.hasNext) openRosterView(player, opponent, menu.page+1);
            }
        }
    }

    private boolean viewingRoster(Player player, MenuType type, UUID id) {
        return player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player
            && player.getOpenInventory().getTopInventory().getHolder() instanceof BattleMenu menu
            && menu.type == type && id.equals(menu.matchId);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRosterDraftClose(InventoryCloseEvent event) {
        if (!plugin.isEnabled() || !(event.getPlayer() instanceof Player player)
            || !(event.getInventory().getHolder() instanceof BattleMenu menu) || menu.type != MenuType.ROSTER_DRAFT) return;
        RosterDraft draft = rosterDrafts.get(menu.teamId);
        if (draft == null || !draft.id.equals(menu.matchId) || !draft.initiator.equals(player.getUniqueId())) return;
        // Rendering a changed selection replaces the inventory with the same draft.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!viewingRoster(player, MenuType.ROSTER_DRAFT, draft.id)) rosterDrafts.remove(draft.teamId, draft);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        if (matchBlocksRestricted(player) && (disabledMatchBlocks.contains(Material.ENDER_CHEST)
                && event.getInventory().getType() == org.bukkit.event.inventory.InventoryType.ENDER_CHEST
                || disabledInventoryHolder(event.getInventory().getHolder()))) {
            event.setCancelled(true); return;
        }
        if (spectators.containsKey(player.getUniqueId())
            || TeamService.isSharedStorage(event.getInventory()) && !canUseTeamStorage(player.getUniqueId())) event.setCancelled(true);
    }

    private boolean disabledInventoryHolder(InventoryHolder holder) {
        if (holder instanceof org.bukkit.block.BlockState block) return !deathBarrels.isDeathBarrel(block) && disabledMatchBlocks.contains(block.getType());
        if (holder instanceof org.bukkit.block.DoubleChest chest)
            return disabledInventoryHolder(chest.getLeftSide()) || disabledInventoryHolder(chest.getRightSide());
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDisabledMatchBlockInteract(PlayerInteractEvent event) {
        if (event.getClickedBlock() != null && event.getAction() == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
                && disabledMatchBlocks.contains(event.getClickedBlock().getType()) && matchBlocksRestricted(event.getPlayer())
                && !deathBarrels.isDeathBarrel(event.getClickedBlock().getState())) {
            // Preserve item use where possible; only the disabled block's interaction is denied.
            event.setUseInteractedBlock(Event.Result.DENY);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectatorGameMode(PlayerGameModeChangeEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if ((spectators.containsKey(id) || recoveryAttempts.containsKey(id)) && !restoringStates.contains(id)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectatorInteract(PlayerInteractEvent event) {
        if (spectators.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectatorDrop(PlayerDropItemEvent event) {
        if (spectators.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectatorEntityInteract(PlayerInteractEntityEvent event) {
        if (spectators.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectatorSwap(PlayerSwapHandItemsEvent event) {
        if (spectators.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onStartSpectating(PlayerStartSpectatingEntityEvent event) {
        if (spectators.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (spectators.containsKey(event.getWhoClicked().getUniqueId())) { event.setCancelled(true); return; }
        if (event.getView().getTopInventory().getHolder() instanceof BattleMenu
            || event.getView().getTopInventory().getHolder() instanceof ForfeitMenu) {
            if (event.getRawSlots().stream().anyMatch(slot -> slot < event.getView().getTopInventory().getSize())) event.setCancelled(true);
        }
    }

    private void acceptRequest(Player player, Team receiving, PracticeRequest request) {
        Team opponent = teams.byId(request.sourceTeam);
        if (opponent == null || request.expiresAt <= System.currentTimeMillis() || status(receiving) != MatchStatus.IDLE || status(opponent) != MatchStatus.IDLE) {
            messages.send(player, "battle.opponent-invalid"); return;
        }
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (request.roster.size() < minimum || !rosterOnlineAndValid(opponent, request.roster)
            || onlineMembers(receiving).size() < request.roster.size()) { messages.send(player, "battle.opponent-invalid"); return; }
        openRosterDraft(player, receiving, DraftPurpose.ACCEPT_PRACTICE, onlineMembers(receiving), request.roster.size(), opponent.id(), request.id);
    }

    private void declineRequest(Player player, Team receiving, PracticeRequest request) {
        removeRequest(receiving, request);
        player.closeInventory();
        Team opponent = teams.byId(request.sourceTeam);
        if (opponent != null) notifyLeaders(opponent, "battle.request-declined", Map.of("team", receiving.name()));
        openMain(player, receiving, 0);
    }

    private void removeRequest(Team target, PracticeRequest request) {
        LinkedHashMap<UUID, PracticeRequest> requests = incomingRequests.get(target.id());
        if (requests != null) { requests.remove(request.id); if (requests.isEmpty()) incomingRequests.remove(target.id()); }
        refreshOpenMenus(target.id());
    }

    private PracticeRequest requestById(Team target, UUID id) {
        Map<UUID, PracticeRequest> requests = incomingRequests.get(target.id());
        return requests == null ? null : requests.get(id);
    }

    private Match matchesById(UUID id) {
        if (id == null) return null;
        for (Match match : new HashSet<>(activeMatches)) if (match.id.equals(id)) return match;
        return null;
    }

    private List<PracticeRequest> requestList(Team team) {
        return new ArrayList<>(incomingRequests.getOrDefault(team.id(), new LinkedHashMap<>()).values());
    }

    private void refreshOpenMenus(UUID teamId) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            Inventory top = viewer.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof BattleMenu menu && Objects.equals(menu.teamId, teamId) && menu.type == MenuType.MAIN) renderMain(top, menu, viewer);
        }
    }

    private void refreshAllBattleMenus() {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            Inventory top = viewer.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof BattleMenu menu) {
                if (menu.type == MenuType.MAIN) renderMain(top, menu, viewer);
                else if (menu.type == MenuType.SOLO) renderSolo(top, viewer);
            }
        }
    }

    private void fillBorder(Inventory inventory, Material material, String title) {
        ItemStack pane = item(material, title, List.of());
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            int row = slot / 9, col = slot % 9;
            boolean outer = row == 0 || row == inventory.getSize() / 9 - 1 || col == 0 || col == 8;
            if (!outer) continue;
            if (inventory.getSize() == 54 && row == 5 && (slot == 45 || slot == 47 || slot == 49 || slot == 53)) continue;
            inventory.setItem(slot, pane.clone());
        }
    }

    private void notifyLeaders(Team team, String key, Map<String, ?> replacements) {
        for (UUID member : team.members().keySet()) {
            if (!team.hasPermission(member)) continue;
            Player player = Bukkit.getPlayer(member);
            if (player != null) messages.send(player, key, replacements);
        }
    }

    private Player onlineManager(Team team) {
        for (UUID member : team.members().keySet()) {
            Player player = Bukkit.getPlayer(member);
            if (player != null && player.isOnline() && team.hasPermission(member)) return player;
        }
        return null;
    }

    private List<Player> onlineMembers(Team team) {
        List<Player> online = new ArrayList<>();
        for (UUID member : team.members().keySet()) { Player player = Bukkit.getPlayer(member); if (player != null && availableForBattleEntry(player)) online.add(player); }
        online.sort(Comparator.comparingInt(p -> team.role(p.getUniqueId()).ordinal()));
        return online;
    }

    private void closeSharedStorage(Player player) {
        if (TeamService.isSharedStorage(player.getOpenInventory().getTopInventory())) player.closeInventory();
    }

    private String rankingText(Team team) {
        if (!competitiveTeamEnabled()) return "&8Disabled";
        return coloredRank(teams.ranked().indexOf(team) + 1);
    }

    private static String coloredRank(int rank) {
        if (rank <= 0) return "&8Unranked";
        String color = switch (rank) {
            case 1 -> "&x&F&F&D&7&0&0";
            case 2 -> "&x&C&0&C&0&C&0";
            case 3 -> "&x&C&D&7&F&3&2";
            default -> "&f";
        };
        return color + "#" + rank;
    }

    private String pointsText(Team team) { return competitiveTeamEnabled() ? "&b" + team.points() : "&8Disabled"; }
    private String playerName(UUID id) { String name = Bukkit.getOfflinePlayer(id).getName(); return name == null ? id.toString().substring(0, 8) : name; }
    private Team opponent(Match match, Team self) { return self != null && self.id().equals(match.teamA.id()) ? match.teamB : match.teamA; }
    private static String color(String text) { return Messages.color(text); }
    private static String formatDuration(int seconds) { return String.format(Locale.ROOT, "%02d:%02d", Math.max(0, seconds) / 60, Math.max(0, seconds) % 60); }

    private static ItemStack item(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(name); meta.setLore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        item.setItemMeta(meta);
        return item;
    }

    private static ItemStack teamBanner(Team team, String name, List<String> lore) {
        ItemStack banner = team.banner();
        var meta = banner.getItemMeta(); meta.setDisplayName(name); meta.setLore(lore);
        banner.setItemMeta(meta); return banner;
    }

    private static void styleTeamMenu(Inventory inventory) {
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            ItemStack icon = inventory.getItem(slot);
            if (icon != null) inventory.setItem(slot, cerberooz.cerberooz.strafeSMPCore.team.TeamMenus.style(icon));
        }
    }

    private static ItemStack head(UUID owner, String name, List<String> lore) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        // Do not resolve UUID-only OfflinePlayer profiles here: Paper may issue
        // an authlib session lookup for every head rendered. Reuse the already
        // loaded profile for online players and leave offline heads generic.
        Player online = Bukkit.getPlayer(owner);
        if (online != null) {
            var profile = online.getPlayerProfile();
            if (profile.getTextures().getSkin() != null) meta.setPlayerProfile(profile);
        }
        meta.setDisplayName(name); meta.setLore(lore);
        item.setItemMeta(meta);
        return item;
    }

    public enum MatchStatus { IDLE, QUEUED, PLAYER_BUSY, PREPARING, ACTIVE, LOOT, RESTORING }
    private enum MenuType { MAIN, CONFIRM, ROSTER_VIEW, ROSTER_DRAFT, ROSTER_SELECT, HISTORY, SOLO, SOLO_HISTORY }
    private enum DraftPurpose { RANKED_QUEUE, PRACTICE_REQUEST, ACCEPT_PRACTICE }

    private final class BattleMenu implements InventoryHolder {
        private final MenuType type;
        private final UUID teamId;
        private final int page;
        private final UUID requestId;
        private final UUID matchId;
        private final int required;
        private boolean hasNext;
        private final Map<Integer, UUID> slotIds = new HashMap<>();
        private BattleMenu(MenuType type, UUID teamId, int page) { this(type, teamId, page, null, null, 0); }
        private BattleMenu(MenuType type, UUID teamId, int page, UUID requestId) { this(type, teamId, page, requestId, null, 0); }
        private BattleMenu(MenuType type, UUID teamId, int page, UUID requestId, UUID matchId, int required) { this.type = type; this.teamId = teamId; this.page = page; this.requestId = requestId; this.matchId = matchId; this.required = required; }
        @Override public Inventory getInventory() { return null; }
    }

    private static final class ForfeitMenu implements InventoryHolder {
        private final UUID matchId, playerId;
        private ForfeitMenu(UUID matchId, UUID playerId) { this.matchId = matchId; this.playerId = playerId; }
        @Override public Inventory getInventory() { return null; }
    }

    private static final class DrawVote {
        private final UUID id = UUID.randomUUID();
        private final UUID proposer;
        private final List<Set<UUID>> groups;
        private final Set<UUID> voters;
        private final Map<UUID, Boolean> votes = new HashMap<>();
        private final long expiresAt;
        private DrawVote(UUID proposer, List<Set<UUID>> groups, long expiresAt) {
            this.proposer = proposer;
            this.groups = groups.stream().map(Set::copyOf).toList();
            this.voters = this.groups.stream().flatMap(Set::stream).collect(Collectors.toUnmodifiableSet());
            this.expiresAt = expiresAt;
        }
        private long yes(Set<UUID> group) {
            return group.stream().filter(id -> Boolean.TRUE.equals(votes.get(id))).count();
        }
        private boolean approved() {
            return groups.stream().allMatch(group -> yes(group) >= group.size() / 2 + 1);
        }
        private boolean rejected() {
            return groups.stream().anyMatch(group -> yes(group) + group.stream().filter(id -> !votes.containsKey(id)).count()
                < group.size() / 2 + 1);
        }
    }

    private static final class PracticeRequest {
        private final UUID id, sourceTeam, targetTeam, requester;
        private final List<UUID> roster;
        private final long expiresAt, createdAt;
        private PracticeRequest(UUID id, UUID sourceTeam, UUID targetTeam, UUID requester, List<UUID> roster, long expiresAt) { this.id = id; this.sourceTeam = sourceTeam; this.targetTeam = targetTeam; this.requester = requester; this.roster = List.copyOf(roster); this.expiresAt = expiresAt; this.createdAt = System.currentTimeMillis(); }
    }
    private static final class RosterDraft {
        private final UUID id, teamId, initiator, targetTeamId, requestId;
        private final DraftPurpose purpose;
        private final List<UUID> candidates;
        private final int requiredCount;
        private final LinkedHashSet<UUID> activeRoster = new LinkedHashSet<>();
        private RosterDraft(UUID id, DraftPurpose purpose, UUID teamId, UUID initiator, UUID targetTeamId,
                            UUID requestId, List<UUID> candidates, int requiredCount) {
            this.id = id; this.purpose = purpose; this.teamId = teamId; this.initiator = initiator;
            this.targetTeamId = targetTeamId; this.requestId = requestId; this.candidates = new ArrayList<>(candidates);
            this.requiredCount = requiredCount;
        }
    }
    private record Queued(long queuedAt, List<UUID> roster) {
        private Queued { roster = roster == null ? List.of() : List.copyOf(roster); }
        private Queued(long queuedAt) { this(queuedAt, List.of()); }
    }
    private record SoloCandidate(UUID id, Queued queued, int points, UUID team, Set<UUID> allies) {}
    private record SoloQueuePair(SoloCandidate a, SoloCandidate b, long pointDifference, boolean immediate) {}
    private record SoloPlan(long revision, int pointLimit, long poolWaitMillis, List<SoloQueuePair> pairs) {}
    private record TeamQueuePair(Team a, Team b, Queued queuedA, Queued queuedB, int sizeDifference, int pointDifference, boolean immediate) {}
    private record ChunkCell(int x, int z) {}
    private static final class PlayerState {
        private final Location location;
        private final GameMode gameMode;
        private final boolean allowFlight, flying;
        private final WorldBorder border;
        private final double health;
        private final int food, fireTicks;
        private final float saturation, fallDistance;
        private final boolean glowing;
        private PlayerState(Location location, GameMode gameMode, boolean allowFlight, boolean flying, WorldBorder border, double health, int food, float saturation, int fireTicks, float fallDistance, boolean glowing) {
            this.location = location; this.gameMode = gameMode; this.allowFlight = allowFlight; this.flying = flying; this.border = border; this.health = health; this.food = food; this.saturation = saturation; this.fireTicks = fireTicks; this.fallDistance = fallDistance;
            this.glowing = glowing;
        }
    }
    private static final class SpectatorSession {
        private final Match match; private final UUID targetPlayerId, targetSideId; private final boolean teamTarget;
        private boolean returning, announceReturn, administrative;
        private SpectatorSession(Match match, UUID targetPlayerId, UUID targetSideId, boolean teamTarget) {
            this.match = match; this.targetPlayerId = targetPlayerId; this.targetSideId = targetSideId; this.teamTarget = teamTarget;
        }
    }
    private record SpectateTarget(Match match, UUID targetPlayerId, UUID targetSideId, boolean teamTarget, boolean administrative) {
        private SpectateTarget(Match match, UUID player, UUID side, boolean team) { this(match, player, side, team, false); }
    }
    private static final class RecoveryAttempt {
        private final Player player;
        private final Match match;
        private final SpectatorSession spectator;
        private final Object snapshot;
        private final Location destination;
        private final boolean announce;
        private boolean clearing;
        private RecoveryAttempt(Player player, Match match, SpectatorSession spectator, Object snapshot, Location destination, boolean announce) {
            this.player = player; this.match = match; this.spectator = spectator; this.snapshot = snapshot;
            this.destination = destination; this.announce = announce;
        }
    }
    private static final class Match {
        private final UUID id, teamIdA;
        private final Team teamA, teamB;
        private final boolean ranked;
        private final int battleSize;
        private final Map<UUID, List<Player>> candidates = new HashMap<>();
        private final Map<UUID, Team> participantSides = new HashMap<>();
        private final Map<UUID, LinkedHashSet<UUID>> selections = new HashMap<>();
        private final Map<UUID, Integer> rosterRequired = new HashMap<>();
        private final Set<UUID> participants = new LinkedHashSet<>();
        private final Set<UUID> eliminated = new HashSet<>();
        private final Map<UUID, Long> disconnected = new HashMap<>();
        private final Map<UUID, String> disconnectedNames = new HashMap<>();
        private final Map<UUID, Long> outsideSinceTick = new HashMap<>();
        private final Map<UUID, Long> lastBorderDamageTick = new HashMap<>();
        private final Map<UUID, Double> applyingBorderDamage = new HashMap<>();
        private final Set<UUID> blockedBorderDamageWarnings = new HashSet<>();
        private final Set<UUID> floorWarnings = new HashSet<>();
        private final Map<UUID, Long> floorRescueAttempts = new HashMap<>();
        private final Map<UUID, PlayerState> states = new HashMap<>();
        private int lootSeconds;
        private final Set<ChunkCell> ticketedChunks = new HashSet<>();
        private MatchStatus status = MatchStatus.PREPARING;
        private World world;
        private World ticketWorld;
        private Location center;
        private double arenaSize;
        private ArenaCellService.CellLease cellLease;
        private ArenaFloor floor;
        private CompletableFuture<ArenaCellService.CellLease> arenaFuture;
        private long arenaPreloadDeadlineNanos, arenaPreloadPausedAtNanos;
        private boolean arenaAcquiring;
        private WorldBorder border;
        private Team winner;
        private long startedAt, combatStartedAt, endedAt, lootEndsAt;
        private long borderShrinkStartedTick, borderShrinkDurationTicks;
        private double borderShrinkStartingSize, borderShrinkMinimumSize;
        private BukkitTask countdownTask;
        private long nextDrawRequestAt;
        private DrawVote drawVote;
        private long rosterDeadline;
        private boolean glowTriggered, borderShrinking, suddenDeathStarted, rollbackLimitHit, finished, resultAnnounced, blocksRestored;
        private boolean solo;
        private boolean friendlyDuel;
        private boolean regionClaimRequested, regionClaimConfirmed, regionClaimRejected, regionClaimReviewLogged, regionClaimLateConfirmedLogged;
        private boolean publicAnnounced, recoverySnapshotInFlight, recoverySnapshotReady, unenteredSnapshotsCleared;
        private UUID recoverySnapshotToken;
        private final Set<UUID> enteredParticipants = new HashSet<>();
        private final Set<UUID> returningParticipants = new HashSet<>();
        private final Set<UUID> reservedTeamIds = new HashSet<>();
        private final Map<UUID, UUID> soloParticipantTeams = new HashMap<>();
        private Match(UUID id, Team teamA, Team teamB, boolean ranked, int battleSize, long startedAt) { this.id = id; this.teamA = teamA; this.teamB = teamB; this.teamIdA = teamA.id(); this.ranked = ranked; this.battleSize = battleSize; this.startedAt = startedAt; }
    }
}
