package cerberooz.cerberooz.strafeSMPCore.battle;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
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
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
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
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public final class BattleService implements Listener {
    private static final int[] REQUEST_SLOTS = {11, 12, 13, 14, 15, 20, 21, 22, 23, 24, 29, 30, 31, 32, 33, 38, 39, 40, 41, 42};
    private static final long TICKS_PER_SECOND = 20L;
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Messages messages;
    private final BattleRecovery recovery;
    private final Map<UUID, LinkedHashMap<UUID, PracticeRequest>> incomingRequests = new HashMap<>();
    private final Map<UUID, Queued> queue = new LinkedHashMap<>();
    private final Map<UUID, Match> byTeam = new HashMap<>();
    private final Map<UUID, Match> byPlayer = new HashMap<>();
    private final Set<Match> activeMatches = new HashSet<>();
    private final Map<UUID, Queued> soloQueue = new LinkedHashMap<>();
    private final Set<UUID> teleports = new HashSet<>();
    private final Map<Match, ArenaFootprint> claimedArenas = new HashMap<>();
    private final Map<UUID, ArenaUsage> recentlyUsedArenas = new HashMap<>();
    private BukkitTask ticker;
    private long nextGuiUpdate;

    public BattleService(JavaPlugin plugin, TeamService teams, Messages messages) {
        this.plugin = plugin; this.teams = teams; this.messages = messages; this.recovery = new BattleRecovery(plugin);
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, TICKS_PER_SECOND, TICKS_PER_SECOND);
        for (Player online : Bukkit.getOnlinePlayers()) recoverIfNeeded(online);
    }

    public void shutdown() {
        if (ticker != null) ticker.cancel();
        for (Match match : new HashSet<>(activeMatches)) {
            for (UUID id : new HashSet<>(match.participants)) {
                Player player = Bukkit.getPlayer(id);
                PlayerState state = match.states.get(id);
                if (player != null && state != null) returnPlayer(match, player, state, false);
                else if (state != null) recovery.save(id, state.location);
            }
            restoreBlocksImmediately(match);
            release(match);
        }
    }

    public MatchStatus status(Team team) {
        if (team == null) return MatchStatus.IDLE;
        if (queue.containsKey(team.id())) return MatchStatus.QUEUED;
        Match match = byTeam.get(team.id());
        if (match != null) return match.status;
        if (team.members().keySet().stream().anyMatch(soloQueue::containsKey)) return MatchStatus.PLAYER_BUSY;
        match = matchForTeam(team);
        return match == null ? MatchStatus.IDLE : match.status;
    }

    public boolean canChangeRoster(Team team) { return team != null && status(team) == MatchStatus.IDLE; }

    public void matchCommand(Player player, String[] args) {
        if (args.length == 0) { messages.send(player, "battle.match-usage"); return; }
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
        if (args[0].equalsIgnoreCase("draw")) {
            if (match.status != MatchStatus.ACTIVE || match.eliminated.contains(player.getUniqueId())) {
                messages.send(player, "battle.match-not-active"); return;
            }
            if (args.length == 1) proposeDraw(player, match);
            else if (args.length == 2 && (args[1].equalsIgnoreCase("yes") || args[1].equalsIgnoreCase("no")))
                voteDraw(player, match, args[1].equalsIgnoreCase("yes"));
            else messages.send(player, "battle.match-usage");
            return;
        }
        messages.send(player, "battle.match-usage");
    }

    public List<String> matchSuggestions(Player player, String[] args) {
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null || match.finished || !match.participants.contains(player.getUniqueId())) return List.of();
        if (match.eliminated.contains(player.getUniqueId())) return List.of();
        Team side = teamFor(match, player.getUniqueId());
        if (match.status != MatchStatus.ACTIVE && (match.status != MatchStatus.LOOT || match.winner == null
            || side == null || !match.winner.id().equals(side.id()))) return List.of();
        if (args.length == 1) return (match.status == MatchStatus.LOOT ? List.of("leave") : List.of("leave", "draw"))
            .stream().filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        if (args.length == 2 && args[0].equalsIgnoreCase("draw") && match.drawVote != null
            && match.drawVote.voters.contains(player.getUniqueId()))
            return List.of("yes", "no").stream().filter(s -> s.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        return List.of();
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
        match.eliminated.add(player.getUniqueId());
        match.disconnected.remove(player.getUniqueId());
        match.outsideSince.remove(player.getUniqueId());
        match.lastBorderDamage.remove(player.getUniqueId());
        invalidateDrawVote(match);
        messages.send(player, "battle.forfeit-confirmed");
        player.setHealth(0);
        Bukkit.getScheduler().runTask(plugin, () -> checkVictory(match));
    }

    private void proposeDraw(Player proposer, Match match) {
        long now = System.currentTimeMillis();
        if (match.drawVote != null && now < match.drawVote.expiresAt) { messages.send(proposer, "battle.draw-pending"); return; }
        if (now < match.nextDrawRequestAt) {
            messages.send(proposer, "battle.draw-cooldown", Map.of("seconds", (match.nextDrawRequestAt - now + 999) / 1000)); return;
        }
        Team side = teamFor(match, proposer.getUniqueId());
        if (side == null) return;
        LinkedHashSet<UUID> voters = new LinkedHashSet<>(alive(match, opponent(match, side)));
        long onlineVoters = voters.stream().filter(id -> {
            Player target = Bukkit.getPlayer(id);
            return target != null && target.isOnline() && !match.disconnected.containsKey(id);
        }).count();
        if (onlineVoters == 0) { messages.send(proposer, "battle.draw-no-opponents"); return; }
        int timeout = Math.max(5, plugin.getConfig().getInt("battles.draw-request-timeout-seconds", 30));
        int cooldown = Math.max(timeout, plugin.getConfig().getInt("battles.draw-request-cooldown-seconds", 60));
        match.drawVote = new DrawVote(proposer.getUniqueId(), voters, now + timeout * 1000L);
        match.nextDrawRequestAt = now + cooldown * 1000L;
        for (UUID id : voters) {
            Player target = Bukkit.getPlayer(id);
            if (target != null && target.isOnline()) sendDrawRequest(target, match.drawVote);
        }
        messages.send(proposer, "battle.draw-proposed", Map.of("count", voters.size()));
    }

    private void sendDrawRequest(Player target, DrawVote vote) {
        if (!vote.voters.contains(target.getUniqueId()) || vote.votes.containsKey(target.getUniqueId())) return;
        long seconds = Math.max(1, (vote.expiresAt - System.currentTimeMillis() + 999) / 1000);
        target.sendMessage(LegacyComponentSerializer.legacySection().deserialize(messages.get("battle.draw-request")
            .replace("%player%", playerName(vote.proposer)).replace("%seconds%", Long.toString(seconds))));
        target.sendMessage(Component.text("[Accept]", NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand("/match draw yes"))
            .append(Component.space())
            .append(Component.text("[Decline]", NamedTextColor.RED).clickEvent(ClickEvent.runCommand("/match draw no"))));
    }

    private void voteDraw(Player voter, Match match, boolean accept) {
        DrawVote vote = match.drawVote;
        long now = System.currentTimeMillis();
        if (vote == null || now >= vote.expiresAt || !vote.voters.contains(voter.getUniqueId())) {
            messages.send(voter, "battle.draw-no-vote"); return;
        }
        if (vote.votes.putIfAbsent(voter.getUniqueId(), accept) != null) { messages.send(voter, "battle.draw-already-voted"); return; }
        messages.send(voter, accept ? "battle.draw-voted-yes" : "battle.draw-voted-no");
        int required = vote.voters.size() / 2 + 1;
        long yes = vote.votes.values().stream().filter(Boolean::booleanValue).count();
        if (yes >= required) {
            match.drawVote = null;
            finishMatch(match, null);
        } else if (yes + vote.voters.size() - vote.votes.size() < required) {
            match.drawVote = null;
            announceDrawContinues(match);
        }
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
        else if (queued) inventory.setItem(13, item(Material.BARRIER, messages.raw("battle.gui.solo-queued-name"), messages.lines("battle.gui.solo-queued-lore", Map.of("time", formatDuration((int) ((System.currentTimeMillis() - soloQueue.get(player.getUniqueId()).queuedAt) / 1000))))));
        else inventory.setItem(13, item(Material.DIAMOND_SWORD, messages.raw("battle.gui.solo-queue-name"), messages.lines("battle.gui.solo-queue-lore", Map.of("points", competitiveSoloEnabled() ? stats.points() : "&8Unranked"))));
        inventory.setItem(15, item(Material.BOOK, messages.raw("battle.gui.solo-history-name"), messages.lines("battle.gui.solo-history-lore", Map.of("wins", stats.wins(), "losses", stats.losses()))));
    }

    private void openSoloHistory(Player player, int page) {
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.SOLO_HISTORY, null, page), 54, messages.raw("battle.gui.solo-history-title"));
        fillBorder(inventory, Material.LIGHT_BLUE_STAINED_GLASS_PANE, " ");
        player.openInventory(inventory);
        teams.soloHistory(player.getUniqueId(), page * REQUEST_SLOTS.length, REQUEST_SLOTS.length).whenComplete((rows, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || player.getOpenInventory().getTopInventory() != inventory) return;
            if (error != null) { messages.send(player, "battle.history-load-failed"); return; }
            for (int i = 0; i < rows.size(); i++) {
                TeamService.SoloBattleRow row = rows.get(i);
                String opponentId = row.playerA().equals(player.getUniqueId().toString()) ? row.playerB() : row.playerA();
                OfflinePlayer opponent = Bukkit.getOfflinePlayer(UUID.fromString(opponentId));
                String opponentName = Optional.ofNullable(opponent.getName()).orElse(opponentId.substring(0, 8));
                boolean won = player.getUniqueId().toString().equals(row.winner()); boolean draw = row.winner() == null;
                int delta = row.playerA().equals(player.getUniqueId().toString()) ? row.pointsA() : row.pointsB();
                inventory.setItem(REQUEST_SLOTS[i], item(draw ? Material.LIGHT_BLUE_DYE : won ? Material.LIME_DYE : Material.RED_DYE, messages.text(draw ? "battle.gui.solo-history-draw" : won ? "battle.gui.solo-history-win" : "battle.gui.solo-history-loss", Map.of("opponent", opponentName)), messages.lines("battle.gui.solo-history-lore-entry", Map.of("type", row.ranked() ? "Ranked" : "Unranked", "points", row.ranked() ? (delta >= 0 ? "&a+" : "&c") + delta : "&8No Change", "duration", formatDuration(row.duration()), "date", new SimpleDateFormat("dd MMM yyyy").format(new Date(row.endedAt()))))));
            }
            List<String> pageLore = messages.lines("battle.gui.history-page-lore", Map.of("page", page + 1, "pages", rows.size() == REQUEST_SLOTS.length ? "?" : page + 1));
            inventory.setItem(45, page > 0 ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Previous")), pageLore) : item(Material.GRAY_DYE, messages.text("battle.gui.no-page-name", Map.of("direction", "Previous")), List.of()));
            inventory.setItem(53, rows.size() == REQUEST_SLOTS.length ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Next")), pageLore) : item(Material.GRAY_DYE, messages.text("battle.gui.no-page-name", Map.of("direction", "Next")), List.of()));
            inventory.setItem(49, item(Material.BARRIER, messages.raw("battle.gui.history-back-name"), List.of()));
        }));
    }

    private String soloRank(UUID player) {
        List<Map.Entry<UUID, TeamService.SoloStats>> ranked = teams.soloRanked();
        int index = -1;
        for (int i = 0; i < ranked.size(); i++) if (ranked.get(i).getKey().equals(player)) { index = i; break; }
        return index < 0 ? "&8Unranked" : "&f#" + (index + 1);
    }

    private void queueSolo(Player player) {
        if (!enabled(player) || !plugin.getConfig().getBoolean("battles.solo.enabled", true)) { messages.send(player, "module-disabled"); return; }
        if (byPlayer.containsKey(player.getUniqueId()) || soloQueue.containsKey(player.getUniqueId())) { messages.send(player, "battle.already-queued"); return; }
        Team team = teams.byPlayer(player.getUniqueId());
        if (team != null && queue.containsKey(team.id())) { messages.send(player, "battle.leave-team-queue-first"); return; }
        soloQueue.put(player.getUniqueId(), new Queued(System.currentTimeMillis()));
        messages.send(player, "battle.solo-queued");
        refreshSoloMenu(player);
    }

    private void cancelSoloQueue(Player player) {
        if (soloQueue.remove(player.getUniqueId()) != null) messages.send(player, "battle.solo-queue-cancelled");
        refreshSoloMenu(player);
    }

    private void tickSoloQueue(long now) {
        long timeout = plugin.getConfig().getLong("battles.solo.queue-timeout-seconds", 0);
        soloQueue.entrySet().removeIf(entry -> {
            Player player = Bukkit.getPlayer(entry.getKey());
            Team team = teams.byPlayer(entry.getKey());
            boolean cancel = player == null || byPlayer.containsKey(entry.getKey()) || team != null && queue.containsKey(team.id()) || timeout > 0 && now - entry.getValue().queuedAt >= timeout * 1000L;
            if (cancel && player != null) { messages.send(player, "battle.solo-queue-cancelled"); refreshSoloMenu(player); }
            return cancel;
        });
        List<Map.Entry<UUID, Queued>> pending = new ArrayList<>(soloQueue.entrySet());
        pending.sort(Comparator.comparingLong(entry -> entry.getValue().queuedAt));
        Set<UUID> matched = new HashSet<>();
        for (int i = 0; i < pending.size(); i++) {
            UUID aId = pending.get(i).getKey();
            if (matched.contains(aId)) continue;
            Player a = Bukkit.getPlayer(aId);
            if (a == null) continue;
            Team teamA = teams.byPlayer(aId);
            for (int j = i + 1; j < pending.size(); j++) {
                UUID bId = pending.get(j).getKey();
                if (matched.contains(bId)) continue;
                Player b = Bukkit.getPlayer(bId);
                if (b == null || byPlayer.containsKey(bId)) continue;
                Team teamB = teams.byPlayer(bId);
                if (teamA != null && teamB != null && teamA.id().equals(teamB.id())) continue;
                int pointLimit = plugin.getConfig().getInt("battles.solo.match-point-difference", 0);
                int pointDifference = Math.abs(teams.soloStats(aId).points() - teams.soloStats(bId).points());
                if (pointLimit > 0 && pointDifference > pointLimit) continue;
                matched.add(aId); matched.add(bId);
                soloQueue.remove(aId); soloQueue.remove(bId);
                startSoloMatch(a, b, competitiveSoloEnabled());
                break;
            }
        }
    }

    private void startSoloMatch(Player a, Player b, boolean ranked) {
        if (byPlayer.containsKey(a.getUniqueId()) || byPlayer.containsKey(b.getUniqueId())) return;
        TeamService.SoloStats statsA = teams.soloStats(a.getUniqueId()), statsB = teams.soloStats(b.getUniqueId());
        Team sideA = new Team(UUID.nameUUIDFromBytes(("solo:" + a.getUniqueId()).getBytes(java.nio.charset.StandardCharsets.UTF_8)), a.getName(), "DUEL", a.getUniqueId(), statsA.points(), statsA.wins(), statsA.losses(), false);
        Team sideB = new Team(UUID.nameUUIDFromBytes(("solo:" + b.getUniqueId()).getBytes(java.nio.charset.StandardCharsets.UTF_8)), b.getName(), "DUEL", b.getUniqueId(), statsB.points(), statsB.wins(), statsB.losses(), false);
        Match match = new Match(UUID.randomUUID(), sideA, sideB, ranked, 1, System.currentTimeMillis());
        match.solo = true; match.status = MatchStatus.PREPARING;
        match.participants.add(a.getUniqueId()); match.participants.add(b.getUniqueId());
        match.participantSides.put(a.getUniqueId(), sideA); match.participantSides.put(b.getUniqueId(), sideB);
        match.candidates.put(sideA.id(), List.of(a)); match.candidates.put(sideB.id(), List.of(b));
        activeMatches.add(match); byPlayer.put(a.getUniqueId(), match); byPlayer.put(b.getUniqueId(), match);
        messages.send(a, "battle.match-found", Map.of("team", a.getName(), "opponent", b.getName()));
        messages.send(b, "battle.match-found", Map.of("team", b.getName(), "opponent", a.getName()));
        prepareArena(match);
        refreshSoloMenu(a); refreshSoloMenu(b);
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
        PracticeRequest request = new PracticeRequest(UUID.randomUUID(), team.id(), target.id(), player.getUniqueId(), System.currentTimeMillis() + plugin.getConfig().getLong("battles.practice-request-timeout-seconds", 120) * 1000L);
        incomingRequests.computeIfAbsent(target.id(), ignored -> new LinkedHashMap<>()).put(request.id, request);
        messages.send(player, "battle.challenge-sent", Map.of("team", target.name()));
        notifyLeaders(target, "battle.request-received", Map.of("team", team.name()));
        for (Player member : onlineMembers(target)) if (!target.hasPermission(member.getUniqueId())) messages.send(member, "battle.request-received", Map.of("team", team.name()));
        refreshOpenMenus(target.id());
    }

    public void openMain(Player player, Team team, int page) {
        if (!enabled(player) || team == null) return;
        int pages = Math.max(1, (requestList(team).size() + REQUEST_SLOTS.length - 1) / REQUEST_SLOTS.length);
        int bounded = Math.max(0, Math.min(page, pages - 1));
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.MAIN, team.id(), bounded), 54, messages.raw("battle.gui.main-title"));
        renderMain(inventory, (BattleMenu) inventory.getHolder(), player);
        player.openInventory(inventory);
    }

    public void openHistory(Player player, Team team, int page) {
        if (team == null) return;
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.HISTORY, team.id(), page), 54, messages.raw("battle.gui.history-title"));
        fillBorder(inventory, Material.LIGHT_BLUE_STAINED_GLASS_PANE, " ");
        teams.history(team, page * REQUEST_SLOTS.length, REQUEST_SLOTS.length).whenComplete((rows, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || player.getOpenInventory().getTopInventory() != inventory) return;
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
            List<String> pageLore = messages.lines("battle.gui.history-page-lore", Map.of("page", page + 1, "pages", rows.size() == REQUEST_SLOTS.length ? "?" : page + 1));
            inventory.setItem(45, page > 0 ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Previous")), pageLore) : item(Material.GRAY_DYE, messages.text("battle.gui.no-page-name", Map.of("direction", "Previous")), List.of()));
            inventory.setItem(53, rows.size() == REQUEST_SLOTS.length ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Next")), pageLore) : item(Material.GRAY_DYE, messages.text("battle.gui.no-page-name", Map.of("direction", "Next")), List.of()));
            inventory.setItem(49, item(Material.BARRIER, messages.raw("battle.gui.history-back-name"), List.of()));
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
        ItemStack ownerHead = head(team.owner(), messages.text("battle.gui.owner-name", Map.of("team", team.name())), messages.lines("battle.gui.owner-lore", Map.of("prefix", team.prefix(), "owner", playerName(team.owner()), "members", team.members().size(), "limit", plugin.getConfig().getInt("teams.team-limit", 5), "online", onlineMembers(team).size(), "points", pointsText(team), "rank", rankingText(team), "wins", team.wins(), "losses", team.losses())));
        inventory.setItem(4, ownerHead);
        List<PracticeRequest> requests = requestList(team);
        int start = menu.page * REQUEST_SLOTS.length;
        if (requests.isEmpty()) inventory.setItem(22, item(Material.GRAY_DYE, messages.raw("battle.gui.no-requests-name"), messages.list("battle.gui.no-requests-lore")));
        for (int i = 0; i < REQUEST_SLOTS.length && start + i < requests.size(); i++) {
            PracticeRequest request = requests.get(start + i);
            Team challenger = teams.byId(request.sourceTeam);
            if (challenger == null) continue;
            int size = Math.min(onlineMembers(team).size(), onlineMembers(challenger).size());
            inventory.setItem(REQUEST_SLOTS[i], head(challenger.owner(), messages.text("battle.gui.request-name", Map.of("team", challenger.name())), messages.lines("battle.gui.request-lore", Map.of("owner", playerName(challenger.owner()), "points", pointsText(challenger), "rank", rankingText(challenger), "their_online", onlineMembers(challenger).size(), "your_online", onlineMembers(team).size(), "size", size))));
            menu.slotIds.put(REQUEST_SLOTS[i], request.id);
        }
        int pages = Math.max(1, (requests.size() + REQUEST_SLOTS.length - 1) / REQUEST_SLOTS.length);
        List<String> pageLore = messages.lines("battle.gui.page-lore", Map.of("page", menu.page + 1, "pages", pages));
        inventory.setItem(45, menu.page > 0 ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Previous")), pageLore) : item(Material.GRAY_DYE, messages.text("battle.gui.no-page-name", Map.of("direction", "Previous")), List.of()));
        inventory.setItem(53, menu.page + 1 < pages ? item(Material.ARROW, messages.text("battle.gui.page-name", Map.of("direction", "Next")), pageLore) : item(Material.GRAY_DYE, messages.text("battle.gui.no-page-name", Map.of("direction", "Next")), List.of()));
        renderQueueButton(inventory, team, state);
        inventory.setItem(49, item(Material.BOOK, messages.raw("battle.gui.team-history-name"), messages.lines("battle.gui.team-history-lore", Map.of("wins", team.wins(), "losses", team.losses()))));
    }

    private void renderQueueButton(Inventory inventory, Team team, MatchStatus state) {
        switch (state) {
            case IDLE -> inventory.setItem(47, item(Material.DIAMOND_SWORD, messages.raw("battle.gui.ranked-name"), messages.lines("battle.gui.ranked-lore", Map.of("online", onlineMembers(team).size(), "minimum", plugin.getConfig().getInt("battles.minimum-players", 2)))));
            case QUEUED -> inventory.setItem(47, item(Material.BARRIER, messages.raw("battle.gui.ranked-cancel-name"), messages.lines("battle.gui.ranked-cancel-lore", Map.of("time", formatDuration((int) queueSeconds(team)), "online", onlineMembers(team).size()))));
            case PLAYER_BUSY -> inventory.setItem(47, item(Material.CLOCK, messages.raw("battle.gui.player-busy-name"), messages.lines("battle.gui.player-busy-lore", Map.of("opponent", opponentName(team)))));
            case PREPARING -> {
                Match match = byTeam.get(team.id()); if (match == null) match = matchForTeam(team); int size = match == null ? 0 : match.battleSize;
                inventory.setItem(47, item(Material.CLOCK, messages.raw("battle.gui.match-found-name"), messages.lines("battle.gui.match-found-lore", Map.of("opponent", opponentName(team), "size", size))));
            }
            case ACTIVE, LOOT -> inventory.setItem(47, item(Material.IRON_SWORD, messages.raw(state == MatchStatus.LOOT ? "battle.gui.loot-name" : "battle.gui.battle-name"), messages.lines("battle.gui.battle-lore", Map.of("opponent", opponentName(team), "alive", aliveCount(team), "opponent_alive", opponentAlive(team)))));
            case RESTORING -> inventory.setItem(47, item(Material.CLOCK, messages.raw("battle.gui.restoring-name"), messages.list("battle.gui.restoring-lore")));
        }
    }

    private void openRequestConfirmation(Player player, Team team, PracticeRequest request) {
        Team opponent = teams.byId(request.sourceTeam);
        if (opponent == null) return;
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.CONFIRM, team.id(), 0, request.id), 27, messages.raw("battle.gui.request-title"));
        inventory.setItem(11, item(Material.RED_CONCRETE, messages.raw("battle.gui.request-decline-name"), messages.list("battle.gui.request-decline-lore")));
        int size = Math.min(onlineMembers(team).size(), onlineMembers(opponent).size());
        Map<String, ?> detail = Map.of("owner", playerName(opponent.owner()), "points", pointsText(opponent), "rank", rankingText(opponent), "their_online", onlineMembers(opponent).size(), "your_online", onlineMembers(team).size(), "size", size);
        inventory.setItem(13, head(opponent.owner(), messages.text("battle.gui.request-name", Map.of("team", opponent.name())), messages.lines("battle.gui.request-info-lore", detail)));
        inventory.setItem(15, item(Material.LIME_CONCRETE, messages.raw("battle.gui.request-accept-name"), messages.lines("battle.gui.request-accept-lore", Map.of("size", size))));
        player.openInventory(inventory);
    }

    private void openRosterView(Player player, Team team) {
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.ROSTER_VIEW, team.id(), 0), 9, messages.text("battle.gui.roster-title", Map.of("team", team.name())));
        List<Map.Entry<UUID, Team.Role>> roster = team.members().entrySet().stream().sorted(Comparator.comparingInt(e -> e.getValue().ordinal())).toList();
        for (int i = 0; i < Math.min(9, roster.size()); i++) {
            UUID member = roster.get(i).getKey(); Team.Role role = roster.get(i).getValue(); boolean online = Bukkit.getPlayer(member) != null;
            ItemStack head = head(member, messages.text("battle.gui.roster-member-name", Map.of("player", playerName(member))), messages.lines("battle.gui.roster-member-lore", Map.of("role", role.name(), "status", online ? "&aOnline" : "&cOffline")));
            if (online) head.addUnsafeEnchantment(Enchantment.UNBREAKING, 1);
            inventory.setItem(i, head);
        }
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

    private void tick() {
        long now = System.currentTimeMillis();
        for (var requestMap : incomingRequests.values()) {
            Iterator<PracticeRequest> iterator = requestMap.values().iterator();
            while (iterator.hasNext()) {
                PracticeRequest request = iterator.next();
                if (request.expiresAt <= now) {
                    iterator.remove();
                    Team target = teams.byId(request.targetTeam);
                    if (target != null) { notifyLeaders(target, "battle.request-expired", Map.of()); refreshOpenMenus(target.id()); }
                    Team source = teams.byId(request.sourceTeam);
                    if (source != null) notifyLeaders(source, "battle.request-expired", Map.of());
                }
            }
        }
        incomingRequests.values().removeIf(Map::isEmpty);
        tickQueue(now);
        tickSoloQueue(now);
        for (Match match : new HashSet<>(activeMatches)) tickMatch(match, now);
        if (now >= nextGuiUpdate) { nextGuiUpdate = now + 1000; refreshAllBattleMenus(); }
    }

    private void tickQueue(long now) {
        Iterator<Map.Entry<UUID, Queued>> iterator = queue.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Team team = teams.byId(entry.getKey());
            long timeout = plugin.getConfig().getLong("battles.queue.match-timeout-seconds", 0);
            if (team == null) { iterator.remove(); continue; }
            if (onlineMembers(team).size() < plugin.getConfig().getInt("battles.minimum-players", 2)) {
                iterator.remove(); notifyLeaders(team, "battle.insufficient-online", Map.of("minimum", plugin.getConfig().getInt("battles.minimum-players", 2))); refreshOpenMenus(team.id());
            } else if (timeout > 0 && now - entry.getValue().queuedAt >= timeout * 1000L) {
                iterator.remove(); notifyLeaders(team, "battle.queue-cancelled", Map.of()); refreshOpenMenus(team.id());
            }
        }
        List<Map.Entry<UUID, Queued>> pending = new ArrayList<>(queue.entrySet());
        pending.sort(Comparator.comparingLong(e -> e.getValue().queuedAt));
        for (int i = 0; i < pending.size(); i++) {
            var oldest = pending.get(i);
            if (!queue.containsKey(oldest.getKey())) continue;
            Team a = teams.byId(oldest.getKey());
            if (a == null) continue;
            int pointLimit = plugin.getConfig().getInt("battles.queue.match-point-difference", 0);
            Team b = pending.subList(i + 1, pending.size()).stream().filter(candidate -> queue.containsKey(candidate.getKey()))
                .map(candidate -> teams.byId(candidate.getKey())).filter(Objects::nonNull)
                .filter(candidate -> pointLimit <= 0 || Math.abs(a.points() - candidate.points()) <= pointLimit)
                .min(Comparator.comparingInt(candidate -> Math.abs(a.points() - candidate.points()))).orElse(null);
            if (b == null) continue;
            queue.remove(a.id()); queue.remove(b.id());
            startMatch(a, b, true, null);
        }
    }

    private void queue(Team team, Player actor) {
        if (!enabled(actor)) return;
        if (team == null) { messages.send(actor, "team.no-team"); return; }
        if (!team.hasPermission(actor.getUniqueId())) { messages.send(actor, "team.manager-required"); return; }
        if (status(team) != MatchStatus.IDLE) { messages.send(actor, "battle.already-queued"); return; }
        if (team.members().keySet().stream().anyMatch(id -> soloQueue.containsKey(id) || byPlayer.containsKey(id))) { messages.send(actor, "battle.opponent-invalid"); return; }
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (onlineMembers(team).size() < minimum) { messages.send(actor, "battle.insufficient-online", Map.of("minimum", minimum)); return; }
        queue.put(team.id(), new Queued(System.currentTimeMillis()));
        closeSharedStorage(team);
        notifyLeaders(team, "battle.queued", Map.of());
        refreshOpenMenus(team.id());
    }

    private void cancelQueue(Team team, Player actor) {
        if (team == null || !team.hasPermission(actor.getUniqueId())) { messages.send(actor, "team.manager-required"); return; }
        if (queue.remove(team.id()) != null) { notifyLeaders(team, "battle.queue-cancelled", Map.of()); refreshOpenMenus(team.id()); }
    }

    private void startMatch(Team a, Team b, boolean ranked, PracticeRequest acceptedRequest) {
        if (a == null || b == null || a.id().equals(b.id()) || status(a) != MatchStatus.IDLE || status(b) != MatchStatus.IDLE) return;
        List<Player> onlineA = onlineMembers(a), onlineB = onlineMembers(b);
        int minimum = plugin.getConfig().getInt("battles.minimum-players", 2);
        if (onlineA.size() < minimum || onlineB.size() < minimum) {
            if (acceptedRequest != null) {
                Player requester = Bukkit.getPlayer(acceptedRequest.requester);
                if (requester != null) messages.send(requester, "battle.opponent-invalid");
            } else {
                notifyLeaders(a, "battle.insufficient-online", Map.of("minimum", minimum));
                notifyLeaders(b, "battle.insufficient-online", Map.of("minimum", minimum));
            }
            return;
        }
        int size = Math.min(onlineA.size(), onlineB.size());
        onlineA.forEach(this::closeSharedStorage);
        onlineB.forEach(this::closeSharedStorage);
        Match match = new Match(UUID.randomUUID(), a, b, ranked, size, System.currentTimeMillis());
        match.status = MatchStatus.PREPARING;
        match.candidates.put(a.id(), new ArrayList<>(onlineA)); match.candidates.put(b.id(), new ArrayList<>(onlineB));
        match.selections.put(a.id(), onlineA.size() <= size ? onlineA.stream().map(Player::getUniqueId).collect(Collectors.toCollection(LinkedHashSet::new)) : new LinkedHashSet<>());
        match.selections.put(b.id(), onlineB.size() <= size ? onlineB.stream().map(Player::getUniqueId).collect(Collectors.toCollection(LinkedHashSet::new)) : new LinkedHashSet<>());
        byTeam.put(a.id(), match); byTeam.put(b.id(), match);
        activeMatches.add(match);
        for (Player player : onlineA) { byPlayer.put(player.getUniqueId(), match); match.participantSides.put(player.getUniqueId(), a); }
        for (Player player : onlineB) { byPlayer.put(player.getUniqueId(), match); match.participantSides.put(player.getUniqueId(), b); }
        for (Player player : onlineA) messages.send(player, "battle.match-found", Map.of("team", a.name(), "opponent", b.name()));
        for (Player player : onlineB) messages.send(player, "battle.match-found", Map.of("team", b.name(), "opponent", a.name()));
        for (Team team : List.of(a, b)) {
            if (match.selections.get(team.id()).isEmpty()) {
                Player leader = onlineMembers(team).stream().filter(p -> team.hasPermission(p.getUniqueId())).findFirst().orElse(null);
                if (leader == null) { abort(match, "No team owner or manager is online to choose the battle roster."); return; }
                match.rosterRequired.put(team.id(), size);
                match.rosterDeadline = System.currentTimeMillis() + Math.max(10, plugin.getConfig().getInt("battles.roster-selection-timeout-seconds", 90)) * 1000L;
                openRosterSelection(leader, match, team);
                messages.send(leader, "battle.roster-prompt", Map.of("count", size));
            } else {
                match.participants.addAll(match.selections.get(team.id()));
            }
        }
        if (match.rosterRequired.isEmpty()) prepareArena(match);
        refreshOpenMenus(a.id()); refreshOpenMenus(b.id());
    }

    private void openRosterSelection(Player player, Match match, Team team) {
        int inventorySize = 54;
        Inventory inventory = Bukkit.createInventory(new BattleMenu(MenuType.ROSTER_SELECT, team.id(), 0, null, match.id, match.battleSize), inventorySize, messages.raw("battle.gui.roster-select-title"));
        fillBorder(inventory, Material.ORANGE_STAINED_GLASS_PANE, messages.text("battle.gui.roster-select-instruction", Map.of("count", match.battleSize)));
        int[] slots = {10,11,12,13,14,15,16,19,20,21,22,23,24,25,28,29,30,31,32,33,34,37,38,39,40,41,42,43};
        int slotIndex = 0;
        for (Player candidate : match.candidates.get(team.id())) {
            if (slotIndex >= slots.length) break;
            UUID id = candidate.getUniqueId(); boolean selected = match.selections.get(team.id()).contains(id);
            inventory.setItem(slots[slotIndex], head(id, messages.text(selected ? "battle.gui.roster-selected-name" : "battle.gui.roster-unselected-name", Map.of("player", candidate.getName())), messages.list(selected ? "battle.gui.roster-selected-lore" : "battle.gui.roster-unselected-lore")));
            ((BattleMenu) inventory.getHolder()).slotIds.put(slots[slotIndex], id);
            slotIndex++;
        }
        inventory.setItem(49, item(Material.LIME_CONCRETE, messages.raw("battle.gui.roster-confirm-name"), messages.lines("battle.gui.roster-confirm-lore", Map.of("selected", match.selections.get(team.id()).size(), "required", match.battleSize))));
        player.openInventory(inventory);
    }

    private void confirmRoster(Player player, BattleMenu menu) {
        Match match = matchesById(menu.matchId);
        Team team = teams.byId(menu.teamId);
        if (match == null || team == null || !team.hasPermission(player.getUniqueId())) return;
        LinkedHashSet<UUID> selected = match.selections.get(team.id());
        if (selected.size() != match.battleSize) { messages.send(player, "battle.roster-count-invalid", Map.of("count", match.battleSize)); return; }
        for (UUID member : selected) if (Bukkit.getPlayer(member) == null) { messages.send(player, "battle.roster-player-offline"); abort(match, "A selected player disconnected."); return; }
        match.participants.addAll(selected);
        match.rosterRequired.remove(team.id());
        player.closeInventory();
        if (match.rosterRequired.isEmpty()) prepareArena(match);
    }

    private void prepareArena(Match match) {
        if (match.finished) return;
        if (match.participants.size() != match.battleSize * 2) { abort(match, "Battle roster was incomplete."); return; }
        World world = Bukkit.getWorld(plugin.getConfig().getString("battles.arena-world", "teambattles"));
        if (world == null) { abort(match, "Battle arena world is not loaded."); return; }
        int minX = plugin.getConfig().getInt("battles.arena-bounds.min-x", -10000), maxX = plugin.getConfig().getInt("battles.arena-bounds.max-x", 10000);
        int minZ = plugin.getConfig().getInt("battles.arena-bounds.min-z", -10000), maxZ = plugin.getConfig().getInt("battles.arena-bounds.max-z", 10000);
        double size = plugin.getConfig().getDouble("battles.starting-border-size", 160.0);
        if (minX >= maxX || minZ >= maxZ || !Double.isFinite(size) || size < 32 || size > 512) {
            abort(match, "Arena bounds or starting border size are invalid."); return;
        }
        long preloadTimeout = Math.min(3600, Math.max(10, plugin.getConfig().getLong("battles.arena-preload-timeout-seconds", 120)));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!match.finished && match.center == null) abort(match, "Arena chunk loading timed out after " + preloadTimeout + " seconds.");
        }, preloadTimeout * TICKS_PER_SECOND);
        int radius = (int) Math.ceil(size / 2.0) + Math.max(0, plugin.getConfig().getInt("battles.arena-edge-buffer", 8)) + 1;
        UUID worldId = world.getUID();
        teams.usedArenas(world, (double) minX - radius * 2 - 16, (double) maxX + radius * 2 + 16,
            (double) minZ - radius * 2 - 16, (double) maxZ + radius * 2 + 16, radius)
            .thenApply(areas -> new ArenaUsage(worldId, areas))
            .whenComplete((used, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (match.finished) return;
            if (error != null) { abort(match, "Could not read arena history from the database."); return; }
            selectArenaAsync(match, world, used, plugin.getConfig().getInt("battles.arena-selection-attempts", 80));
        }));
    }

    private void selectArenaAsync(Match match, World world, ArenaUsage used, int remainingAttempts) {
        if (match.finished) return;
        int minX = plugin.getConfig().getInt("battles.arena-bounds.min-x", -10000), maxX = plugin.getConfig().getInt("battles.arena-bounds.max-x", 10000);
        int minZ = plugin.getConfig().getInt("battles.arena-bounds.min-z", -10000), maxZ = plugin.getConfig().getInt("battles.arena-bounds.max-z", 10000);
        if (minX >= maxX || minZ >= maxZ) { plugin.getLogger().severe("Invalid battles.arena-bounds range."); abort(match, "Arena bounds are not valid."); return; }
        if (remainingAttempts <= 0) {
            for (UUID playerId : match.participants) { Player player = Bukkit.getPlayer(playerId); if (player != null) messages.send(player, "battle.invalid-arena"); }
            abort(match, "No allowed-biome arena found (" + match.arenaLoadFailures + " chunk load failures, "
                + match.arenaBiomeRejections + " rejected locations). Check the arena world and bounds."); return;
        }
        double borderSize = plugin.getConfig().getDouble("battles.starting-border-size", 160.0);
        int edgeBuffer = Math.max(0, plugin.getConfig().getInt("battles.arena-edge-buffer", 8));
        int radius = (int) Math.ceil(borderSize / 2.0) + edgeBuffer + 1;
        int stride = (((radius >> 4) - ((-radius) >> 4)) + 1) * 16;
        long furthest = Math.max(Math.max(Math.abs((long) minX), Math.abs((long) maxX)),
            Math.max(Math.abs((long) minZ), Math.abs((long) maxZ)));
        long maxRing = furthest / stride + 1;
        long side = maxRing * 2 + 1;
        long maxIndex = side * side;
        ArenaFootprint footprint = null;
        int x = 0, z = 0;
        while (match.arenaSearchIndex < maxIndex) {
            long[] grid = spiralPoint(match.arenaSearchIndex++);
            long candidateX = grid[0] * stride, candidateZ = grid[1] * stride;
            if (candidateX < minX || candidateX > maxX || candidateZ < minZ || candidateZ > maxZ) continue;
            ArenaFootprint candidate = arenaFootprint(world.getUID(), (int) candidateX, (int) candidateZ, radius);
            ArenaUsage recent = recentlyUsedArenas.get(world.getUID());
            if (used.overlaps(candidate) || recent != null && recent.overlaps(candidate)
                || claimedArenas.values().stream().anyMatch(candidate::overlaps)) continue;
            x = (int) candidateX; z = (int) candidateZ; footprint = candidate;
            break;
        }
        if (footprint == null) {
            abort(match, "No eligible unused arena location could be found within the configured bounds."); return;
        }
        long chunkCount = (long) (footprint.maxChunkX - footprint.minChunkX + 1) * (footprint.maxChunkZ - footprint.minChunkZ + 1);
        int maxChunks = Math.max(16, plugin.getConfig().getInt("battles.arena-max-chunks-per-candidate", 256));
        if (chunkCount > maxChunks) { abort(match, "The configured battle arena is too large to validate safely."); return; }
        claimedArenas.put(match, footprint);
        final ArenaFootprint selectedFootprint = footprint;
        final int centerX = x, centerZ = z;
        recentlyUsedArenas.computeIfAbsent(world.getUID(), id -> new ArenaUsage(id, List.of())).add(selectedFootprint);
        teams.recordArena(UUID.randomUUID(), world, centerX + 0.5, centerZ + 0.5,
            new TeamService.ArenaChunks(selectedFootprint.minChunkX, selectedFootprint.maxChunkX,
                selectedFootprint.minChunkZ, selectedFootprint.maxChunkZ)).whenComplete((unused, databaseError) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (match.finished) return;
            if (databaseError != null) {
                plugin.getLogger().severe("Could not reserve battle arena: " + databaseError.getMessage());
                abort(match, "Could not reserve an arena in storage.");
                return;
            }
            loadArenaCandidate(match, world, used, remainingAttempts, selectedFootprint, centerX, centerZ, borderSize, edgeBuffer);
        }));
    }

    private void loadArenaCandidate(Match match, World world, ArenaUsage used, int remainingAttempts,
                                    ArenaFootprint footprint, int centerX, int centerZ, double borderSize, int edgeBuffer) {
        boolean generateMissing = plugin.getConfig().getBoolean("battles.arena-generate-missing-chunks", true);
        int centerChunkX = centerX >> 4, centerChunkZ = centerZ >> 4;
        loadArenaChunk(match, world, centerChunkX, centerChunkZ, generateMissing).whenComplete((centerChunk, centerError) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (match.finished) return;
            if (centerError != null || centerChunk == null) {
                rejectArenaCandidate(match, world, used, remainingAttempts, true);
                return;
            }
            if (!allowedArenaBiome(world, centerX, centerZ)) {
                rejectArenaCandidate(match, world, used, remainingAttempts, false);
                return;
            }
            loadArenaFootprint(match, world, used, remainingAttempts, footprint, centerX, centerZ,
                centerChunkX, centerChunkZ, borderSize, edgeBuffer, generateMissing);
        }));
    }

    private void loadArenaFootprint(Match match, World world, ArenaUsage used, int remainingAttempts,
                                    ArenaFootprint footprint, int centerX, int centerZ, int centerChunkX, int centerChunkZ,
                                    double borderSize, int edgeBuffer, boolean generateMissing) {
        List<java.util.concurrent.CompletableFuture<Chunk>> chunks = new ArrayList<>();
        for (int chunkX = footprint.minChunkX; chunkX <= footprint.maxChunkX; chunkX++) {
            for (int chunkZ = footprint.minChunkZ; chunkZ <= footprint.maxChunkZ; chunkZ++) {
                if (chunkX == centerChunkX && chunkZ == centerChunkZ) continue;
                chunks.add(loadArenaChunk(match, world, chunkX, chunkZ, generateMissing));
            }
        }
        java.util.concurrent.CompletableFuture.allOf(chunks.toArray(java.util.concurrent.CompletableFuture[]::new)).whenComplete((ignored, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (match.finished) return;
            if (error != null || chunks.stream().anyMatch(chunk -> chunk.getNow(null) == null)
                || !allArenaChunksLoaded(world, footprint)) {
                rejectArenaCandidate(match, world, used, remainingAttempts, true);
                return;
            }
            if (!insideWorldBorder(world, centerX, centerZ, borderSize, edgeBuffer)) {
                rejectArenaCandidate(match, world, used, remainingAttempts, false);
                return;
            }
            int y = world.getHighestBlockYAt(centerX, centerZ, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            Location center = new Location(world, centerX + 0.5, y + 1.1, centerZ + 0.5);
            match.world = world; match.center = center;
            beginCountdown(match);
        }));
    }

    private java.util.concurrent.CompletableFuture<Chunk> loadArenaChunk(Match match, World world, int chunkX, int chunkZ, boolean generateMissing) {
        return world.getChunkAtAsync(chunkX, chunkZ, generateMissing, true).thenApply(chunk -> {
            if (chunk != null && !match.finished) {
                world.addPluginChunkTicket(chunkX, chunkZ, plugin);
                match.ticketWorld = world;
                match.ticketedChunks.add(new ChunkCell(chunkX, chunkZ));
            }
            return chunk;
        });
    }

    private boolean allArenaChunksLoaded(World world, ArenaFootprint footprint) {
        for (int x = footprint.minChunkX; x <= footprint.maxChunkX; x++)
            for (int z = footprint.minChunkZ; z <= footprint.maxChunkZ; z++)
                if (!world.isChunkLoaded(x, z)) return false;
        return true;
    }

    private void rejectArenaCandidate(Match match, World world, ArenaUsage used, int remainingAttempts, boolean loadFailed) {
        if (loadFailed) match.arenaLoadFailures++;
        else match.arenaBiomeRejections++;
        releaseArenaTickets(match);
        claimedArenas.remove(match);
        selectArenaAsync(match, world, used, remainingAttempts - 1);
    }

    private void releaseArenaTickets(Match match) {
        World world = match.ticketWorld;
        if (world != null) for (ChunkCell chunk : match.ticketedChunks)
            world.removePluginChunkTicket(chunk.x, chunk.z, plugin);
        match.ticketedChunks.clear();
        match.ticketWorld = null;
    }

    private static ArenaFootprint arenaFootprint(UUID world, int x, int z, int radius) {
        return new ArenaFootprint(world, (x - radius) >> 4, (x + radius) >> 4,
            (z - radius) >> 4, (z + radius) >> 4);
    }

    // Ring zero is 0,0. Subsequent rings walk adjoining grid cells clockwise.
    private static long[] spiralPoint(long index) {
        if (index == 0) return new long[]{0, 0};
        long ring = (long) Math.ceil((Math.sqrt(index + 1) - 1) / 2);
        long offset = index - (2 * ring - 1) * (2 * ring - 1);
        if (offset < 2 * ring) return new long[]{ring, 1 - ring + offset};
        if (offset < 4 * ring) return new long[]{ring - 1 - (offset - 2 * ring), ring};
        if (offset < 6 * ring) return new long[]{-ring, ring - 1 - (offset - 4 * ring)};
        return new long[]{-ring + 1 + (offset - 6 * ring), -ring};
    }

    private boolean insideWorldBorder(World world, int centerX, int centerZ, double borderSize, int edgeBuffer) {
        int radius = (int) Math.ceil(borderSize / 2.0) + edgeBuffer;
        WorldBorder worldBorder = world.getWorldBorder();
        int y = world.getMinHeight() + 1;
        return worldBorder.isInside(new Location(world, centerX - radius + 0.5, y, centerZ - radius + 0.5))
            && worldBorder.isInside(new Location(world, centerX + radius + 0.5, y, centerZ - radius + 0.5))
            && worldBorder.isInside(new Location(world, centerX - radius + 0.5, y, centerZ + radius + 0.5))
            && worldBorder.isInside(new Location(world, centerX + radius + 0.5, y, centerZ + radius + 0.5));
    }

    private boolean allowedArenaBiome(World world, int x, int z) {
        int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        String biome = world.getBiome(x, y, z).getKey().getKey().toUpperCase(Locale.ROOT);
        return !biome.contains("OCEAN") && !biome.contains("RIVER") && !biome.contains("SWAMP");
    }

    private void beginCountdown(Match match) {
        match.status = MatchStatus.PREPARING;
        match.startedAt = System.currentTimeMillis();
        double size = plugin.getConfig().getDouble("battles.starting-border-size", 160.0);
        match.border = Bukkit.createWorldBorder();
        match.border.setCenter(match.center.getX(), match.center.getZ()); match.border.setSize(size); match.border.setDamageBuffer(0); match.border.setDamageAmount(0); match.border.setWarningDistance(8); match.border.setWarningTimeTicks(160);
        int teamIndex = 0;
        for (Team team : List.of(match.teamA, match.teamB)) {
            List<UUID> members = match.participants.stream().filter(id -> teamFor(match, id) != null && teamFor(match, id).id().equals(team.id())).toList();
            double baseAngle = teamIndex++ == 0 ? 0 : Math.PI;
            for (int i = 0; i < members.size(); i++) {
                UUID id = members.get(i); Player player = Bukkit.getPlayer(id);
                if (player == null) { abort(match, "A selected participant disconnected before battle start."); return; }
                PlayerState state = new PlayerState(player.getLocation().clone(), player.getGameMode(), player.getAllowFlight(), player.isFlying(), player.getWorldBorder(), player.getHealth(), player.getFoodLevel(), player.getSaturation(), player.getFireTicks(), player.getFallDistance());
                match.states.put(id, state); recovery.save(id, state.location);
                double angle = baseAngle + (i - (members.size() - 1) / 2.0) * 0.22;
                double edgeBuffer = Math.max(0, plugin.getConfig().getInt("battles.arena-edge-buffer", 8));
                double radius = Math.max(1, Math.min(size * 0.42, size / 2.0 - edgeBuffer - 2));
                double spawnX = match.center.getX() + Math.cos(angle) * radius;
                double spawnZ = match.center.getZ() + Math.sin(angle) * radius;
                int surfaceY = match.world.getHighestBlockYAt((int) Math.floor(spawnX), (int) Math.floor(spawnZ), HeightMap.MOTION_BLOCKING_NO_LEAVES);
                Location spawn = new Location(match.world, spawnX, surfaceY + 1.1, spawnZ);
                spawn.setDirection(match.center.toVector().subtract(spawn.toVector()));
                player.setGameMode(GameMode.SURVIVAL);
                player.setFallDistance(0);
                if (!teleport(player, spawn)) { abort(match, "Could not teleport a participant into the arena."); return; }
                applyBattleBorder(match, player);
            }
        }
        int countdown = Math.max(0, plugin.getConfig().getInt("battles.starting-countdown-seconds", 10));
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) {
                messages.send(player, "battle.battle-start", Map.of("opponent", opponent(match, teamFor(match, id)).name()));
                player.sendTitle(messages.raw("battle.title"), messages.text("battle.countdown-subtitle", Map.of("seconds", countdown)), 0, Math.max(20, countdown * 20), 10);
            }
        }
        if (countdown > 0) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (!match.finished && match.status == MatchStatus.PREPARING) { match.status = MatchStatus.ACTIVE; match.combatStartedAt = System.currentTimeMillis(); } }, countdown * TICKS_PER_SECOND);
        } else {
            match.status = MatchStatus.ACTIVE;
            match.combatStartedAt = System.currentTimeMillis();
        }
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
    }

    private void tickMatch(Match match, long now) {
        if (match.finished) return;
        if (match.status == MatchStatus.PREPARING && !match.rosterRequired.isEmpty() && match.rosterDeadline > 0 && now >= match.rosterDeadline) {
            abort(match, "The battle roster was not selected in time.");
            return;
        }
        if (match.status == MatchStatus.PREPARING && match.combatStartedAt == 0 && match.center != null) return;
        if (match.status == MatchStatus.ACTIVE) {
            if (match.drawVote != null && now >= match.drawVote.expiresAt) invalidateDrawVote(match);
            int disconnectGrace = Math.max(0, plugin.getConfig().getInt("battles.disconnect-grace-seconds", 60));
            for (var entry : new ArrayList<>(match.disconnected.entrySet())) {
                if (now - entry.getValue() >= disconnectGrace * 1000L) {
                    match.eliminated.add(entry.getKey()); match.disconnected.remove(entry.getKey());
                    invalidateDrawVote(match);
                }
            }
            long glowAfter = Math.max(0, plugin.getConfig().getLong("battles.glow-after-seconds", 180));
            long shrinkAfter = Math.max(glowAfter + 1, plugin.getConfig().getLong("battles.border-shrink-after-seconds", 300));
            if (match.combatStartedAt > 0 && !match.glowTriggered && now - match.combatStartedAt >= glowAfter * 1000L) {
                match.glowTriggered = true;
                for (UUID id : match.participants) { Player p = Bukkit.getPlayer(id); if (p != null && !match.eliminated.contains(id)) { p.setGlowing(true); messages.send(p, "battle.glowing"); } }
            }
            if (match.combatStartedAt > 0 && !match.borderShrinking && now - match.combatStartedAt >= shrinkAfter * 1000L) {
                match.borderShrinking = true;
                long duration = Math.min(Integer.MAX_VALUE / TICKS_PER_SECOND,
                    Math.max(1, plugin.getConfig().getLong("battles.border-shrink-duration-seconds", 300)));
                if (match.border != null) match.border.changeSize(1.0, duration * TICKS_PER_SECOND);
                for (UUID id : match.participants) { Player p = Bukkit.getPlayer(id); if (p != null) messages.send(p, "battle.border-shrinking"); }
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (match.finished || match.status != MatchStatus.ACTIVE) return;
                    Team winner = remainingTeam(match);
                    if (winner != null) finishMatch(match, winner);
                    else {
                        for (UUID id : match.participants) {
                            Player player = Bukkit.getPlayer(id);
                            if (player != null && !match.eliminated.contains(id)) player.setHealth(0);
                        }
                        Bukkit.getScheduler().runTask(plugin, () -> checkVictory(match));
                    }
                }, duration * TICKS_PER_SECOND);
            }
            tickBorderDamage(match, now);
            Team winner = remainingTeam(match);
            if (winner != null) finishMatch(match, winner);
            else if (alive(match, match.teamA).isEmpty() && alive(match, match.teamB).isEmpty()) finishMatch(match, null);
        } else if (match.status == MatchStatus.LOOT && now >= match.lootEndsAt) {
            endLoot(match);
        }
    }

    private void tickBorderDamage(Match match, long now) {
        if (match.border == null || match.world == null) return;
        long interval = Math.max(1, plugin.getConfig().getLong("battles.border-damage.interval-seconds", 5)) * 1000L;
        long increaseEvery = Math.max(1, plugin.getConfig().getLong("battles.border-damage.increase-every-seconds", 15)) * 1000L;
        double starting = Math.max(0.5, plugin.getConfig().getDouble("battles.border-damage.starting-damage", 1.0));
        double increase = Math.max(0, plugin.getConfig().getDouble("battles.border-damage.increase-amount", 1.0));
        double maximum = Math.max(starting, plugin.getConfig().getDouble("battles.border-damage.max-damage", 10.0));
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            if (player == null || !player.isOnline() || player.isDead() || match.eliminated.contains(id)
                || !player.getWorld().equals(match.world) || match.border.isInside(player.getLocation())) {
                match.outsideSince.remove(id);
                match.lastBorderDamage.remove(id);
                continue;
            }
            long outsideSince = match.outsideSince.computeIfAbsent(id, ignored -> now);
            long lastDamage = match.lastBorderDamage.computeIfAbsent(id, ignored -> now);
            if (now - lastDamage < interval) continue;
            match.lastBorderDamage.put(id, now);
            double damage = Math.min(maximum, starting + ((now - outsideSince) / increaseEvery) * increase);
            player.damage(damage);
        }
    }

    private void finishMatch(Match match, Team winner) {
        if (match.finished || match.status == MatchStatus.LOOT || match.status == MatchStatus.RESTORING) return;
        match.drawVote = null;
        match.outsideSince.clear();
        match.lastBorderDamage.clear();
        match.status = MatchStatus.LOOT;
        match.winner = winner;
        long endedAt = System.currentTimeMillis();
        match.endedAt = endedAt;
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id);
            Team memberSide = teamFor(match, id);
            if (player == null || memberSide == null) continue;
            String otherSide = opponent(match, memberSide).name();
            if (winner == null) messages.send(player, match.solo ? "battle.solo-draw" : "battle.battle-draw", Map.of());
            else if (memberSide.id().equals(winner.id())) {
                messages.send(player, match.solo ? "battle.solo-win" : "battle.loot", Map.of("opponent", otherSide, "seconds", plugin.getConfig().getInt("battles.loot-duration-seconds", 60)));
            } else {
                messages.send(player, match.solo ? "battle.solo-loss" : "battle.eliminated", Map.of("opponent", otherSide));
                PlayerState state = match.states.get(id);
                if (state != null) returnPlayerWhenReady(match, player, state, false, 0);
            }
        }
        long window = plugin.getConfig().getLong("competitive.repeat-match-window-hours", 24) * 3600_000L;
        if (match.solo) {
            UUID playerA = match.teamA.owner(), playerB = match.teamB.owner();
            UUID winnerId = winner == null ? null : winner.owner();
            if (match.ranked && winner != null && competitiveSoloEnabled()) {
                teams.repeatedSoloMatches(playerA, playerB, endedAt - window).whenComplete((repeatCount, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null) { plugin.getLogger().warning("Could not read repeat duel count: " + error.getMessage()); return; }
                    int[] deltas = ratingDelta(match, winner, repeatCount);
                    saveSoloResult(match, winnerId, deltas[0], deltas[1], endedAt);
                }));
            } else saveSoloResult(match, winnerId, 0, 0, endedAt);
        } else {
            if (match.ranked && winner != null && competitiveTeamEnabled()) {
                teams.repeatedMatches(match.teamA.id(), match.teamB.id(), endedAt - window).whenComplete((repeatCount, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null) { plugin.getLogger().warning("Could not read repeat-match count: " + error.getMessage()); return; }
                    int[] deltas = ratingDelta(match, winner, repeatCount);
                    saveTeamResult(match, winner, deltas[0], deltas[1], endedAt);
                }));
            } else saveTeamResult(match, winner, 0, 0, endedAt);
        }
        if (winner == null) { match.lootEndsAt = endedAt; endLoot(match); }
        else {
            int lootSeconds = Math.max(0, plugin.getConfig().getInt("battles.loot-duration-seconds", 60));
            match.lootEndsAt = endedAt + lootSeconds * 1000L;
            if (lootSeconds == 0) endLoot(match);
        }
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
        if (match.solo) for (UUID id : match.participants) { Player player = Bukkit.getPlayer(id); if (player != null) refreshSoloMenu(player); }
    }

    private void saveSoloResult(Match match, UUID winnerId, int deltaA, int deltaB, long endedAt) {
        UUID playerA = match.teamA.owner(), playerB = match.teamB.owner();
        teams.updateSoloMatchResult(playerA, playerB, winnerId, deltaA, deltaB, match.ranked, match.startedAt, endedAt, match.id).whenComplete((ignored, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (error != null) { plugin.getLogger().severe("Could not save solo duel result: " + error.getMessage()); return; }
            if (!match.ranked || winnerId == null) return;
            for (UUID id : match.participants) {
                Player player = Bukkit.getPlayer(id); Team side = teamFor(match, id);
                if (player == null || side == null) continue;
                int points = side.id().equals(match.teamA.id()) ? deltaA : deltaB;
                messages.send(player, "battle.rating-change", Map.of("color", points >= 0 ? "&a" : "&c", "points", points >= 0 ? "+" + points : Integer.toString(points)));
            }
        }));
    }

    private void saveTeamResult(Match match, Team winner, int deltaA, int deltaB, long endedAt) {
        teams.updateMatchResult(match.teamA, match.teamB, winner, match.ranked, deltaA, deltaB, match.battleSize, match.startedAt, endedAt, match.id)
            .whenComplete((ignored, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
                if (error != null) { plugin.getLogger().warning("Could not save team battle result: " + error.getMessage()); return; }
                if (!match.ranked || winner == null || !competitiveTeamEnabled()) return;
                for (UUID id : match.participants) {
                    Player player = Bukkit.getPlayer(id); Team side = teamFor(match, id);
                    if (player == null || side == null) continue;
                    int points = side.id().equals(match.teamA.id()) ? deltaA : deltaB;
                    messages.send(player, "battle.rating-change", Map.of("color", points >= 0 ? "&a" : "&c", "points", points >= 0 ? "+" + points : Integer.toString(points)));
                }
            }));
    }

    private int[] ratingDelta(Match match, Team winner, int repeats) {
        double k = Math.max(1, plugin.getConfig().getDouble("battles.points.rating-k", plugin.getConfig().getDouble("competitive.rating-k", 32)));
        double expectedWinner = 1.0 / (1.0 + Math.pow(10.0, (losingTeam(match, winner).points() - winner.points()) / 400.0));
        double minMultiplier = Math.max(0.0, Math.min(1.0, plugin.getConfig().getDouble("competitive.repeat-match-dampening", 0.15)));
        double multiplier = Math.max(minMultiplier, 1.0 / (1.0 + Math.max(0, repeats) * 0.5));
        int gain = Math.max(1, (int) Math.round(k * (1.0 - expectedWinner) * multiplier));
        if (winner.id().equals(match.teamA.id())) return new int[]{gain, -Math.min(match.teamB.points(), gain)};
        return new int[]{-Math.min(match.teamA.points(), gain), gain};
    }

    private Team losingTeam(Match match, Team winner) { return winner.id().equals(match.teamA.id()) ? match.teamB : match.teamA; }

    private void endLoot(Match match) {
        if (match.finished) return;
        match.status = MatchStatus.RESTORING;
        for (UUID id : match.participants) {
            Player player = Bukkit.getPlayer(id); PlayerState state = match.states.get(id);
            if (player != null && state != null) returnPlayerWhenReady(match, player, state, true, 0);
            else if (state != null) recovery.save(id, state.location);
        }
        restoreBlocksBatch(match, 0);
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
    }

    private void restoreBlocksBatch(Match match, int offset) {
        List<BlockState> states = new ArrayList<>(match.originalBlocks.values());
        int end = Math.min(states.size(), offset + 1000);
        for (int i = offset; i < end; i++) restoreState(states.get(i));
        if (end < states.size()) Bukkit.getScheduler().runTask(plugin, () -> restoreBlocksBatch(match, end));
        else { match.originalBlocks.clear(); release(match); }
    }

    private void restoreBlocksImmediately(Match match) {
        for (BlockState state : match.originalBlocks.values()) restoreState(state);
        match.originalBlocks.clear();
    }

    private void restoreState(BlockState state) {
        try {
            Block block = state.getBlock();
            block.setBlockData(state.getBlockData(), false);
            state.update(true, false);
        } catch (RuntimeException exception) { plugin.getLogger().warning("Could not restore battle block: " + exception.getMessage()); }
    }

    private void release(Match match) {
        match.finished = true;
        releaseArenaTickets(match);
        activeMatches.remove(match);
        byTeam.remove(match.teamA.id(), match); byTeam.remove(match.teamB.id(), match);
        for (UUID id : new HashSet<>(byPlayer.keySet())) if (byPlayer.get(id) == match) byPlayer.remove(id);
        claimedArenas.remove(match);
        refreshOpenMenus(match.teamA.id()); refreshOpenMenus(match.teamB.id());
    }

    private void abort(Match match, String reason) {
        if (match.finished) return;
        match.finished = true;
        for (UUID id : new HashSet<>(match.candidates.values().stream().flatMap(Collection::stream).map(Player::getUniqueId).toList())) {
            Player player = Bukkit.getPlayer(id); PlayerState state = match.states.get(id);
            if (player != null && state != null) returnPlayerWhenReady(match, player, state, false, 0);
            else if (state != null) recovery.save(id, state.location);
            else recovery.clear(id);
            if (player != null) messages.send(player, "battle.cancelled", Map.of("reason", reason));
        }
        restoreBlocksImmediately(match);
        release(match);
    }

    private boolean returnPlayer(Match match, Player player, PlayerState state, boolean restoreHealth) {
        if (player.isDead()) return false; // Respawn must complete before a return teleport can succeed.
        teleports.add(player.getUniqueId());
        try {
            player.leaveVehicle();
            player.eject();
            if (state.location.getWorld() == null || !player.teleport(state.location, TeleportCause.PLUGIN)) {
                plugin.getLogger().warning("Could not return " + player.getName() + " from battle; recovery location retained.");
                return false;
            }
            player.setWorldBorder(state.border);
            player.setGameMode(state.gameMode);
            player.setAllowFlight(state.allowFlight);
            if (state.allowFlight) player.setFlying(state.flying);
            player.setFallDistance(0);
            if (restoreHealth) { player.setHealth(Math.min(player.getMaxHealth(), state.health)); player.setFoodLevel(state.food); player.setSaturation(state.saturation); player.setFireTicks(state.fireTicks); }
            player.setGlowing(false);
            recovery.clear(player.getUniqueId());
            match.states.remove(player.getUniqueId());
            return true;
        } finally { teleports.remove(player.getUniqueId()); }
    }

    private void returnPlayerWhenReady(Match match, Player player, PlayerState state, boolean announce, int attempt) {
        UUID id = player.getUniqueId();
        if (!player.isOnline() || player.isDead() || match.states.get(id) != state) return;
        if (attempt >= 3) {
            plugin.getLogger().warning("Could not return " + player.getName() + " after repeated attempts; recovery location retained.");
            return;
        }
        World destinationWorld = state.location.getWorld();
        if (destinationWorld == null) {
            plugin.getLogger().warning("Could not return " + player.getName() + ": previous world is unloaded.");
            return;
        }
        int chunkX = state.location.getBlockX() >> 4, chunkZ = state.location.getBlockZ() >> 4;
        if (!destinationWorld.isChunkLoaded(chunkX, chunkZ)) {
            destinationWorld.getChunkAtAsync(chunkX, chunkZ, true, true).whenComplete((chunk, error) -> {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null || chunk == null) {
                        plugin.getLogger().warning("Could not load return chunk for " + player.getName() + ".");
                        Bukkit.getScheduler().runTaskLater(plugin, () -> returnPlayerWhenReady(match, player, state, announce, attempt + 1), TICKS_PER_SECOND);
                    } else returnPlayerWhenReady(match, player, state, announce, attempt + 1);
                });
            });
            return;
        }
        if (returnPlayer(match, player, state, false)) {
            if (announce) messages.send(player, "battle.battle-end");
        } else Bukkit.getScheduler().runTaskLater(plugin,
            () -> returnPlayerWhenReady(match, player, state, announce, attempt + 1), TICKS_PER_SECOND);
    }

    private boolean teleport(Player player, Location destination) {
        teleports.add(player.getUniqueId());
        try { return player.teleport(destination, TeleportCause.PLUGIN); } finally { teleports.remove(player.getUniqueId()); }
    }

    private void applyBattleBorder(Match match, Player player) {
        player.setWorldBorder(match.border);
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!match.finished && byPlayer.get(player.getUniqueId()) == match && player.isOnline()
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

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        Match match = byPlayer.get(event.getEntity().getUniqueId());
        if (match == null || match.status != MatchStatus.ACTIVE) return;
        if (event.getEntity().getOpenInventory().getTopInventory().getHolder() instanceof ForfeitMenu) event.getEntity().closeInventory();
        match.eliminated.add(event.getEntity().getUniqueId());
        match.disconnected.remove(event.getEntity().getUniqueId());
        invalidateDrawVote(match);
        Bukkit.getScheduler().runTask(plugin, () -> checkVictory(match));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Match match = byPlayer.get(id);
        PlayerState state = match != null && match.eliminated.contains(id) ? match.states.get(id) : null;
        Location destination = state == null ? recovery.peek(id) : state.location;
        if (destination == null) return;
        event.setRespawnLocation(destination);
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = event.getPlayer();
            if (!player.isOnline() || player.isDead()) return;
            if (state != null) returnPlayerWhenReady(match, player, state, false, 0);
            else returnRecoveredPlayerWhenReady(player, destination, 0);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        Match match = byPlayer.get(playerId);
        if (match == null) return;
        if (match.status == MatchStatus.PREPARING) { abort(match, "A participant disconnected during preparation."); return; }
        if (match.status == MatchStatus.ACTIVE) {
            if (match.drawVote != null && match.drawVote.proposer.equals(playerId)) invalidateDrawVote(match);
            if (plugin.getConfig().getInt("battles.disconnect-grace-seconds", 60) <= 0) { match.eliminated.add(playerId); invalidateDrawVote(match); checkVictory(match); }
            else { match.disconnected.put(playerId, System.currentTimeMillis()); }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Match match = byPlayer.get(player.getUniqueId());
            if (match != null && match.status == MatchStatus.ACTIVE && !match.eliminated.contains(player.getUniqueId())) {
                match.disconnected.remove(player.getUniqueId());
                if (!player.getWorld().equals(match.world) && !teleport(player, match.center.clone())) {
                    plugin.getLogger().warning("Could not return " + player.getName() + " to the active battle.");
                    return;
                }
                applyBattleBorder(match, player);
                if (match.drawVote != null && System.currentTimeMillis() < match.drawVote.expiresAt)
                    sendDrawRequest(player, match.drawVote);
            } else recoverIfNeeded(player);
        }, 1L);
    }

    private void recoverIfNeeded(Player player) {
        Location location = recovery.peek(player.getUniqueId());
        if (location != null) Bukkit.getScheduler().runTask(plugin, () -> {
            Match active = byPlayer.get(player.getUniqueId());
            if (player.isOnline() && !player.isDead() && (active == null || active.status == MatchStatus.LOOT || active.status == MatchStatus.RESTORING))
                returnRecoveredPlayerWhenReady(player, location, 0);
        });
    }

    private void returnRecoveredPlayerWhenReady(Player player, Location location, int attempt) {
        Location saved = recovery.peek(player.getUniqueId());
        if (!player.isOnline() || player.isDead() || saved == null || !saved.equals(location)) return;
        if (attempt >= 3) {
            plugin.getLogger().warning("Could not recover " + player.getName() + " after repeated attempts; recovery location retained.");
            return;
        }
        World world = location.getWorld();
        if (world == null) return;
        int chunkX = location.getBlockX() >> 4, chunkZ = location.getBlockZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            world.getChunkAtAsync(chunkX, chunkZ, true, true).whenComplete((chunk, error) -> {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null || chunk == null) plugin.getLogger().warning("Could not load recovery chunk for " + player.getName() + ".");
                    returnRecoveredPlayerWhenReady(player, location, attempt + 1);
                });
            });
            return;
        }
        if (!returnRecoveredPlayer(player, location)) Bukkit.getScheduler().runTaskLater(plugin,
            () -> returnRecoveredPlayerWhenReady(player, location, attempt + 1), TICKS_PER_SECOND);
    }

    private boolean returnRecoveredPlayer(Player player, Location location) {
        player.leaveVehicle();
        player.eject();
        if (teleport(player, location)) {
            player.setWorldBorder(null);
            player.setGlowing(false);
            recovery.clear(player.getUniqueId());
            Match match = byPlayer.get(player.getUniqueId());
            if (match != null && (match.status == MatchStatus.LOOT || match.status == MatchStatus.RESTORING))
                match.states.remove(player.getUniqueId());
            return true;
        }
        plugin.getLogger().warning("Could not recover " + player.getName() + " to their previous location.");
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Match match = byPlayer.get(event.getPlayer().getUniqueId());
        if (match == null) {
            if (event.getTo() != null && matchAt(event.getTo()) != null) event.setCancelled(true);
            return;
        }
        if (!match.participants.contains(event.getPlayer().getUniqueId())) {
            if (event.getTo() != null && matchAt(event.getTo()) != null) event.setCancelled(true);
            return;
        }
        if (match.status == MatchStatus.ACTIVE && match.eliminated.contains(event.getPlayer().getUniqueId())) return;
        if (match.status == MatchStatus.LOOT && !isProtectedWinner(match, event.getPlayer())) return;
        if (match.world == null || match.center == null || !event.getPlayer().getWorld().equals(match.world) || (match.status != MatchStatus.PREPARING && match.status != MatchStatus.ACTIVE && match.status != MatchStatus.LOOT)) return;
        if (match.status == MatchStatus.PREPARING && match.combatStartedAt == 0 && (event.getTo().getBlockX() != event.getFrom().getBlockX() || event.getTo().getBlockY() != event.getFrom().getBlockY() || event.getTo().getBlockZ() != event.getFrom().getBlockZ())) { event.setCancelled(true); return; }
        if (!event.getTo().getWorld().equals(match.world)) { event.setCancelled(true); return; }
        if (match.border != null && match.border.isInside(event.getTo()) && match.status == MatchStatus.ACTIVE) {
            match.outsideSince.remove(event.getPlayer().getUniqueId());
            match.lastBorderDamage.remove(event.getPlayer().getUniqueId());
        }
        if (match.border != null && !match.border.isInside(event.getTo())
            && (match.border.isInside(event.getFrom()) || outsideDistance(match.border, event.getTo()) >= outsideDistance(match.border, event.getFrom()))) {
            event.setTo(event.getFrom());
            event.setCancelled(true);
        }
    }

    private double outsideDistance(WorldBorder border, Location location) {
        Location center = border.getCenter();
        double half = border.getSize() / 2.0;
        double x = Math.max(0, Math.abs(location.getX() - center.getX()) - half);
        double z = Math.max(0, Math.abs(location.getZ() - center.getZ()) - half);
        return x * x + z * z;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (teleports.contains(event.getPlayer().getUniqueId())) return;
        Match match = byPlayer.get(event.getPlayer().getUniqueId());
        if (match == null) {
            if (event.getTo() != null && matchAt(event.getTo()) != null) event.setCancelled(true);
            return;
        }
        if (!match.participants.contains(event.getPlayer().getUniqueId())) {
            if (event.getTo() != null && matchAt(event.getTo()) != null) event.setCancelled(true);
            return;
        }
        if (match.status == MatchStatus.ACTIVE && match.eliminated.contains(event.getPlayer().getUniqueId())) return;
        if (match.status == MatchStatus.LOOT && !isProtectedWinner(match, event.getPlayer())) return;
        if (match.world == null || match.center == null || !event.getPlayer().getWorld().equals(match.world) || (match.status != MatchStatus.PREPARING && match.status != MatchStatus.ACTIVE && match.status != MatchStatus.LOOT)) return;
        if (event.getTo() == null || !event.getTo().getWorld().equals(match.world) || (match.border != null && !match.border.isInside(event.getTo()))) event.setCancelled(true);
        else if (match.status == MatchStatus.ACTIVE && match.border != null) {
            match.outsideSince.remove(event.getPlayer().getUniqueId());
            match.lastBorderDamage.remove(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        Match match = byPlayer.get(victim.getUniqueId());
        Player attacker = event.getDamager() instanceof Player p ? p : event.getDamager() instanceof org.bukkit.entity.Projectile projectile && projectile.getShooter() instanceof Player p ? p : null;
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

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Match playerMatch = byPlayer.get(event.getPlayer().getUniqueId());
        Match arena = matchAt(event.getBlock().getLocation());
        if (arena != null && (arena != playerMatch || !arena.participants.contains(event.getPlayer().getUniqueId()))) { event.setCancelled(true); return; }
        Match match = playerMatch;
        if (match == null || !event.getBlock().getWorld().equals(match.world) || match.status != MatchStatus.ACTIVE && match.status != MatchStatus.LOOT) return;
        if (!insideArena(match, event.getBlock().getLocation())) { event.setCancelled(true); return; }
        if (!rememberBlock(match, event.getBlock(), event.getBlock().getState())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Match playerMatch = byPlayer.get(event.getPlayer().getUniqueId());
        Match arena = matchAt(event.getBlock().getLocation());
        if (arena != null && (arena != playerMatch || !arena.participants.contains(event.getPlayer().getUniqueId()))) { event.setCancelled(true); return; }
        Match match = playerMatch;
        if (match == null || !event.getBlock().getWorld().equals(match.world) || match.status != MatchStatus.ACTIVE && match.status != MatchStatus.LOOT) return;
        if (!insideArena(match, event.getBlock().getLocation())) { event.setCancelled(true); return; }
        if (!rememberBlock(match, event.getBlock(), event.getBlockReplacedState())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockFlow(BlockFromToEvent event) {
        Match from = matchAt(event.getBlock().getLocation());
        Match to = matchAt(event.getToBlock().getLocation());
        if (from == null && to == null) return;
        if (from == null || from != to || !canChangeArena(from, event.getToBlock().getLocation())) { event.setCancelled(true); return; }
        if (!rememberBlock(from, event.getToBlock(), event.getToBlock().getState())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPhysics(BlockPhysicsEvent event) {
        Match match = matchAt(event.getBlock().getLocation());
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
        return canChangeArena(match, block.getLocation()) && rememberBlock(match, block, block.getState());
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
        if (matchAt(event.getBlock().getLocation()) != match || !canChangeArena(match, event.getBlock().getLocation()) || !rememberBlock(match, event.getBlock(), event.getBlock().getState())) { event.setCancelled(true); return; }
        for (Block moved : blocks) {
            Block destination = moved.getRelative(retract ? event.getDirection().getOppositeFace() : event.getDirection());
            if (!canChangeArena(match, moved.getLocation()) || !canChangeArena(match, destination.getLocation())
                || !rememberBlock(match, moved, moved.getState()) || !rememberBlock(match, destination, destination.getState())) { event.setCancelled(true); return; }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplosion(BlockExplodeEvent event) {
        Match origin = matchAt(event.getBlock().getLocation());
        Iterator<Block> iterator = event.blockList().iterator();
        while (iterator.hasNext()) {
            Block block = iterator.next(); Match affected = matchAt(block.getLocation());
            if (affected == null) { if (origin != null) iterator.remove(); continue; }
            if (origin != affected || !canChangeArena(affected, block.getLocation()) || !rememberBlock(affected, block, block.getState())) iterator.remove();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplosion(EntityExplodeEvent event) {
        Match origin = matchAt(event.getLocation());
        Iterator<Block> iterator = event.blockList().iterator();
        while (iterator.hasNext()) {
            Block block = iterator.next(); Match affected = matchAt(block.getLocation());
            if (affected == null) { if (origin != null) iterator.remove(); continue; }
            if (origin != affected || !canChangeArena(affected, block.getLocation()) || !rememberBlock(affected, block, block.getState())) iterator.remove();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(org.bukkit.event.entity.EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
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
        for (Match match : new HashSet<>(activeMatches)) if (!match.finished && match.world != null && location.getWorld().equals(match.world) && insideArena(match, location)) return match;
        return null;
    }

    private boolean insideArena(Match match, Location location) {
        if (match.center == null || location.getWorld() == null || !location.getWorld().equals(match.world)) return false;
        double half = plugin.getConfig().getDouble("battles.starting-border-size", 160.0) / 2.0;
        return Math.abs(location.getX() - match.center.getX()) <= half && Math.abs(location.getZ() - match.center.getZ()) <= half;
    }

    private boolean isProtectedWinner(Match match, Player player) {
        if (match.status != MatchStatus.LOOT || match.winner == null || match.world == null || !player.getWorld().equals(match.world) || !insideArena(match, player.getLocation())) return false;
        Team side = teamFor(match, player.getUniqueId());
        return side != null && side.id().equals(match.winner.id()) && !match.eliminated.contains(player.getUniqueId());
    }

    private boolean isInBattleArea(Match match, Player player) {
        return match.world != null && player.getWorld().equals(match.world) && insideArena(match, player.getLocation());
    }

    private boolean rememberBlock(Match match, Block block, BlockState before) {
        if (match.originalBlocks.containsKey(block.getLocation())) return true;
        int limit = plugin.getConfig().getInt("battles.arena-block-change-limit", 100000);
        if (match.originalBlocks.size() >= limit) {
            match.rollbackLimitHit = true;
            return false;
        }
        match.originalBlocks.put(block.getLocation(), before);
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamageDuringPreparationOrLoot(org.bukkit.event.entity.EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        Match match = byPlayer.get(player.getUniqueId());
        if (match == null) return;
        if (match.status == MatchStatus.PREPARING) { event.setCancelled(true); return; }
        if ((match.status == MatchStatus.LOOT || match.status == MatchStatus.RESTORING) && isProtectedWinner(match, player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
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
            else if (slot == 53 && top.getItem(53) != null && top.getItem(53).getType() == Material.ARROW) openSoloHistory(player, menu.page + 1);
            else if (slot == 49) openSoloMain(player);
            return;
        }
        Team team = teams.byId(menu.teamId);
        if (team == null) return;
        switch (menu.type) {
            case MAIN -> {
                if (slot == 45 && menu.page > 0) openMain(player, team, menu.page - 1);
                else if (slot == 53) openMain(player, team, menu.page + 1);
                else if (slot == 47) {
                    if (status(team) == MatchStatus.IDLE) queue(team, player);
                    else if (status(team) == MatchStatus.QUEUED) cancelQueue(team, player);
                } else if (slot == 49) openHistory(player, team, 0);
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
                if (!team.hasPermission(player.getUniqueId())) { messages.send(player, "team.manager-required"); return; }
                PracticeRequest request = requestById(team, menu.requestId);
                if (request == null) { messages.send(player, "battle.no-request"); openMain(player, team, 0); return; }
                if (slot == 11) declineRequest(player, team, request);
                else if (slot == 15) acceptRequest(player, team, request);
            }
            case ROSTER_SELECT -> {
                Match match = matchesById(menu.matchId);
                if (match == null || !team.hasPermission(player.getUniqueId())) return;
                if (slot == 49) { confirmRoster(player, menu); return; }
                UUID candidate = menu.slotIds.get(slot);
                if (candidate != null) {
                    LinkedHashSet<UUID> selection = match.selections.get(team.id());
                    if (selection.contains(candidate)) selection.remove(candidate);
                    else if (selection.size() < match.battleSize) selection.add(candidate);
                    openRosterSelection(player, match, team);
                }
            }
            case HISTORY -> {
                if (slot == 45 && menu.page > 0) openHistory(player, team, menu.page - 1);
                else if (slot == 53 && top.getItem(53) != null && top.getItem(53).getType() == Material.ARROW) openHistory(player, team, menu.page + 1);
                else if (slot == 49) openMain(player, team, 0);
            }
            case ROSTER_VIEW -> { }
        }
    }

    @EventHandler
    public void onInventoryDrag(org.bukkit.event.inventory.InventoryDragEvent event) {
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
        if (onlineMembers(receiving).size() < minimum || onlineMembers(opponent).size() < minimum) { messages.send(player, "battle.opponent-invalid"); return; }
        removeRequest(receiving, request);
        player.closeInventory();
        startMatch(opponent, receiving, false, request);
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
            if (top.getHolder() instanceof BattleMenu menu && menu.teamId.equals(teamId) && menu.type == MenuType.MAIN) renderMain(top, menu, viewer);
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

    private List<Player> onlineMembers(Team team) {
        List<Player> online = new ArrayList<>();
        for (UUID member : team.members().keySet()) { Player player = Bukkit.getPlayer(member); if (player != null) online.add(player); }
        online.sort(Comparator.comparingInt(p -> team.role(p.getUniqueId()).ordinal()));
        return online;
    }

    private void closeSharedStorage(Team team) { onlineMembers(team).forEach(this::closeSharedStorage); }

    private void closeSharedStorage(Player player) {
        if (TeamService.isSharedStorage(player.getOpenInventory().getTopInventory())) player.closeInventory();
    }

    private String rankingText(Team team) {
        if (!competitiveTeamEnabled()) return "&8Disabled";
        return "&f#" + (teams.ranked().indexOf(team) + 1);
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
        item.setItemMeta(meta);
        return item;
    }

    private static ItemStack head(UUID owner, String name, List<String> lore) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        meta.setOwningPlayer(Bukkit.getOfflinePlayer(owner)); meta.setDisplayName(name); meta.setLore(lore);
        item.setItemMeta(meta);
        return item;
    }

    public enum MatchStatus { IDLE, QUEUED, PLAYER_BUSY, PREPARING, ACTIVE, LOOT, RESTORING }
    private enum MenuType { MAIN, CONFIRM, ROSTER_VIEW, ROSTER_SELECT, HISTORY, SOLO, SOLO_HISTORY }

    private final class BattleMenu implements InventoryHolder {
        private final MenuType type;
        private final UUID teamId;
        private final int page;
        private final UUID requestId;
        private final UUID matchId;
        private final int required;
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
        private final UUID proposer;
        private final Set<UUID> voters;
        private final Map<UUID, Boolean> votes = new HashMap<>();
        private final long expiresAt;
        private DrawVote(UUID proposer, Set<UUID> voters, long expiresAt) {
            this.proposer = proposer; this.voters = Set.copyOf(voters); this.expiresAt = expiresAt;
        }
    }

    private static final class PracticeRequest {
        private final UUID id, sourceTeam, targetTeam, requester;
        private final long expiresAt, createdAt;
        private PracticeRequest(UUID id, UUID sourceTeam, UUID targetTeam, UUID requester, long expiresAt) { this.id = id; this.sourceTeam = sourceTeam; this.targetTeam = targetTeam; this.requester = requester; this.expiresAt = expiresAt; this.createdAt = System.currentTimeMillis(); }
    }
    private record Queued(long queuedAt) {}
    private record ChunkCell(int x, int z) {}
    private record ArenaFootprint(UUID world, int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ) {
        private boolean overlaps(ArenaFootprint other) {
            return world.equals(other.world) && minChunkX <= other.maxChunkX && maxChunkX >= other.minChunkX
                && minChunkZ <= other.maxChunkZ && maxChunkZ >= other.minChunkZ;
        }
    }
    private static final class ArenaUsage {
        private static final int BUCKET_SIZE = 16;
        private final Map<Long, List<ArenaFootprint>> buckets = new HashMap<>();

        private ArenaUsage(UUID world, List<TeamService.ArenaChunks> areas) {
            for (TeamService.ArenaChunks area : areas) {
                ArenaFootprint footprint = new ArenaFootprint(world, area.minX(), area.maxX(), area.minZ(), area.maxZ());
                add(footprint);
            }
        }

        private void add(ArenaFootprint footprint) {
            for (int x = Math.floorDiv(footprint.minChunkX, BUCKET_SIZE); x <= Math.floorDiv(footprint.maxChunkX, BUCKET_SIZE); x++) {
                for (int z = Math.floorDiv(footprint.minChunkZ, BUCKET_SIZE); z <= Math.floorDiv(footprint.maxChunkZ, BUCKET_SIZE); z++)
                    buckets.computeIfAbsent(key(x, z), ignored -> new ArrayList<>()).add(footprint);
            }
        }

        private boolean overlaps(ArenaFootprint candidate) {
            for (int x = Math.floorDiv(candidate.minChunkX, BUCKET_SIZE); x <= Math.floorDiv(candidate.maxChunkX, BUCKET_SIZE); x++) {
                for (int z = Math.floorDiv(candidate.minChunkZ, BUCKET_SIZE); z <= Math.floorDiv(candidate.maxChunkZ, BUCKET_SIZE); z++) {
                    for (ArenaFootprint previous : buckets.getOrDefault(key(x, z), List.of()))
                        if (candidate.overlaps(previous)) return true;
                }
            }
            return false;
        }

        private static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }
    }
    private static final class PlayerState {
        private final Location location;
        private final GameMode gameMode;
        private final boolean allowFlight, flying;
        private final WorldBorder border;
        private final double health;
        private final int food, fireTicks;
        private final float saturation, fallDistance;
        private PlayerState(Location location, GameMode gameMode, boolean allowFlight, boolean flying, WorldBorder border, double health, int food, float saturation, int fireTicks, float fallDistance) {
            this.location = location; this.gameMode = gameMode; this.allowFlight = allowFlight; this.flying = flying; this.border = border; this.health = health; this.food = food; this.saturation = saturation; this.fireTicks = fireTicks; this.fallDistance = fallDistance;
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
        private final Map<UUID, Long> outsideSince = new HashMap<>();
        private final Map<UUID, Long> lastBorderDamage = new HashMap<>();
        private final Map<UUID, PlayerState> states = new HashMap<>();
        private final Map<Location, BlockState> originalBlocks = new LinkedHashMap<>();
        private final Set<ChunkCell> ticketedChunks = new HashSet<>();
        private MatchStatus status = MatchStatus.PREPARING;
        private World world;
        private World ticketWorld;
        private Location center;
        private WorldBorder border;
        private Team winner;
        private long startedAt, combatStartedAt, endedAt, lootEndsAt;
        private long nextDrawRequestAt;
        private DrawVote drawVote;
        private long rosterDeadline;
        private boolean glowTriggered, borderShrinking, rollbackLimitHit, finished;
        private boolean solo;
        private long arenaSearchIndex;
        private int arenaLoadFailures, arenaBiomeRejections;
        private Match(UUID id, Team teamA, Team teamB, boolean ranked, int battleSize, long startedAt) { this.id = id; this.teamA = teamA; this.teamB = teamB; this.teamIdA = teamA.id(); this.ranked = ranked; this.battleSize = battleSize; this.startedAt = startedAt; }
    }
}
