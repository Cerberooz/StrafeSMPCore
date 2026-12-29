package cerberooz.cerberooz.strafeSMPCore.battle;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountService;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsStore;
import cerberooz.cerberooz.strafeSMPCore.team.*;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitScheduler;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.lang.reflect.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Runs real BattleService decisions; server, disk, account transport and arena delivery are mocked.
 * Reflection exercises private transitions without adding test-only entry points to production code.
 * This is deliberately NOT a replacement for live Paper/client/FAWE integration tests. */
public final class BattleFlowVerification {
    private static int assertions;
    private static final class Fixture implements AutoCloseable {
        final StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        final TeamService teams = mock(TeamService.class);
        final TeamAllianceService alliances = mock(TeamAllianceService.class);
        final FriendlyFireRegions friendlyFireRegions = mock(FriendlyFireRegions.class);
        final Messages messages = mock(Messages.class);
        final AccountService accounts = mock(AccountService.class);
        final Database database = mock(Database.class);
        final PointsStore points = mock(PointsStore.class);
        final YamlConfiguration config = new YamlConfiguration();
        final Map<UUID, Player> online = new LinkedHashMap<>();
        final Map<UUID, Team> membership = new HashMap<>(), teamIds = new HashMap<>();
        final List<Runnable> callbacks = new ArrayList<>();
        final World world = mock(World.class);
        final BukkitScheduler scheduler = mock(BukkitScheduler.class);
        final MockedStatic<Bukkit> bukkit;
        final MockedConstruction<BattleRecovery> recovery;
        final MockedConstruction<ArenaCellService> arenas;
        final MockedConstruction<MatchTabs> tabs;
        final MockedConstruction<ItemStack> items;
        final MockedConstruction<QueueSettingsWriter> queueSettings;
        final MockedConstruction<MatchDeathBarrels> deathBarrels;
        final BattleService battles;

        Fixture() {
            config.set("battles.arena-world", "teambattles");
            when(plugin.getConfig()).thenReturn(config);
            when(plugin.getAccountService()).thenReturn(accounts);
            when(plugin.getFriendlyFireRegions()).thenReturn(friendlyFireRegions);
            when(plugin.getDatabase()).thenReturn(database);
            when(database.points()).thenReturn(points);
            when(points.remoteEnabled()).thenReturn(true);
            when(points.competitiveReady()).thenReturn(true);
            when(points.competitiveRegionConfigured()).thenReturn(true);
            when(points.configuredCompetitiveRegion()).thenReturn("AS");
            when(points.configuredRegionMatches(anyString())).thenReturn(true);
            when(points.checkCompetitiveRegions(anyCollection())).thenReturn(CompletableFuture.completedFuture(
                new PointsStore.CompetitiveRegionCheck("AS", Map.of())));
            when(points.authorizeCompetitiveMatch(any(UUID.class), anyCollection(), anyString(), any(UUID.class), any(UUID.class)))
                .thenReturn(CompletableFuture.completedFuture(
                new PointsStore.CompetitiveMatchClaim("AS", false)));
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(Logger.getLogger("BattleVerification"));
            when(plugin.getDataFolder()).thenReturn(new java.io.File("build/verification/battle-settings"));
            when(messages.raw(anyString())).thenAnswer(call -> call.getArgument(0));
            when(teams.byPlayer(any(UUID.class))).thenAnswer(call -> membership.get(call.getArgument(0)));
            when(teams.byId(any(UUID.class))).thenAnswer(call -> teamIds.get(call.getArgument(0)));
            when(teams.alliances()).thenReturn(alliances);
            when(teams.soloStats(any(UUID.class))).thenReturn(new TeamService.SoloStats(100, 0, 0));
            when(accounts.decision(any(UUID.class))).thenReturn(AccountService.AccountDecision.ALLOWED);
            // Disabled account transport still uses its authoritative cached decision for matchmaking.
            when(accounts.enabled()).thenReturn(false);
            when(world.getName()).thenReturn("world");
            when(teams.updateSoloMatchResult(any(), any(), any(), any(), anyBoolean(), anyLong(), anyLong(), any())).thenAnswer(call -> new CompletableFuture<MatchRating.Points>());
            when(teams.updateMatchResult(any(), any(), any(), anyBoolean(), any(), anyInt(), anyLong(), anyLong(), any())).thenAnswer(call -> new CompletableFuture<MatchRating.Points>());
            bukkit = mockStatic(Bukkit.class);
            bukkit.when(() -> Bukkit.getPlayer(any(UUID.class))).thenAnswer(call -> online.get(call.getArgument(0)));
            bukkit.when(Bukkit::getOnlinePlayers).thenAnswer(call -> online.values());
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            bukkit.when(() -> Bukkit.getWorld(anyString())).thenReturn(world);
            bukkit.when(() -> Bukkit.getOfflinePlayer(any(UUID.class))).thenAnswer(call -> {
                Player player = online.get(call.getArgument(0));
                return player == null ? mock(OfflinePlayer.class) : player;
            });
            bukkit.when(() -> Bukkit.createInventory(any(InventoryHolder.class), anyInt(), anyString())).thenAnswer(call -> {
                Inventory inventory = mock(Inventory.class);
                when(inventory.getHolder()).thenReturn(call.getArgument(0));
                when(inventory.getSize()).thenReturn(call.getArgument(1));
                Map<Integer, ItemStack> contents = new HashMap<>();
                when(inventory.getItem(anyInt())).thenAnswer(get -> contents.get(get.getArgument(0)));
                doAnswer(set -> { contents.put(set.getArgument(0), set.getArgument(1)); return null; }).when(inventory).setItem(anyInt(), any());
                doAnswer(clear -> { contents.clear(); return null; }).when(inventory).clear();
                return inventory;
            });
            when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
                call.<Runnable>getArgument(1).run(); return mock(org.bukkit.scheduler.BukkitTask.class);
            });
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
                callbacks.add(call.getArgument(1)); return mock(org.bukkit.scheduler.BukkitTask.class);
            });
            when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), anyLong())).thenAnswer(call -> {
                if ((long) call.getArgument(2) == 1L) callbacks.add(call.getArgument(1));
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });
            recovery = mockConstruction(BattleRecovery.class);
            arenas = mockConstruction(ArenaCellService.class, (arena, context) -> {
                when(arena.readyCount()).thenReturn(100);
                when(arena.acquire()).thenAnswer(call -> new CompletableFuture<ArenaCellService.CellLease>());
            });
            tabs = mockConstruction(MatchTabs.class);
            items = mockConstruction(ItemStack.class, (item, context) -> {
                when(item.getItemMeta()).thenReturn(mock(SkullMeta.class));
                when(item.clone()).thenReturn(item);
                if (!context.arguments().isEmpty() && context.arguments().getFirst() instanceof Material type)
                    when(item.getType()).thenReturn(type);
            });
            queueSettings = mockConstruction(QueueSettingsWriter.class);
            deathBarrels = mockConstruction(MatchDeathBarrels.class);
            battles = new BattleService(plugin, teams, messages);
        }

        Player player(String name) {
            UUID id = UUID.randomUUID();
            Player player = mock(Player.class);
            when(player.getUniqueId()).thenReturn(id); when(player.getName()).thenReturn(name);
            when(player.isOnline()).thenAnswer(call -> online.get(id) == player);
            when(player.getWorld()).thenReturn(world);
            when(player.getPlayerProfile()).thenReturn(mock(com.destroystokyo.paper.profile.PlayerProfile.class, RETURNS_DEEP_STUBS));
            when(player.getLocation()).thenAnswer(call -> new Location(world, 0, 70, 0));
            when(player.getOpenInventory()).thenReturn(mock(InventoryView.class, RETURNS_DEEP_STUBS));
            when(player.openInventory(any(Inventory.class))).thenAnswer(call -> {
                InventoryView view = mock(InventoryView.class); when(view.getTopInventory()).thenReturn(call.getArgument(0));
                when(player.getOpenInventory()).thenReturn(view); return view;
            });
            doAnswer(call -> { when(player.getOpenInventory()).thenReturn(mock(InventoryView.class, RETURNS_DEEP_STUBS)); return null; }).when(player).closeInventory();
            online.put(id, player); return player;
        }
        Team team(String name, Player... roster) {
            Team team = new Team(UUID.randomUUID(), name, name, roster[0].getUniqueId(), 100, 0, 0, false);
            for (Player player : roster) { team.addMember(player.getUniqueId(), player == roster[0] ? Team.Role.OWNER : Team.Role.MEMBER); membership.put(player.getUniqueId(), team); }
            teamIds.put(team.id(), team); return team;
        }
        void solo(Player player) { invoke(battles, "queueSolo", player); drain(); }
        void teamQueue(Team team, Player... roster) {
            map(battles, "queue").put(team.id(), construct("Queued", System.currentTimeMillis(), Arrays.stream(roster).map(Player::getUniqueId).toList()));
        }
        boolean start(Team a, Team b, boolean ranked, List<UUID> ra, List<UUID> rb) {
            return (boolean) invoke(battles, "startMatch", a, b, ranked, null, ra, rb);
        }
        List<UUID> ids(Player... players) { return Arrays.stream(players).map(Player::getUniqueId).toList(); }
        void drain() {
            int budget = 1000;
            while (!callbacks.isEmpty() && budget-- > 0) callbacks.removeFirst().run();
            if (budget <= 0) throw new AssertionError("Unbounded scheduler callback loop");
        }
        Object active(Player player) {
            Object match = map(battles, "byPlayer").get(player.getUniqueId());
            set(match, "status", BattleService.MatchStatus.ACTIVE); set(match, "combatStartedAt", System.currentTimeMillis());
            set(match, "world", world); set(match, "center", new Location(world, 0, 70, 0)); set(match, "arenaSize", 80D);
            return match;
        }
        @Override public void close() { deathBarrels.close(); queueSettings.close(); items.close(); tabs.close(); arenas.close(); recovery.close(); bukkit.close(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("scale")) { benchmark(); return; }
        spectatorRecoveryAfterRestart(); spectatorReturnLocations();
        combatBodyFlows(); proxyTransferGate(); lunarTeamViewPolicy(); friendlySoloRequests(); admissionAndCancellation(); regionAdmission(); dualQueuesAndMembership(); matchingAndRestrictions();
        preflightAndResults(); practiceRequests(); disconnectsAndDraws(); lateCallbacksAndArenaFailures(); menusAndRosterSelection(); queueCaps(); combatAndDrawLifecycle(); queueSettingPersistence(); lateResultInstructions(); friendlyFire(); friendlyFireRegionExemption(); friendlyPotions(); overtimeBorder(); matchBlockRestrictions(); lootLifecycle(); historyCallbackLifecycle();
        risingArenaFloor();
        System.out.println("Battle flow verification passed: " + assertions + " assertions (mocked server boundaries)");
    }

    private static void spectatorRecoveryAfterRestart() throws Exception {
        Path folder = Files.createTempDirectory("strafe-spectator-recovery");
        StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.namespace()).thenReturn("strafesmpcore");
        UUID id = UUID.randomUUID();
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(player.getLocation()).thenReturn(new Location(world, 0, 70, 0));
        AtomicReference<GameMode> mode = new AtomicReference<>(GameMode.SURVIVAL);
        when(player.getGameMode()).thenAnswer(call -> mode.get());
        doAnswer(call -> { mode.set(call.getArgument(0)); return null; }).when(player).setGameMode(any(GameMode.class));
        PersistentDataContainer data = mock(PersistentDataContainer.class);
        when(player.getPersistentDataContainer()).thenReturn(data);
        AtomicReference<String> marker = new AtomicReference<>();
        when(data.get(any(NamespacedKey.class), eq(PersistentDataType.STRING))).thenAnswer(call -> marker.get());
        doAnswer(call -> { marker.set(call.getArgument(2)); return null; })
            .when(data).set(any(NamespacedKey.class), eq(PersistentDataType.STRING), anyString());
        doAnswer(call -> { marker.set(null); return null; }).when(data).remove(any(NamespacedKey.class));
        try {
            String savedMarker;
            try (BattleRecovery recovery = new BattleRecovery(plugin)) {
                recovery.saveAsync(player).get(5, TimeUnit.SECONDS);
                expect(recovery.markSpectatorEntry(player), "spectator entry marks original mode before changing it");
                mode.set(GameMode.SPECTATOR);
                savedMarker = marker.get();
                recovery.restoreState(player);
                expect(mode.get() == GameMode.SURVIVAL && marker.get() == null, "normal return restores mode and clears ownership");
                recovery.clearAsync(id).get(5, TimeUnit.SECONDS);
            }
            // Paper last saved the player during spectating, but the recovery writer committed the return.
            mode.set(GameMode.SPECTATOR);
            marker.set(savedMarker);
            try (BattleRecovery recovery = new BattleRecovery(plugin)) {
                expect(!recovery.hasPending(id) && recovery.hasSpectatorReturn(player), "completed record still detects the saved spectator marker");
                recovery.restoreState(player);
                expect(mode.get() == GameMode.SURVIVAL && marker.get() == null, "restart repairs spectator mode from playerdata");
                mode.set(GameMode.SPECTATOR);
                recovery.restoreState(player);
                expect(mode.get() == GameMode.SPECTATOR, "completed record leaves independent spectator mode alone");
            }
        } finally {
            Files.deleteIfExists(folder.resolve("battle-recovery").resolve(id + ".yml"));
            Files.deleteIfExists(folder.resolve("battle-recovery").resolve(id + ".tmp"));
            Files.deleteIfExists(folder.resolve("battle-recovery"));
            Files.deleteIfExists(folder);
        }
    }

    private static void spectatorReturnLocations() {
        try (Fixture f = new Fixture()) {
            Player player = f.player("Watcher");
            UUID id = player.getUniqueId(), worldId = UUID.randomUUID();
            when(player.getGameMode()).thenReturn(GameMode.SPECTATOR);
            when(f.world.getUID()).thenReturn(worldId);
            when(f.world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
            f.bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(f.world);
            f.bukkit.when(Bukkit::getWorlds).thenReturn(List.of(f.world));
            Location anchor = new Location(f.world, 0, 70, 0);
            Location spawn = new Location(f.world, 32, 70, 0);
            when(f.world.getSpawnLocation()).thenReturn(spawn);
            AtomicReference<Location> position = new AtomicReference<>(anchor);
            when(player.getLocation()).thenAnswer(call -> position.get());
            BattleRecovery recovery = f.recovery.constructed().getFirst();
            when(recovery.hasSpectatorReturn(player)).thenReturn(true);
            when(recovery.previousLocation(id)).thenReturn(anchor);
            when(recovery.clearAsync(id)).thenReturn(CompletableFuture.completedFuture(null));
            expect(!(boolean) invoke(f.battles, "availableForBattleEntry", player), "recovery marker blocks new match entry");
            invoke(f.battles, "recoverIfNeeded", player);
            f.drain();
            verify(player, never()).teleport(any(Location.class), eq(TeleportCause.PLUGIN));
            verify(recovery).restoreState(player);

            position.set(new Location(f.world, 50, 150, 0));
            when(player.teleport(spawn, TeleportCause.PLUGIN)).thenAnswer(call -> { position.set(spawn); return true; });
            invoke(f.battles, "recoverIfNeeded", player);
            f.drain();
            verify(player).teleport(anchor, TeleportCause.PLUGIN);
            verify(player).teleport(spawn, TeleportCause.PLUGIN);
            verify(recovery, times(2)).restoreState(player);
            expect(position.get().equals(spawn), "unsafe spectator position is left before restoring mode");
        }
    }

    @SuppressWarnings("unchecked")
    private static void combatBodyFlows(){
        try(Fixture f=new Fixture()){
            when(f.world.getPVP()).thenReturn(true);f.config.set("battles.minimum-players",1);
            Player a=f.player("A"),mate=f.player("Mate"),b=f.player("B");
            Team team=f.team("A",a,mate),enemy=f.team("B",b);
            expect(!f.battles.canAttackCombatBody(a.getUniqueId(),mate,a.getLocation()),"teammates cannot hit body");
            team.setFriendlyFire(true);expect(f.battles.canAttackCombatBody(a.getUniqueId(),mate,a.getLocation()),"team pvp on permits body damage");
            when(f.alliances.areAllied(team,enemy)).thenReturn(true);expect(!f.battles.canAttackCombatBody(a.getUniqueId(),b,a.getLocation()),"allies cannot hit body");
            when(f.alliances.areAllied(team,enemy)).thenReturn(false);
            expect(f.start(team,enemy,false,f.ids(a),f.ids(b)),"assign practice for body flow");Object match=f.active(a);
            UUID matchId=(UUID)field(match,"id");
            var bodies=mock(cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodies.class);when(f.plugin.getCombatBodies()).thenReturn(bodies);
            map(match,"disconnected").put(a.getUniqueId(),System.currentTimeMillis()-120000);map(match,"disconnectedNames").put(a.getUniqueId(),"A");
            f.battles.combatBodyReconnected(a.getUniqueId(),UUID.randomUUID());expect(map(match,"disconnected").containsKey(a.getUniqueId()),"stale body rejoin cannot alter new match");
            f.battles.combatBodyReconnected(a.getUniqueId(),matchId);expect(!map(match,"disconnected").containsKey(a.getUniqueId()),"live body rejoin clears old grace timestamp");
            when(bodies.pendingLoot(matchId)).thenReturn(true);invoke(f.battles,"finishMatch",match,team);
            expect(field(match,"status")==BattleService.MatchStatus.ACTIVE,"pending corpse loot holds arena before finish");
            f.battles.combatBodyDied(a.getUniqueId(),UUID.randomUUID());expect(!((Set<UUID>)field(match,"eliminated")).contains(a.getUniqueId()),"old body death cannot eliminate another match");
            f.battles.combatBodyDied(a.getUniqueId(),matchId);expect(((Set<UUID>)field(match,"eliminated")).contains(a.getUniqueId()),"body death eliminates participant");
        }
    }

    private static void proxyTransferGate() {
        try (Fixture f = new Fixture()) {
            f.bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Player a = f.player("A"); UUID id = a.getUniqueId();
            expect(f.battles.proxyTransferStatus(id,false).equals("allowed"), "idle proxy transfer allowed");
            expect(f.battles.accountChangeBusy(id), "proxy lease blocks concurrent account change");
            f.bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            expect(f.battles.proxyTransferStatus(id,true).equals("busy"), "off-thread transfer denied");
            f.battles.releaseProxyTransfer(id);
            expect(!map(f.battles,"proxyTransferLeases").isEmpty(), "off-thread release does not mutate lease");
            f.bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            expect(!(boolean)invoke(f.battles,"availableForBattleEntry",a), "proxy lease blocks battle admission");
            expect(!f.battles.canChangeMembership(id), "proxy lease blocks membership edits");
            f.battles.releaseProxyTransfer(id);
            expect(!f.battles.accountChangeBusy(id), "release clears proxy fence");
            map(f.battles,"proxyTransferLeases").put(id,System.currentTimeMillis()-1);
            expect(!f.battles.accountChangeBusy(id), "expired lease clears itself");
            map(f.battles,"accountChangeLeases").put(id,System.currentTimeMillis()+10000);
            expect(f.battles.proxyTransferStatus(id,true).equals("account-busy"), "emergency never bypasses account mutation");
            map(f.battles,"accountChangeLeases").clear();
            map(f.battles,"soloQueue").put(id,construct("Queued",System.currentTimeMillis()));
            expect(f.battles.proxyTransferStatus(id,false).equals("busy"), "manual switch rejects queues");
            expect(f.battles.proxyTransferStatus(id,true).equals("allowed"), "emergency may transfer queued player");
            f.battles.onQuit(new PlayerQuitEvent(a,net.kyori.adventure.text.Component.empty(),PlayerQuitEvent.QuitReason.DISCONNECTED));
            expect(map(f.battles,"proxyTransferLeases").isEmpty(), "disconnect clears transfer fence");
        }
    }

    @SuppressWarnings("unchecked")
    private static void lunarTeamViewPolicy() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), mate = f.player("Mate"), outside = f.player("Outside"), b = f.player("B"), mateB = f.player("MateB");
            Team teamA = f.team("A", a, mate, outside), teamB = f.team("B", b, mateB);
            expect(new HashSet<>(f.battles.teamViewMembers(a)).equals(new HashSet<>(f.ids(mate, outside))), "survival markers use permanent team only");
            expect(f.start(teamA, teamB, false, f.ids(a, mate), f.ids(b, mateB)), "team match assigned for marker policy");
            Object match = f.active(a);
            for (Player player : List.of(a, mate, b)) {
                ((Set<UUID>) field(match, "enteredParticipants")).add(player.getUniqueId());
                map(match, "states").put(player.getUniqueId(), null);
            }
            expect(f.battles.teamViewMembers(a).equals(f.ids(mate)), "match markers only own participating side");
            expect(f.battles.teamViewMembers(b).isEmpty(), "opponent cannot see other side");
            expect(f.battles.teamViewMembers(outside).isEmpty(), "survival teammate cannot track match participants");
            ((Set<UUID>) field(match, "eliminated")).add(mate.getUniqueId());
            expect(f.battles.teamViewMembers(a).isEmpty(), "eliminated member hidden");
            expect(f.battles.teamViewMembers(mate).isEmpty(), "eliminated viewer cannot track living team");
            ((Set<UUID>) field(match, "eliminated")).clear();
            ((Set<UUID>) field(match, "returningParticipants")).add(mate.getUniqueId());
            expect(f.battles.teamViewMembers(a).isEmpty(), "returning member hidden");
            ((Set<UUID>) field(match, "returningParticipants")).clear();
            set(match, "status", BattleService.MatchStatus.PREPARING);
            expect(f.battles.teamViewMembers(a).isEmpty(), "preparation markers cleared");
            set(match, "status", BattleService.MatchStatus.LOOT);
            expect(f.battles.teamViewMembers(a).isEmpty(), "post match markers cleared");
            set(match, "status", BattleService.MatchStatus.ACTIVE); set(match, "solo", true);
            expect(f.battles.teamViewMembers(a).isEmpty(), "solo duel markers cleared");
        }
    }

    private static void friendlySoloRequests() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("Alice"), b = f.player("Bob");
            f.bukkit.when(() -> Bukkit.getPlayerExact(anyString())).thenAnswer(c ->
                f.online.values().stream().filter(p -> p.getName().equals(c.getArgument(0))).findFirst().orElse(null));
            when(a.canSee(b)).thenReturn(true); when(b.canSee(a)).thenReturn(true);
            f.battles.friendlyDuelCommand(a, new String[]{"Bob"});
            expect(f.battles.friendlyDuelSenders(b).equals(List.of("Alice")), "incoming friendly sender completion");
            expect(f.battles.friendlyDuelSenders(a).isEmpty(), "outgoing request not incoming");
            f.battles.friendlyDuelCommand(b, new String[]{"deny", "Alice"});
            expect(f.battles.friendlyDuelSenders(b).isEmpty(), "deny clears request");
            f.battles.friendlyDuelCommand(a, new String[]{"Bob"});
            f.battles.friendlyDuelCommand(b, new String[]{"accept", "Alice"}); f.drain();
            Object match = map(f.battles, "byPlayer").get(a.getUniqueId());
            expect(match != null && match == map(f.battles, "byPlayer").get(b.getUniqueId()), "accept assigns both players");
            expect(!(boolean) field(match, "ranked"), "friendly solo never ranked");
            MatchRating rating = (MatchRating) invoke(f.battles, "matchRating", match, field(match, "teamA"), System.currentTimeMillis());
            expect(rating.calculate(0).sideA() == 0 && rating.calculate(0).sideB() == 0, "friendly rating changes neither player MMR");
            expect(f.battles.friendlyDuelSenders(b).isEmpty(), "accept clears requests");
            f.battles.friendlyDuelCommand(b, new String[]{"accept", "Alice"}); f.drain();
            expect(((Collection<?>) field(f.battles, "activeMatches")).size() == 1, "duplicate accept cannot create match");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("Alice"), b = f.player("Bob");
            f.bukkit.when(() -> Bukkit.getPlayerExact("Bob")).thenReturn(b); when(a.canSee(b)).thenReturn(true);
            f.battles.friendlyDuelCommand(a, new String[]{"Bob"});
            map(f.battles, "friendlyRequests").put(a.getUniqueId(), construct("FriendlyRequest", b.getUniqueId(), System.currentTimeMillis() - 1));
            expect(f.battles.friendlyDuelSenders(b).isEmpty(), "expired requests excluded from completion");
            f.battles.friendlyDuelCommand(a, new String[]{"Bob"});
            f.battles.onQuit(new PlayerQuitEvent(a, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
            expect(f.battles.friendlyDuelSenders(b).isEmpty(), "disconnect removes friendly request");
        }
    }

    private static void admissionAndCancellation() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A");
            f.solo(a); expect(map(f.battles, "soloQueue").size() == 1, "solo admission");
            Object wait = map(f.battles, "soloQueue").get(a.getUniqueId());
            f.solo(a); expect(map(f.battles, "soloQueue").get(a.getUniqueId()) == wait, "duplicate admission keeps wait");
            invoke(f.battles, "cancelSoloQueue", a); expect(map(f.battles, "soloQueue").isEmpty(), "solo cancellation");
            f.config.set("battles.queue.enabled", false); f.solo(a);
            expect(map(f.battles, "soloQueue").isEmpty(), "maintenance rejects admission");
            f.config.set("battles.queue.enabled", true);
            when(a.isDead()).thenReturn(true); f.solo(a);
            expect(map(f.battles, "soloQueue").isEmpty(), "dead player rejected");
            when(a.isDead()).thenReturn(false);
            when(f.teams.soloResultPending(a.getUniqueId())).thenReturn(true); f.solo(a);
            expect(map(f.battles, "soloQueue").isEmpty(), "solo result saving rejects admission");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B");
            f.solo(a); f.solo(b); f.config.set("battles.solo.queue-timeout-seconds", 1);
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis() + 2000);
            expect(map(f.battles, "soloQueue").isEmpty(), "solo timeout");
        }
    }

    private static void regionAdmission() {
        try (Fixture f = new Fixture()) {
            Player player = f.player("Locked");
            UUID lockedId = player.getUniqueId();
            when(f.points.checkCompetitiveRegions(anyCollection())).thenReturn(CompletableFuture.completedFuture(
                new PointsStore.CompetitiveRegionCheck("EU", Map.of(lockedId, "AS"))));
            f.solo(player);
            expect(map(f.battles, "soloQueue").isEmpty(), "foreign locked region cannot enter solo queue");
            verify(f.messages).send(eq(player), eq("battle.region-mismatch"), anyMap());
        }
        try (Fixture f = new Fixture()) {
            Player player = f.player("Unassigned");
            when(f.points.remoteEnabled()).thenReturn(false);
            when(f.points.competitiveReady()).thenReturn(false);
            f.solo(player);
            expect(map(f.battles, "soloQueue").isEmpty(), "missing region API fails closed");
            verify(f.messages).send(player, "battle.region-unavailable");
        }
        try (Fixture f = new Fixture()) {
            Player player = f.player("Misconfigured");
            when(f.points.configuredRegionMatches("AS")).thenReturn(false);
            f.solo(player);
            expect(map(f.battles, "soloQueue").isEmpty(), "API key region cannot silently override configured server region");
            verify(f.messages).send(eq(player), eq("battle.region-config-mismatch"), anyMap());
        }
        try (Fixture f = new Fixture()) {
            Player player = f.player("Invalid region setting");
            when(f.points.competitiveRegionConfigured()).thenReturn(false);
            f.solo(player);
            expect(map(f.battles, "soloQueue").isEmpty(), "invalid competitive region fails closed");
            verify(f.messages).send(player, "battle.region-config-invalid");
        }
    }

    private static void dualQueuesAndMembership() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D");
            Team t = f.team("Alpha", a, b, c);
            f.solo(a); f.solo(b); f.solo(c); f.teamQueue(t, a, b);
            Object wait = map(f.battles, "soloQueue").get(a.getUniqueId());
            f.battles.onTeamMemberLeft(t, a.getUniqueId());
            expect(map(f.battles, "queue").isEmpty(), "leave cancels selected team queue");
            expect(map(f.battles, "soloQueue").get(a.getUniqueId()) == wait, "leave preserves solo wait identity/time");
            f.teamQueue(t, a, b); f.battles.onTeamMemberLeft(t, c.getUniqueId());
            expect(map(f.battles, "queue").size() == 1, "unselected member leave preserves team wait");
            invoke(f.battles, "cancelSoloQueue", a);
            expect(map(f.battles, "queue").size() == 1, "manual solo cancel preserves team wait");
            f.solo(a);
            expect((boolean) invoke(f.battles, "startSoloMatch", a, d, true), "solo assignment while dual queued");
            expect(map(f.battles, "queue").isEmpty(), "solo assignment clears containing team wait");
            expect(map(f.battles, "soloQueue").containsKey(b.getUniqueId()), "teammate solo wait survives conflict cancellation");
            expect(!f.battles.canChangeMembership(a.getUniqueId()), "assigned fighter cannot edit membership");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D"), e = f.player("E");
            Team x = f.team("Alpha", a, b, e), y = f.team("Beta", c, d);
            f.solo(a); f.solo(b); f.solo(e); f.teamQueue(x, a, b); f.teamQueue(y, c, d);
            invoke(f.battles, "tickQueue", System.currentTimeMillis());
            expect(map(f.battles, "byPlayer").size() == 4, "equal ranked teams assigned");
            expect(map(f.battles, "soloQueue").size() == 1 && map(f.battles, "soloQueue").containsKey(e.getUniqueId()), "only selected solo entries cancelled");
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(map(f.battles, "byPlayer").size() == 4, "second matcher cannot reassign selected fighters");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); Team t = f.team("Alpha", a, b);
            f.solo(a); f.teamQueue(t, a, b);
            f.battles.onTeamMembershipChanged(a.getUniqueId());
            expect(map(f.battles, "soloQueue").isEmpty() && map(f.battles, "queue").isEmpty(), "join/create cancellation hook");
            f.solo(a); f.teamQueue(t, a, b); f.battles.onTeamStructureChanged(t);
            expect(map(f.battles, "soloQueue").isEmpty() && map(f.battles, "queue").isEmpty(), "disband clears waits");
        }
    }

    private static void matchingAndRestrictions() {
        try (Fixture f = new Fixture()) {
            List<Runnable> workers = new ArrayList<>();
            when(f.scheduler.runTaskAsynchronously(eq(f.plugin), any(Runnable.class))).thenAnswer(call -> {
                workers.add(call.getArgument(1)); return mock(org.bukkit.scheduler.BukkitTask.class);
            });
            Player a = f.player("A"), b = f.player("B"); f.solo(a); f.solo(b);
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(workers.size() == 1 && map(f.battles, "byPlayer").isEmpty(), "one worker, no waiting or premature assignment");
            invoke(f.battles, "cancelSoloQueue", a); f.solo(a);
            workers.removeFirst().run();
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(map(f.battles, "byPlayer").isEmpty(), "cancel and requeue rejects stale worker result");
            workers.removeFirst().run();
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(map(f.battles, "byPlayer").size() == 2, "fresh worker result assigns once");
        }

        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); f.team("Alpha", a, b);
            f.solo(a); f.solo(b); invoke(f.battles, "tickSoloQueue", System.currentTimeMillis() + 100000);
            expect(map(f.battles, "byPlayer").isEmpty(), "same team never ranked solo opponents");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); Team x = f.team("Alpha", a), y = f.team("Beta", b);
            when(f.alliances.areAllied(x, y)).thenReturn(true); f.solo(a); f.solo(b);
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis() + 100000);
            expect(map(f.battles, "byPlayer").isEmpty(), "allies never ranked solo opponents");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); f.solo(a); f.solo(b);
            when(f.teams.soloStats(b.getUniqueId())).thenReturn(new TeamService.SoloStats(2000, 0, 0));
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(map(f.battles, "byPlayer").isEmpty(), "rating gap waits for fallback");
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis() + 11000);
            expect(map(f.battles, "byPlayer").size() == 2, "rating gap fallback assigns");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); f.solo(a); f.solo(b);
            when(f.arenas.constructed().getFirst().readyCount()).thenReturn(0);
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(map(f.battles, "soloQueue").size() == 2 && map(f.battles, "byPlayer").isEmpty(), "no capacity preserves solo waits");
            when(f.teams.membershipChangePending(a.getUniqueId())).thenReturn(true);
            when(f.arenas.constructed().getFirst().readyCount()).thenReturn(10);
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(map(f.battles, "soloQueue").size() == 2 && map(f.battles, "byPlayer").isEmpty(), "pending membership pauses, preserves waits");
            when(f.teams.membershipChangePending(a.getUniqueId())).thenReturn(false);
            when(f.accounts.decision(a.getUniqueId())).thenReturn(AccountService.AccountDecision.BAN_REQUIRED);
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            expect(!map(f.battles, "soloQueue").containsKey(a.getUniqueId()), "authoritative ban removes solo wait");
        }
    }

    private static void preflightAndResults() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D");
            Team x = f.team("Alpha", a, b), y = f.team("Beta", c, d);
            f.teamQueue(x, a, b); f.teamQueue(y, c, d);
            when(f.teams.soloResultPending(a.getUniqueId())).thenReturn(true);
            expect(!f.start(x, y, true, f.ids(a, b), f.ids(c, d)), "team entry waits for selected fighter solo result");
            expect(map(f.battles, "queue").size() == 2, "failed team preflight preserves entries");
            when(f.teams.soloResultPending(a.getUniqueId())).thenReturn(false);
            when(f.alliances.areAllied(x, y)).thenReturn(true);
            expect(!f.start(x, y, true, f.ids(a, b), f.ids(c, d)), "ranked allied teams rejected");
            // Practice must not consume already queued ranked teams.
            expect(!f.start(x, y, false, f.ids(a, b), f.ids(c, d)), "practice cannot steal waiting team queues");
            map(f.battles, "queue").clear();
            expect(f.start(x, y, false, f.ids(a, b), f.ids(c, d)), "allied teams may practice");
            expect(!f.start(x, y, false, f.ids(a, b), f.ids(c, d)), "assigned team cannot enter twice");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D");
            Team x = f.team("Alpha", a, b), y = f.team("Beta", c, d);
            f.teamQueue(x, a, b); f.teamQueue(y, c, d);
            when(f.teams.rosterChangePending(x)).thenReturn(true);
            invoke(f.battles, "tickQueue", System.currentTimeMillis());
            expect(map(f.battles, "queue").size() == 2 && map(f.battles, "byTeam").isEmpty(), "pending team edit preserves waiting teams");
            when(f.teams.rosterChangePending(x)).thenReturn(false); f.online.remove(b.getUniqueId());
            invoke(f.battles, "tickQueue", System.currentTimeMillis());
            expect(!map(f.battles, "queue").containsKey(x.id()), "offline selected fighter cancels team wait");
        }
    }

    private static void practiceRequests() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D");
            Team x = f.team("Alpha", a, b), y = f.team("Beta", c, d);
            expect((boolean) invoke(f.battles, "sendPracticeRequest", a, x, y, f.ids(a, b)), "practice request created");
            expect(!(boolean) invoke(f.battles, "sendPracticeRequest", a, x, y, f.ids(a, b)), "duplicate practice request rejected");
            f.battles.onTeamStructureChanged(x);
            expect(map(f.battles, "incomingRequests").isEmpty(), "disband removes practice requests");
        }
    }

    private static void disconnectsAndDraws() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); Team t = f.team("Alpha", a, b);
            f.solo(a); f.teamQueue(t, a, b);
            f.battles.onQuit(mockQuit(a));
            expect(map(f.battles, "queue").isEmpty() && map(f.battles, "soloQueue").isEmpty(), "quit cancels both waiting entries");
            f.solo(a); map(f.battles, "pendingSoloQueueRequests").put(b.getUniqueId(), UUID.randomUUID());
            f.config.set("battles.queue.enabled", false); invoke(f.battles, "clearWaitingQueues");
            expect(map(f.battles, "soloQueue").isEmpty() && map(f.battles, "pendingSoloQueueRequests").isEmpty(), "maintenance invalidates pending admission");
        }
        Set<UUID> a = new LinkedHashSet<>(), b = new LinkedHashSet<>();
        for (int i = 0; i < 5; i++) { a.add(UUID.randomUUID()); b.add(UUID.randomUUID()); }
        Object vote = construct("DrawVote", a.iterator().next(), List.of(a, b), System.currentTimeMillis() + 30000);
        Map<UUID, Boolean> votes = map(vote, "votes");
        a.stream().limit(3).forEach(id -> votes.put(id, true)); b.stream().limit(2).forEach(id -> votes.put(id, true));
        expect(!(boolean) invoke(vote, "approved"), "draw needs majority on BOTH teams");
        votes.put(b.stream().skip(2).findFirst().orElseThrow(), true);
        expect((boolean) invoke(vote, "approved"), "draw approved with both majorities");
        votes.clear(); a.forEach(id -> votes.put(id, false));
        expect((boolean) invoke(vote, "rejected"), "draw rejects impossible majority");
        expect(((Set<?>) field(vote, "voters")).size() == 10, "draw original electorate remains fixed");
    }

    private static void lateCallbacksAndArenaFailures() {
        for (String action : List.of("cancel", "leave", "join", "disconnect", "maintenance", "ban", "failure", "reconnect")) {
            try (Fixture f = new Fixture()) {
                Player a = f.player("A"); Team t = f.team("Alpha", a);
                when(f.accounts.enabled()).thenReturn(true);
                CompletableFuture<cerberooz.cerberooz.strafeSMPCore.storage.AccountApiClient.AccountSnapshot> check = new CompletableFuture<>();
                when(f.accounts.refresh(a.getUniqueId())).thenReturn(check);
                f.solo(a);
                expect(map(f.battles, "pendingSoloQueueRequests").containsKey(a.getUniqueId()), "pending account request registered: " + action);
                switch (action) {
                    case "cancel" -> invoke(f.battles, "cancelSoloQueue", a);
                    case "leave" -> f.battles.onTeamMemberLeft(t, a.getUniqueId());
                    case "join" -> f.battles.onTeamMembershipChanged(a.getUniqueId());
                    case "disconnect" -> { f.battles.onQuit(mockQuit(a)); f.online.remove(a.getUniqueId()); }
                    case "maintenance" -> { f.config.set("battles.queue.enabled", false); invoke(f.battles, "clearWaitingQueues"); }
                    case "ban" -> when(f.accounts.decision(a.getUniqueId())).thenReturn(AccountService.AccountDecision.BAN_REQUIRED);
                    case "reconnect" -> f.online.put(a.getUniqueId(), mock(Player.class));
                }
                if (action.equals("failure")) check.completeExceptionally(new IllegalStateException("fixture account unavailable"));
                else check.complete(null);
                f.drain();
                expect(map(f.battles, "pendingSoloQueueRequests").isEmpty(), "pending admission cleaned after " + action);
                expect(map(f.battles, "soloQueue").containsKey(a.getUniqueId()) == action.equals("leave"), "late callback respects " + action);
            }
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); f.solo(a); f.solo(b);
            invoke(f.battles, "tickSoloQueue", System.currentTimeMillis());
            Object match = map(f.battles, "byPlayer").get(a.getUniqueId());
            ((CompletableFuture<?>) field(match, "arenaFuture")).completeExceptionally(new IllegalStateException("fixture arena failure"));
            f.drain();
            expect(map(f.battles, "byPlayer").isEmpty(), "failed solo arena preparation releases both fighters");
            expect(((Set<?>) field(f.battles, "activeMatches")).isEmpty(), "failed solo arena leaves no active match");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D");
            Team x = f.team("Alpha", a, b), y = f.team("Beta", c, d);
            expect(f.start(x, y, true, f.ids(a, b), f.ids(c, d)), "team preparing before disconnect");
            Object match = map(f.battles, "byPlayer").get(a.getUniqueId());
            @SuppressWarnings("unchecked") Set<Object> pendingClaims = (Set<Object>) field(f.battles, "pendingMatchRegionClaims");
            pendingClaims.add(field(match, "id"));
            f.battles.onQuit(mockQuit(a)); f.drain();
            expect(map(f.battles, "byTeam").isEmpty() && map(f.battles, "byPlayer").isEmpty(), "preparation disconnect releases team assignment");
            expect(map(f.battles, "reservedTeams").isEmpty(), "preparation disconnect releases reservations");
        }
    }

    private static PlayerQuitEvent mockQuit(Player player) {
        PlayerQuitEvent event = mock(PlayerQuitEvent.class); when(event.getPlayer()).thenReturn(player); return event;
    }

    private static InventoryClickEvent click(Player player, int slot, boolean ordinaryClick) {
        InventoryClickEvent event = mock(InventoryClickEvent.class);
        InventoryView view = player.getOpenInventory();
        when(event.getWhoClicked()).thenReturn(player); when(event.getView()).thenReturn(view);
        when(event.getRawSlot()).thenReturn(slot); when(event.isLeftClick()).thenReturn(ordinaryClick); return event;
    }

    private static void menusAndRosterSelection() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"); f.battles.soloCommand(a, new String[0]);
            InventoryClickEvent key = click(a, 13, false); f.battles.onInventoryClick(key); f.drain();
            verify(key).setCancelled(true);
            expect(map(f.battles, "soloQueue").isEmpty(), "number-key/middle clicks cannot toggle solo queue");
            InventoryDragEvent drag = mock(InventoryDragEvent.class);
            InventoryView view = a.getOpenInventory();
            when(drag.getWhoClicked()).thenReturn(a); when(drag.getView()).thenReturn(view); when(drag.getRawSlots()).thenReturn(Set.of(10, 11));
            f.battles.onInventoryDrag(drag); verify(drag).setCancelled(true); assertions++;
            InventoryClickEvent entry = click(a, 13, true); f.battles.onInventoryClick(entry);
            expect(map(f.battles, "soloQueue").isEmpty(), "GUI queue action deferred outside click transaction");
            f.drain(); expect(map(f.battles, "soloQueue").size() == 1, "GUI solo queue admission");
            f.battles.onInventoryClick(click(a, 13, true)); f.drain();
            expect(map(f.battles, "soloQueue").isEmpty(), "GUI solo queue cancellation");
            f.battles.onInventoryClick(click(a, 13, true)); a.closeInventory(); f.drain();
            expect(map(f.battles, "soloQueue").isEmpty(), "stale menu click cannot enqueue after closing");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D"), e = f.player("E");
            Team x = f.team("Alpha", a, b, e), y = f.team("Beta", c, d);
            f.solo(a); f.solo(b); f.solo(e);
            expect(f.start(x, y, true, f.ids(a, b, e), f.ids(c, d)), "unequal team assignment opens final selection");
            expect((boolean) invoke(f.battles, "awaitingTeamSelection", e.getUniqueId()), "bench candidate reserved while selecting");
            expect(map(f.battles, "soloQueue").size() == 3, "undecided candidate solo waits preserved");
            Object match = map(f.battles, "byTeam").get(x.id());
            map(match, "selections").put(x.id(), new LinkedHashSet<>(f.ids(a, b)));
            Object menu = a.getOpenInventory().getTopInventory().getHolder(); invoke(f.battles, "confirmRoster", a, menu); f.drain();
            expect(map(f.battles, "byPlayer").size() == 4, "final selection activates four fighters");
            expect(map(f.battles, "soloQueue").size() == 1 && map(f.battles, "soloQueue").containsKey(e.getUniqueId()), "final bench retains solo wait");
            expect(!(boolean) invoke(f.battles, "awaitingTeamSelection", e.getUniqueId()), "bench reservation released");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); Team x = f.team("Alpha", a, b);
            invoke(f.battles, "queue", x, a);
            expect(map(f.battles, "rosterDrafts").size() == 1, "team queue opens draft");
            f.battles.onInventoryClick(click(a, 49, true)); f.drain();
            expect(map(f.battles, "queue").size() == 1 && map(f.battles, "rosterDrafts").isEmpty(), "GUI draft confirmation queues team");
            invoke(f.battles, "cancelQueue", x, b);
            expect(map(f.battles, "queue").size() == 1, "non-manager cannot cancel team queue");
            invoke(f.battles, "cancelQueue", x, a);
            expect(map(f.battles, "queue").isEmpty(), "manager can cancel team queue");
        }
    }

    private static void queueCaps() {
        try (Fixture f = new Fixture()) {
            Player viewer = f.player("Viewer"); Team own = f.team("Own", viewer);
            when(f.messages.text(anyString(), anyMap())).thenAnswer(call -> call.getArgument(0));
            Player[] fighters = new Player[10];
            for (int index=0;index<fighters.length;index++) fighters[index]=f.player("Fighter"+index);
            Team opponent = f.team("Opponent", fighters);
            invoke(f.battles, "openRosterView", viewer, opponent);
            Inventory first = viewer.getOpenInventory().getTopInventory();
            expect(first.getSize()==54 && java.util.stream.IntStream.range(0,45).filter(slot -> first.getItem(slot)!=null).count()==10,
                "opponent roster includes all ten Netherite members");
            expect(own.id().equals(field(first.getHolder(),"teamId")), "opponent view navigation remains bound to the viewer's own team");
            for(int index=0;index<46;index++) opponent.addMember(UUID.randomUUID(),Team.Role.MEMBER);
            invoke(f.battles,"openRosterView",viewer,opponent,1);
            Inventory second = viewer.getOpenInventory().getTopInventory();
            expect(java.util.stream.IntStream.range(0,45).filter(slot -> second.getItem(slot)!=null).count()==11 && second.getItem(48)!=null,
                "configured larger teams paginate without hiding later members");
        }
        try (Fixture f = new Fixture()) {
            f.config.set("battles.solo.max-waiting-players", 1);
            Player a = f.player("A"), b = f.player("B"); f.solo(a); f.solo(b);
            expect(map(f.battles, "soloQueue").size() == 1 && map(f.battles, "soloQueue").containsKey(a.getUniqueId()), "capacity preserves existing solo waiter");
            f.config.set("battles.solo.max-waiting-players", Integer.MAX_VALUE);
            expect((int) invoke(f.battles, "queueLimit", true) == 300, "solo hard cap");
            expect((int) invoke(f.battles, "queueLimit", false) == 150, "team default cap");
            f.config.set("battles.queue.max-waiting-teams", Integer.MAX_VALUE);
            expect((int) invoke(f.battles, "queueLimit", false) == 300, "team hard cap");
            invoke(f.battles, "announceQueue", true); invoke(f.battles, "announceQueue", true);
            verify(f.messages, times(1)).broadcastWithoutPrefix("battle.public-solo-queue-announcement"); assertions++;
        }
    }

    private static void combatAndDrawLifecycle() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B");
            invoke(f.battles, "startSoloMatch", a, b, true); Object match = f.active(a);
            f.battles.onQuit(mockQuit(a));
            expect(map(match, "disconnected").containsKey(a.getUniqueId()), "active disconnect starts grace");
            expect(!((Set<?>) field(match, "eliminated")).contains(a.getUniqueId()), "disconnect does not immediately eliminate");
            org.bukkit.event.player.PlayerJoinEvent join = mock(org.bukkit.event.player.PlayerJoinEvent.class);
            when(join.getPlayer()).thenReturn(a); f.battles.onJoin(join); f.drain();
            expect(map(match, "disconnected").isEmpty(), "reconnect inside grace clears disconnect");
            f.battles.onQuit(mockQuit(a)); invoke(f.battles, "tickMatch", match, System.currentTimeMillis() + 61000);
            expect(((Set<?>) field(match, "eliminated")).contains(a.getUniqueId()), "expired grace eliminates fighter");
            expect(field(match, "status") == BattleService.MatchStatus.LOOT && field(match, "winner") == field(match, "teamB"), "grace expiry awards opposing solo fighter");
            invoke(f.battles, "checkVictory", match);
            expect(mockingDetails(f.teams).getInvocations().stream().filter(call -> call.getMethod().getName().equals("updateSoloMatchResult")).count() == 1, "solo result submitted once");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); invoke(f.battles, "startSoloMatch", a, b, true); Object match = f.active(a);
            invoke(f.battles, "proposeDraw", a, match); Object vote = field(match, "drawVote");
            expect(vote != null, "solo draw request created");
            invoke(f.battles, "drawCommand", b, new String[]{"draw", "yes", UUID.randomUUID().toString()});
            expect(field(match, "drawVote") == vote, "stale ballot button cannot vote");
            invoke(f.battles, "voteDraw", b, match, true);
            expect(field(match, "winner") == null && (boolean) field(match, "finished"), "solo draw accepts and releases assignment");
            expect(map(f.battles, "byPlayer").isEmpty(), "solo draw leaves no ghost fighter assignments");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"), c = f.player("C"), d = f.player("D");
            Team x = f.team("Alpha", a, b), y = f.team("Beta", c, d);
            f.start(x, y, true, f.ids(a, b), f.ids(c, d)); Object match = f.active(a);
            invoke(f.battles, "proposeDraw", a, match); Object vote = field(match, "drawVote");
            org.bukkit.event.entity.PlayerDeathEvent death = mock(org.bukkit.event.entity.PlayerDeathEvent.class); when(death.getEntity()).thenReturn(b);
            f.battles.onDeath(death); f.drain();
            expect(field(match, "drawVote") == vote, "team death preserves ballot and electorate");
            invoke(f.battles, "voteDraw", b, match, true); invoke(f.battles, "voteDraw", c, match, true);
            expect(field(match, "status") == BattleService.MatchStatus.ACTIVE, "other side still needs own majority");
            invoke(f.battles, "voteDraw", d, match, true);
            expect((boolean) field(match, "finished") && map(f.battles, "reservedTeams").isEmpty(), "team draw releases assignment and reservations");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B"); invoke(f.battles, "startSoloMatch", a, b, true); Object match = f.active(a);
            invoke(f.battles, "confirmForfeit", a, field(match, "id")); f.drain();
            expect(((Set<?>) field(match, "eliminated")).contains(a.getUniqueId()), "confirmed solo forfeit eliminates");
            expect(field(match, "winner") == field(match, "teamB"), "solo forfeit awards opponent");
        }
    }

    private static void friendlyFire() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), mate = f.player("Mate"), ally = f.player("Ally"), enemy = f.player("Enemy");
            Team team = f.team("A", a, mate), allied = f.team("Allied", ally);
            f.team("Enemy", enemy);
            when(f.alliances.areAllied(team, allied)).thenReturn(true);
            when(f.alliances.areAllied(allied, team)).thenReturn(true);
            expect(damageBlocked(f, a, mate, null), "team PvP off blocks teammate melee/sweep");
            expect(damageBlocked(f, a, ally, null), "ally melee blocked with team PvP off");
            expect(damageBlocked(f, ally, a, null), "ally protection is mutual");
            expect(!damageBlocked(f, a, enemy, null), "unrelated player damage allowed");
            expect(!damageBlocked(f, a, a, null), "self damage unaffected");
            team.setFriendlyFire(true); allied.setFriendlyFire(true);
            expect(!damageBlocked(f, a, mate, null), "team PvP on allows teammate damage");
            expect(damageBlocked(f, a, ally, null), "team PvP on never enables ally damage");
            expect(damageBlocked(f, ally, a, null), "both teams enabling PvP still protects allies");
            org.bukkit.entity.Projectile arrow = mock(org.bukkit.entity.Projectile.class);
            when(arrow.getShooter()).thenReturn(a);
            expect(damageBlocked(f, arrow, ally, null), "ally projectile blocked");
            org.bukkit.entity.Entity explosion = mock(org.bukkit.entity.Entity.class);
            expect(damageBlocked(f, explosion, ally, a), "damage source attributes player explosion");
            org.bukkit.entity.TNTPrimed tnt = mock(org.bukkit.entity.TNTPrimed.class);
            when(tnt.getSource()).thenReturn(a);
            expect(damageBlocked(f, tnt, ally, null), "TNT source protects allies");
            org.bukkit.entity.Tameable pet = mock(org.bukkit.entity.Tameable.class);
            OfflinePlayer offlineOwner = mock(OfflinePlayer.class);
            UUID ownerId = a.getUniqueId();
            when(offlineOwner.getUniqueId()).thenReturn(ownerId);
            when(pet.getOwner()).thenReturn(offlineOwner);
            f.online.remove(a.getUniqueId());
            expect(damageBlocked(f, pet, ally, null), "offline pet owner still protects allies");
            org.bukkit.entity.AreaEffectCloud cloud = mock(org.bukkit.entity.AreaEffectCloud.class);
            when(cloud.getOwnerUniqueId()).thenReturn(ownerId);
            expect(damageBlocked(f, cloud, ally, null), "offline cloud owner still protects allies");
            f.online.put(a.getUniqueId(), a);
            org.bukkit.event.entity.EntityCombustByEntityEvent fire = mock(org.bukkit.event.entity.EntityCombustByEntityEvent.class);
            when(fire.getEntity()).thenReturn(ally); when(fire.getCombuster()).thenReturn(arrow);
            f.battles.onFriendlyCombust(fire);
            verify(fire).setCancelled(true); assertions++;
            team.setFriendlyFire(false);
            expect(damageBlocked(f, arrow, mate, null), "team PvP off blocks teammate projectile");
        }
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), mate = f.player("Mate"), b = f.player("B"), mateB = f.player("MateB");
            Team teamA = f.team("A", a, mate), teamB = f.team("B", b, mateB);
            expect(f.start(teamA, teamB, false, f.ids(a, mate), f.ids(b, mateB)), "practice assigned for combat checks");
            Object match = f.active(a);
            expect(damageBlocked(f, a, mate, null), "same match side protected with PvP off");
            teamA.setFriendlyFire(true);
            expect(!damageBlocked(f, a, mate, null), "same match side uses team PvP setting");
            when(f.alliances.areAllied(teamA, teamB)).thenReturn(true);
            when(f.alliances.areAllied(teamB, teamA)).thenReturn(true);
            expect(!damageBlocked(f, a, b, null), "accepted allied practice opponents may fight");
            expect(!damageBlocked(f, b, a, null), "accepted practice exception is mutual");
            set(match, "ranked", true);
            expect(damageBlocked(f, a, b, null), "ranked battle cannot bypass ally protection");
            set(match, "ranked", false); set(match, "solo", true);
            expect(damageBlocked(f, a, b, null), "solo battle cannot bypass ally protection");
            set(match, "solo", false); set(match, "status", BattleService.MatchStatus.LOOT);
            expect(damageBlocked(f, a, b, null), "practice exception ends with active combat");
        }
    }

    private static void friendlyFireRegionExemption() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), mate = f.player("Mate"), ally = f.player("Ally"), enemy = f.player("Enemy");
            Team team = f.team("A", a, mate), allied = f.team("Allied", ally);
            f.team("Enemy", enemy);
            when(f.alliances.areAllied(allied, team)).thenReturn(true);
            when(f.friendlyFireRegions.allows(any(), eq(a))).thenReturn(true);
            expect(!damageBlocked(f, a, mate, null), "region exempts permanent same-team protection");
            expect(!damageBlocked(f, a, ally, null), "region exempts permanent alliance protection");
            var cancelled = mock(org.bukkit.event.entity.EntityDamageByEntityEvent.class);
            when(cancelled.getEntity()).thenReturn(ally); when(cancelled.getDamager()).thenReturn(a);
            when(cancelled.isCancelled()).thenReturn(true);
            f.battles.onDamage(cancelled);
            verify(cancelled, never()).setCancelled(false); assertions++;
            clearInvocations(f.friendlyFireRegions);
            expect(!damageBlocked(f, a, enemy, null), "unrelated damage unaffected by region exemption");
            verifyNoInteractions(f.friendlyFireRegions); assertions++;
            var arrow = mock(org.bukkit.entity.Projectile.class); when(arrow.getShooter()).thenReturn(a);
            expect(!damageBlocked(f, arrow, ally, null), "region exemption covers player projectile");
            var tnt = mock(org.bukkit.entity.TNTPrimed.class); when(tnt.getSource()).thenReturn(a);
            expect(!damageBlocked(f, tnt, ally, null), "region exemption covers attributed TNT");
            var fire = mock(org.bukkit.event.entity.EntityCombustByEntityEvent.class);
            when(fire.getEntity()).thenReturn(ally); when(fire.getCombuster()).thenReturn(arrow);
            f.battles.onFriendlyCombust(fire); verify(fire, never()).setCancelled(anyBoolean()); assertions++;
            f.online.remove(a.getUniqueId());
            expect(damageBlocked(f, arrow, ally, null), "offline owner cannot prove both are inside region");
        }
        try (Fixture f = new Fixture()) {
            f.config.set("battles.minimum-players", 1);
            Player a = f.player("A"), mate = f.player("Mate"), b = f.player("B"), mateB = f.player("MateB");
            Team teamA = f.team("A", a, mate), teamB = f.team("B", b, mateB);
            expect(f.start(teamA, teamB, false, f.ids(a, mate), f.ids(b, mateB)), "battle starts for scoped region checks");
            Object match = f.active(a);
            when(f.friendlyFireRegions.allows(any(), any())).thenReturn(true);
            expect(damageBlocked(f, a, mate, null), "region does not bypass Core match-side rules");
            map(f.battles, "spectators").put(a.getUniqueId(), null);
            expect(damageBlocked(f, a, b, null), "region does not bypass Core spectator protection");
            map(f.battles, "spectators").clear();
            set(match, "status", BattleService.MatchStatus.PREPARING);
            var event = mock(org.bukkit.event.entity.EntityDamageEvent.class);
            when(event.getEntity()).thenReturn(a);
            f.battles.onDamageDuringPreparationOrLoot(event);
            verify(event).setCancelled(true); assertions++;
        }
    }

    private static void friendlyPotions() {
        // Paper effect constants resolve through its server registry during class initialization.
        try (MockedStatic<io.papermc.paper.registry.RegistryAccess> registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var effects = Registry.MOB_EFFECT;
            doAnswer(call -> mock(org.bukkit.potion.PotionEffectType.class)).when(effects).getOrThrow(any(net.kyori.adventure.key.Key.class));
            var harmfulType = mock(org.bukkit.potion.PotionEffectType.class);
            var helpfulType = mock(org.bukkit.potion.PotionEffectType.class);
            when(harmfulType.getEffectCategory()).thenReturn(org.bukkit.potion.PotionEffectType.Category.HARMFUL);
            when(helpfulType.getEffectCategory()).thenReturn(org.bukkit.potion.PotionEffectType.Category.BENEFICIAL);
            org.bukkit.potion.PotionEffect harmful = mock(org.bukkit.potion.PotionEffect.class), helpful = mock(org.bukkit.potion.PotionEffect.class);
            when(harmful.getType()).thenReturn(harmfulType); when(helpful.getType()).thenReturn(helpfulType);
            try (Fixture f = new Fixture()) {
                Player a = f.player("A"), mate = f.player("Mate"), ally = f.player("Ally"), enemy = f.player("Enemy");
                Team team = f.team("A", a, mate), allied = f.team("Allied", ally);
                when(f.alliances.areAllied(allied, team)).thenReturn(true);
                var potion = mock(org.bukkit.entity.ThrownPotion.class);
                when(potion.getShooter()).thenReturn(a); when(potion.getEffects()).thenReturn(List.of(harmful));
                var splash = mock(org.bukkit.event.entity.PotionSplashEvent.class);
                when(splash.getEntity()).thenReturn(potion); when(splash.getAffectedEntities()).thenReturn(List.of(a, mate, ally, enemy));
                f.battles.onFriendlyPotionSplash(splash);
                verify(splash).setIntensity(mate, 0); verify(splash).setIntensity(ally, 0);
                verify(splash, never()).setIntensity(eq(a), anyDouble()); verify(splash, never()).setIntensity(eq(enemy), anyDouble()); assertions += 4;
                clearInvocations(splash); team.setFriendlyFire(true);
                f.battles.onFriendlyPotionSplash(splash);
                verify(splash, never()).setIntensity(eq(mate), anyDouble()); verify(splash).setIntensity(ally, 0); assertions += 2;
                clearInvocations(splash); when(potion.getEffects()).thenReturn(List.of(helpful));
                f.battles.onFriendlyPotionSplash(splash);
                verify(splash, never()).setIntensity(any(), anyDouble()); assertions++;
                var cloud = mock(org.bukkit.entity.AreaEffectCloud.class);
                UUID ownerId = a.getUniqueId(); when(cloud.getOwnerUniqueId()).thenReturn(ownerId);
                when(cloud.getCustomEffects()).thenReturn(List.of(harmful));
                var apply = mock(org.bukkit.event.entity.AreaEffectCloudApplyEvent.class);
                when(apply.getEntity()).thenReturn(cloud);
                List<org.bukkit.entity.LivingEntity> targets = new ArrayList<>(List.of(a, mate, ally, enemy));
                when(apply.getAffectedEntities()).thenReturn(targets); f.battles.onFriendlyCloudApply(apply);
                expect(targets.equals(List.of(a, mate, enemy)), "harmful cloud respects PvP on while protecting allies");
                targets.add(ally); when(cloud.getCustomEffects()).thenReturn(List.of(helpful)); f.battles.onFriendlyCloudApply(apply);
                expect(targets.contains(ally), "beneficial cloud still helps allies");
                team.setFriendlyFire(false); when(cloud.getCustomEffects()).thenReturn(List.of(harmful));
                when(f.friendlyFireRegions.allows(any(), eq(a))).thenReturn(true);
                clearInvocations(splash); when(potion.getEffects()).thenReturn(List.of(harmful));
                f.battles.onFriendlyPotionSplash(splash);
                verify(splash, never()).setIntensity(any(), anyDouble()); assertions++;
                targets.clear(); targets.addAll(List.of(a, mate, ally, enemy));
                f.battles.onFriendlyCloudApply(apply);
                expect(targets.equals(List.of(a, mate, ally, enemy)), "flag exempts harmful cloud friendship filtering");
                f.online.remove(ownerId); f.battles.onFriendlyCloudApply(apply);
                expect(targets.equals(List.of(a, enemy)), "offline cloud owner protects teammates and allies");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void overtimeBorder() {
        try (MockedStatic<io.papermc.paper.registry.RegistryAccess> registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var damageTypes = access.getRegistry(io.papermc.paper.registry.RegistryKey.DAMAGE_TYPE);
            doAnswer(call -> mock(org.bukkit.damage.DamageType.class)).when(damageTypes).getOrThrow(any(net.kyori.adventure.key.Key.class));
            try (Fixture f = new Fixture(); MockedStatic<org.bukkit.damage.DamageSource> sources = mockStatic(org.bukkit.damage.DamageSource.class)) {
                var builder = mock(org.bukkit.damage.DamageSource.Builder.class);
                var source = mock(org.bukkit.damage.DamageSource.class);
                sources.when(() -> org.bukkit.damage.DamageSource.builder(any(org.bukkit.damage.DamageType.class))).thenReturn(builder);
                when(builder.build()).thenReturn(source);
                Player a = f.player("A"), b = f.player("B");
                invoke(f.battles, "startSoloMatch", a, b, true); Object match = f.active(a);
                WorldBorder border = mock(WorldBorder.class); when(border.getSize()).thenReturn(80D); set(match, "border", border);
                ((Set<UUID>) field(match, "enteredParticipants")).addAll(f.ids(a, b));
                map(match, "states").put(a.getUniqueId(), null); map(match, "states").put(b.getUniqueId(), null);
                f.config.set("battles.border-shrink-after-seconds", 1);
                f.config.set("battles.border-shrink-duration-seconds", 300);
                f.config.set("battles.border-damage.max-damage", 3);
                long wallClock = System.currentTimeMillis(); set(match, "combatStartedAt", wallClock - 2000);
                var tick = new java.util.concurrent.atomic.AtomicInteger(100);
                f.bukkit.when(Bukkit::getCurrentTick).thenAnswer(call -> tick.get());
                invoke(f.battles, "tickMatch", match, wallClock); f.drain();
                tick.set(120); invoke(f.battles, "tickMatch", match, wallClock + 1000); f.drain();
                verify(border, times(1)).changeSize(16D, 6000L); assertions++;
                verify(a, times(2)).setWorldBorder(border); verify(b, times(2)).setWorldBorder(border); assertions += 2;
                verify(a, never()).damage(anyDouble(), any(org.bukkit.damage.DamageSource.class)); assertions++;
                var health = new java.util.concurrent.atomic.AtomicReference<>(100D);
                when(a.getHealth()).thenAnswer(call -> health.get());
                List<Double> hits = new ArrayList<>();
                doAnswer(call -> { double amount = call.getArgument(0); hits.add(amount); health.set(health.get() - amount); return null; })
                    .when(a).damage(anyDouble(), eq(source));
                when(a.getLocation()).thenAnswer(call -> new Location(f.world, 100, 70, 0));
                tick.set(121); invoke(f.battles, "tickBorderDamage", match);
                for (int t = 122; t < 141; t++) { tick.set(t); invoke(f.battles, "tickBorderDamage", match); }
                expect(hits.isEmpty(), "border waits a full second before first damage");
                tick.set(141); invoke(f.battles, "tickBorderDamage", match);
                invoke(f.battles, "tickBorderDamage", match);
                expect(hits.equals(List.of(1D)), "delivered border damage cannot repeat in the same tick");
                tick.set(161); invoke(f.battles, "tickBorderDamage", match);
                expect(hits.equals(List.of(1D, 1D)), "border damage cadence is once per second");
                tick.set(201); invoke(f.battles, "tickBorderDamage", match);
                expect(hits.getLast() == 2D, "border escalation adds damage after three seconds");
                tick.set(401); invoke(f.battles, "tickBorderDamage", match);
                expect(hits.getLast() == 3D, "border damage respects configured maximum");
                when(a.getLocation()).thenAnswer(call -> new Location(f.world, 0, 70, 0));
                invoke(f.battles, "tickBorderDamage", match);
                expect(map(match, "outsideSinceTick").isEmpty() && map(match, "lastBorderDamageTick").isEmpty(), "safe reentry clears exposure and damage timers");
                when(a.getLocation()).thenAnswer(call -> new Location(f.world, 100, 70, 0));
                tick.set(402); invoke(f.battles, "tickBorderDamage", match);
                tick.set(422); invoke(f.battles, "tickBorderDamage", match);
                expect(hits.getLast() == 1D, "leaving border again restarts at initial damage");
                when(a.getLocation()).thenAnswer(call -> new Location(f.world, 0, 70, 0));
                f.config.set("battles.sudden-death.damage-per-second", 100D); // Retired setting must have no effect.
                tick.set(6100); invoke(f.battles, "startSuddenDeathIfReady", match);
                int beforeFinalZone = hits.size();
                for (int t = 6100; t <= 6200; t += 20) { tick.set(t); invoke(f.battles, "tickBorderDamage", match); }
                expect((boolean)field(match, "suddenDeathStarted") && hits.size() == beforeFinalZone, "final zone never applies inside damage, even with old config");
                when(a.getLocation()).thenAnswer(call -> new Location(f.world, 100, 70, 0));
                tick.set(6201); invoke(f.battles, "tickBorderDamage", match);
                tick.set(6221); invoke(f.battles, "tickBorderDamage", match);
                expect(hits.size() == beforeFinalZone + 1 && hits.getLast() == 1D, "outside damage continues after border stops");
                int delivered = hits.size(); ((Set<UUID>) field(match, "eliminated")).add(a.getUniqueId());
                tick.set(6241); invoke(f.battles, "tickBorderDamage", match);
                expect(hits.size() == delivered, "eliminated players receive no border work beyond eligibility check");
                verify(b, never()).damage(anyDouble(), any(org.bukkit.damage.DamageSource.class)); assertions++;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void risingArenaFloor() {
        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class); Fixture f = new Fixture()) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var solid = mock(org.bukkit.block.BlockType.class);
            when(solid.isSolid()).thenReturn(true);
            doReturn(solid).when(Registry.BLOCK).get(any(NamespacedKey.class));

            when(f.world.getMinHeight()).thenReturn(-64);
            when(f.world.getMaxHeight()).thenReturn(320);
            when(f.world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
            when(f.world.getHighestBlockYAt(anyInt(), anyInt(), eq(HeightMap.OCEAN_FLOOR))).thenReturn(60);
            when(f.world.getHighestBlockYAt(0, 0, HeightMap.OCEAN_FLOOR)).thenReturn(59);
            Block air = mock(Block.class), trunk = mock(Block.class), ground = mock(Block.class), underTree = mock(Block.class);
            when(air.getType()).thenReturn(Material.AIR);
            when(air.isPassable()).thenReturn(true);
            when(trunk.getType()).thenReturn(Material.OAK_LOG);
            when(ground.getType()).thenReturn(Material.CALCITE);
            when(ground.getY()).thenReturn(60);
            when(ground.getRelative(0, 1, 0)).thenReturn(air);
            when(ground.getRelative(0, 2, 0)).thenReturn(air);
            when(underTree.getType()).thenReturn(Material.CALCITE);
            when(underTree.getY()).thenReturn(57);
            when(underTree.getRelative(0, 1, 0)).thenReturn(trunk);
            when(underTree.getRelative(0, 2, 0)).thenReturn(trunk);
            when(f.world.getBlockAt(anyInt(), eq(60), anyInt())).thenReturn(ground);
            when(f.world.getBlockAt(0, 59, 0)).thenReturn(trunk);
            when(f.world.getBlockAt(0, 58, 0)).thenReturn(trunk);
            when(f.world.getBlockAt(0, 57, 0)).thenReturn(underTree);

            ArenaFloor floor = new ArenaFloor(new ArenaCellService.CellLease("test", f.world, -48, -48, 96, 80));
            floor.sampleChunk(0, 0);
            expect(floor.height(0) == -64 && floor.height(.5) == -5 && floor.height(1) == 54,
                "floor rises from world bottom to three blocks beneath the lowest terrain under trees");

            Player a = f.player("A"), b = f.player("B"), outsider = f.player("Outsider");
            invoke(f.battles, "startSoloMatch", a, b, true);
            Object match = f.active(a);
            set(match, "floor", floor);
            set(match, "border", mock(WorldBorder.class));
            set(match, "borderShrinkStartedTick", 100L);
            set(match, "borderShrinkDurationTicks", 200L);
            ((Set<UUID>) field(match, "enteredParticipants")).addAll(f.ids(a, b));
            map(match, "states").put(a.getUniqueId(), null);
            map(match, "states").put(b.getUniqueId(), null);
            when(outsider.getLocation()).thenReturn(new Location(f.world, .5, 50, .5));
            when(a.getLocation()).thenReturn(new Location(f.world, .5, 57, .5, 90, 15));
            invoke(f.battles, "tickArenaFloors", 300L);
            verify(a, never()).showTitle(any(Title.class)); assertions++;

            set(match, "borderShrinking", true);
            invoke(f.battles, "tickArenaFloors", 300L);
            invoke(f.battles, "tickArenaFloors", 320L);
            verify(a, times(1)).showTitle(any(Title.class)); assertions++;
            verify(a, never()).teleport(any(Location.class), eq(TeleportCause.PLUGIN)); assertions++;
            verify(outsider, never()).showTitle(any(Title.class)); assertions++;

            when(a.getLocation()).thenReturn(new Location(f.world, .5, 54, .5, 90, 15));
            when(a.teleport(any(Location.class), eq(TeleportCause.PLUGIN))).thenReturn(true);
            f.bukkit.when(Bukkit::getCurrentTick).thenReturn(330, 340);
            invoke(f.battles, "tickRecoveryAndSpectators");
            verify(a, never()).teleport(any(Location.class), eq(TeleportCause.PLUGIN)); assertions++;
            invoke(f.battles, "tickRecoveryAndSpectators");
            var rescued = org.mockito.ArgumentCaptor.forClass(Location.class);
            verify(a).teleport(rescued.capture(), eq(TeleportCause.PLUGIN));
            Location safe = rescued.getValue();
            expect(safe.getBlockY() == 61 && (safe.getBlockX() != 0 || safe.getBlockZ() != 0)
                    && safe.getYaw() == 90 && safe.getPitch() == 15,
                "touching the floor returns the player to nearby dry ground when the original column is blocked by a tree");
            verify(a).setFallDistance(0); assertions++;

            when(a.getLocation()).thenReturn(new Location(f.world, 1.5, 53, 1.5));
            invoke(f.battles, "tickArenaFloors", 360L);
            verify(a).teleport(eq(new Location(f.world, 1.5, 61.05, 1.5)), eq(TeleportCause.PLUGIN)); assertions++;
            set(match, "status", BattleService.MatchStatus.LOOT);
            invoke(f.battles, "tickArenaFloors", 380L);
            verify(a, times(2)).teleport(any(Location.class), eq(TeleportCause.PLUGIN)); assertions++;
        }
    }

    private static void matchBlockRestrictions() {
        try(var registries=mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
        var access=mock(io.papermc.paper.registry.RegistryAccess.class,RETURNS_DEEP_STUBS);
        registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
        Registry<org.bukkit.block.BlockType> blocks=mock(Registry.class);
        doReturn(blocks).when(access).getRegistry(io.papermc.paper.registry.RegistryKey.BLOCK);
        doReturn(null).when(Registry.BLOCK).getOrThrow(any(net.kyori.adventure.key.Key.class));
        var blockType=mock(org.bukkit.block.BlockType.class);
        when(blocks.get(any(NamespacedKey.class))).thenReturn(blockType);
        doReturn(blockType).when(Registry.BLOCK).get(any(NamespacedKey.class));
        doReturn(null).when(Registry.MENU).getOrThrow(any(net.kyori.adventure.key.Key.class));
        var enderChestType=org.bukkit.event.inventory.InventoryType.ENDER_CHEST;
        for (boolean solo : new boolean[]{true, false}) try (Fixture f = new Fixture()) {
            f.config.set("battles.minimum-players",1);
            invoke(f.battles, "loadDisabledMatchBlocks");
            Player a=f.player("A"), b=f.player("B");
            if(solo) invoke(f.battles,"startSoloMatch",a,b,true);
            else f.start(f.team("A",a),f.team("B",b),true,f.ids(a),f.ids(b));
            Object match=f.active(a); set(match,"cellLease",new ArenaCellService.CellLease("cell",f.world,-64,-64,128,80));
            org.bukkit.block.Block block=mock(org.bukkit.block.Block.class);
            when(block.getWorld()).thenReturn(f.world);
            when(block.getType()).thenReturn(Material.ENDER_CHEST);when(block.getLocation()).thenReturn(new Location(f.world,0,70,0));
            var place=mock(org.bukkit.event.block.BlockPlaceEvent.class);
            when(place.getPlayer()).thenReturn(a);when(place.getBlock()).thenReturn(block);when(place.getBlockPlaced()).thenReturn(block);
            f.battles.onBlockPlace(place);verify(place).setCancelled(true);assertions++;
            var use=mock(org.bukkit.event.player.PlayerInteractEvent.class);
            when(use.getPlayer()).thenReturn(a);when(use.getClickedBlock()).thenReturn(block);when(use.getAction()).thenReturn(org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK);
            f.battles.onDisabledMatchBlockInteract(use);verify(use).setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);assertions++;
            Inventory chest=mock(Inventory.class);when(chest.getType()).thenReturn(enderChestType);
            var open=mock(org.bukkit.event.inventory.InventoryOpenEvent.class);when(open.getPlayer()).thenReturn(a);when(open.getInventory()).thenReturn(chest);
            f.battles.onInventoryOpen(open);verify(open).setCancelled(true);assertions++;
            for (Material material : Material.values()) {
                if (material != Material.SHULKER_BOX && !material.name().endsWith("_SHULKER_BOX")) continue;
                when(block.getType()).thenReturn(material); clearInvocations(place, use, open);
                org.bukkit.block.ShulkerBox holder = mock(org.bukkit.block.ShulkerBox.class);
                when(holder.getType()).thenReturn(material); when(chest.getHolder()).thenReturn(holder);
                when(chest.getType()).thenReturn(org.bukkit.event.inventory.InventoryType.SHULKER_BOX);
                f.battles.onBlockPlace(place); f.battles.onDisabledMatchBlockInteract(use); f.battles.onInventoryOpen(open);
                verify(place).setCancelled(true); verify(use).setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
                verify(open).setCancelled(true); assertions += 3;
            }
            when(block.getType()).thenReturn(Material.ENDER_CHEST); when(chest.getHolder()).thenReturn(null);
            when(chest.getType()).thenReturn(enderChestType);
            var breaking=mock(org.bukkit.event.block.BlockBreakEvent.class);when(breaking.getPlayer()).thenReturn(a);when(breaking.getBlock()).thenReturn(block);
            f.battles.onBlockBreak(breaking);verify(breaking,never()).setCancelled(true);assertions++;
            set(match,"status",BattleService.MatchStatus.LOOT);clearInvocations(use);f.battles.onDisabledMatchBlockInteract(use);
            verify(use,never()).setUseInteractedBlock(any());assertions++;
            f.config.set("battles.disabled-blocks",List.of());invoke(f.battles,"loadDisabledMatchBlocks");clearInvocations(use,place,open);
            f.battles.onDisabledMatchBlockInteract(use);f.battles.onBlockPlace(place);f.battles.onInventoryOpen(open);
            verify(use,never()).setUseInteractedBlock(any());verify(place,never()).setCancelled(true);verify(open,never()).setCancelled(true);assertions+=3;
            f.config.set("battles.disabled-blocks",List.of("ENDER_CHEST","invalid"));invoke(f.battles,"loadDisabledMatchBlocks");
            map(f.battles,"byPlayer").remove(a.getUniqueId());clearInvocations(use);f.battles.onDisabledMatchBlockInteract(use);
            verify(use,never()).setUseInteractedBlock(any());assertions++;
        }
        }
    }

    private static boolean damageBlocked(Fixture f, org.bukkit.entity.Entity source, Player victim, Player causingPlayer) {
        org.bukkit.event.entity.EntityDamageByEntityEvent damage = mock(org.bukkit.event.entity.EntityDamageByEntityEvent.class);
        org.bukkit.damage.DamageSource attribution = mock(org.bukkit.damage.DamageSource.class);
        when(damage.getEntity()).thenReturn(victim); when(damage.getDamager()).thenReturn(source);
        when(damage.getDamageSource()).thenReturn(attribution);
        when(attribution.getCausingEntity()).thenReturn(causingPlayer);
        f.battles.onDamage(damage);
        return mockingDetails(damage).getInvocations().stream().anyMatch(call -> call.getMethod().getName().equals("setCancelled") && Boolean.TRUE.equals(call.getArgument(0)));
    }

    private static void lootLifecycle() {
        for (int duration : new int[]{-1, 0, 100}) try (Fixture f = new Fixture()) {
            f.config.set("battles.loot-duration-seconds", duration);
            Player a = f.player("Winner"), b = f.player("Loser");
            invoke(f.battles, "startSoloMatch", a, b, true); Object match = f.active(a);
            invoke(f.battles, "finishMatch", match, field(match, "teamA"));
            expect(field(match, "status") == (duration > 0 ? BattleService.MatchStatus.LOOT : BattleService.MatchStatus.RESTORING), "configured immediate/timed post-match phase " + duration);
            expect((long) field(match, "lootEndsAt") - (long) field(match, "endedAt") == Math.max(0, duration) * 1000L, "loot deadline uses clamped duration");
            if (duration <= 0) {
                verify(f.messages).send(eq(a), eq("battle.solo-win-immediate"), anyMap()); assertions++;
                clearInvocations(f.messages); invoke(f.battles, "announceMatchResults", match, 10, -10);
                verify(f.messages, never()).lines(eq("battle.match-result-solo-winner-personal"), anyMap()); assertions++;
            }
            invoke(f.battles, "finishMatch", match, field(match, "teamA"));
        }
    }

    private static void historyCallbackLifecycle() {
        try (Fixture f = new Fixture()) {
            Player player = f.player("History"); CompletableFuture<List<TeamService.SoloBattleRow>> rows = new CompletableFuture<>();
            when(f.teams.soloHistory(any(), anyInt(), anyInt())).thenReturn(rows);
            invoke(f.battles, "openSoloHistory", player, 0);
            Inventory menu = player.getOpenInventory().getTopInventory(); clearInvocations(menu);
            when(f.plugin.isEnabled()).thenReturn(false); rows.complete(List.of()); f.drain();
            expect(mockingDetails(menu).getInvocations().isEmpty(), "SQL completion after disable cannot modify history menu");
        }
        try (Fixture f = new Fixture()) {
            Player player = f.player("History"); CompletableFuture<List<TeamService.SoloBattleRow>> rows = new CompletableFuture<>();
            when(f.teams.soloHistory(any(), anyInt(), anyInt())).thenReturn(rows);
            invoke(f.battles, "openSoloHistory", player, 0);
            Inventory menu = player.getOpenInventory().getTopInventory(); clearInvocations(menu);
            rows.complete(List.of()); set(f.battles, "stopping", true); f.drain();
            expect(mockingDetails(menu).getInvocations().isEmpty(), "queued history callback rechecks shutdown at execution");
        }
        try (Fixture f = new Fixture()) {
            Player player = f.player("History"); Team team = f.team("HistoryTeam", player);
            CompletableFuture<List<TeamService.BattleRow>> rows = new CompletableFuture<>();
            when(f.teams.history(any(), anyInt(), anyInt())).thenReturn(rows);
            invoke(f.battles, "openHistory", player, team, 0);
            Inventory menu = player.getOpenInventory().getTopInventory(); clearInvocations(menu);
            when(f.scheduler.runTask(eq(f.plugin), any(Runnable.class))).thenThrow(new org.bukkit.plugin.IllegalPluginAccessException("disabled"));
            expect(rows.complete(List.of()), "history completion survives scheduler rejection");
            expect(mockingDetails(menu).getInvocations().isEmpty(), "rejected history callback does not mutate inventory");
        }
    }

    private static void lateResultInstructions() {
        try (Fixture f = new Fixture()) {
            Player a = f.player("A"), b = f.player("B");
            invoke(f.battles, "startSoloMatch", a, b, true);
            Object match = f.active(a);
            set(match, "winner", field(match, "teamA")); set(match, "status", BattleService.MatchStatus.LOOT);
            when(f.messages.componentLines(eq("battle.match-result-team"), anyMap())).thenReturn(List.of(
                net.kyori.adventure.text.Component.text("🏆 A", net.kyori.adventure.text.format.NamedTextColor.GREEN),
                net.kyori.adventure.text.Component.text("☠ B", net.kyori.adventure.text.format.NamedTextColor.RED)));
            clearInvocations(a, b);
            invoke(f.battles, "announceMatchResults", match, 10, -10);
            var resultLines = org.mockito.ArgumentCaptor.forClass(net.kyori.adventure.text.Component.class);
            verify(a, times(2)).sendMessage(resultLines.capture()); assertions++;
            int icons = 0;
            for (var resultLine : resultLines.getAllValues()) {
                for (var node : resultLine.iterable(net.kyori.adventure.text.ComponentIteratorType.DEPTH_FIRST)) {
                    if (!(node instanceof net.kyori.adventure.text.TextComponent text)) continue;
                    if (text.content().equals("🏆") || text.content().equals("☠")) {
                        icons++;
                        expect(net.kyori.adventure.key.Key.key(text.content().equals("🏆") ? "minecraft:include/unifont" : "minecraft:include/default").equals(text.font()), "result icon uses its built-in Minecraft text font");
                        expect(text.decoration(net.kyori.adventure.text.format.TextDecoration.BOLD) == net.kyori.adventure.text.format.TextDecoration.State.FALSE, "result icon is not bold");
                    } else if (text.content().contains("A") || text.content().contains("B")) {
                        expect(text.font() == null, "player names keep their normal font");
                    }
                }
            }
            expect(icons == 2, "both trophy and skull remain standard Unicode characters");
            var fallbackLines = org.mockito.ArgumentCaptor.forClass(net.kyori.adventure.text.Component.class);
            verify(b, times(2)).sendMessage(fallbackLines.capture());
            var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
            expect(plain.serialize(fallbackLines.getAllValues().get(0)).equals("🏆 A")
                && plain.serialize(fallbackLines.getAllValues().get(1)).equals("☠ B"), "both players receive actual Unicode icons without needing the pack");
            verify(f.messages).lines(eq("battle.match-result-solo-winner-personal"), anyMap()); assertions++;
            clearInvocations(f.messages); set(match, "resultAnnounced", false);
            map(f.battles, "byPlayer").remove(a.getUniqueId());
            invoke(f.battles, "announceMatchResults", match, 10, -10);
            verify(f.messages, never()).lines(eq("battle.match-result-solo-winner-personal"), anyMap()); assertions++;
        }
    }

    private static void queueSettingPersistence() {
        for (boolean success : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                Player a = f.player("A"); f.solo(a);
                CompletableFuture<Void> write = new CompletableFuture<>();
                when(f.queueSettings.constructed().getFirst().save(any(), anyString(), anyBoolean())).thenReturn(write);
                CompletableFuture<Void> applied = f.battles.setQueuesEnabled(false);
                expect(f.battles.configurationSavePending(), "config reload excluded while queue save is pending");
                when(f.plugin.getBattles()).thenReturn(f.battles);
                org.bukkit.command.CommandSender admin = mock(org.bukkit.command.CommandSender.class);
                when(admin.hasPermission("strafesmpcore.admin")).thenReturn(true);
                var command = new cerberooz.cerberooz.strafeSMPCore.command.StrafeSMPCoreCommand(f.plugin, null, f.teams, f.messages, null);
                command.onCommand(admin, mock(org.bukkit.command.Command.class), "strafe", new String[]{"reload"});
                verify(f.messages).send(admin, "reload.busy");
                try { verify(f.plugin, never()).reloadUserConfiguration(); }
                catch (Exception impossible) { throw new AssertionError(impossible); }
                assertions++;
                expect(f.battles.queuesEnabled() && !applied.isDone(), "queue toggle waits for durable save");
                expect(f.battles.setQueuesEnabled(true).isCompletedExceptionally(), "overlapping queue setting rejected");
                if (success) write.complete(null); else write.completeExceptionally(new IllegalStateException("fixture disk unavailable"));
                expect(f.battles.queuesEnabled(), "writer completion cannot mutate Bukkit state before main dispatch");
                f.drain();
                expect(!f.battles.configurationSavePending(), "reload reenabled after success or failure");
                expect(f.battles.queuesEnabled() != success, "queue toggle publication follows save outcome");
                expect(map(f.battles, "soloQueue").isEmpty() == success, "failed toggle preserves existing waiting entry");
                expect(applied.isCompletedExceptionally() != success, "queue toggle completion outcome");
            }
        }
    }

    /** In-process timing only: Mockito and this machine are not a production Paper load test. */
    private static void benchmark() {
        for (boolean solo : List.of(true, false)) {
            try (Fixture f = new Fixture()) {
                when(f.arenas.constructed().getFirst().readyCount()).thenReturn(0);
                f.config.set("battles.minimum-players", 1);
                f.config.set("battles.queue.max-waiting-teams", 300);
                Random random = new Random(731);
                Map<UUID, TeamService.SoloStats> stats = new HashMap<>();
                when(f.teams.soloStats(any(UUID.class))).thenAnswer(call -> stats.get(call.getArgument(0)));
                for (int i = 0; i < 300; i++) {
                    Player player = f.player("Scale" + i); int points = random.nextInt(10000);
                    stats.put(player.getUniqueId(), new TeamService.SoloStats(points, 0, 0));
                    if (solo) f.solo(player);
                    else { Team team = f.team("Team" + i, player); team.setPoints(points); f.teamQueue(team, player); }
                }
                long[] samples = new long[8];
                for (int i = -2; i < samples.length; i++) {
                    long begin = System.nanoTime();
                    invoke(f.battles, solo ? "tickSoloQueue" : "tickQueue", System.currentTimeMillis() + 11000);
                    if (i >= 0) samples[i] = System.nanoTime() - begin;
                    clearInvocations(f.teams, f.alliances);
                }
                Arrays.sort(samples);
                expect(map(f.battles, solo ? "soloQueue" : "queue").size() == 300, "scale keeps all capped waiting entries");
                System.out.printf(Locale.ROOT, "%s: 300 entries / 44,850 potential pairs, median %.2f ms, max %.2f ms (8 samples; mocked Bukkit; no arenas available)%n",
                    solo ? "Solo" : "Team", samples[4] / 1e6, samples[7] / 1e6);
                // Exercise full pair planning as well: initial capacity is available,
                // then another reservation consumes it before the assignment loop.
                java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger();
                when(f.arenas.constructed().getFirst().readyCount()).thenAnswer(call -> probes.getAndIncrement() == 0 ? 1 : 0);
                for (int i = -2; i < samples.length; i++) {
                    probes.set(0); long begin = System.nanoTime();
                    invoke(f.battles, solo ? "tickSoloQueue" : "tickQueue", System.currentTimeMillis() + 11000);
                    if (i >= 0) samples[i] = System.nanoTime() - begin;
                    clearInvocations(f.teams, f.alliances);
                }
                Arrays.sort(samples);
                System.out.printf(Locale.ROOT, "%s full pair planning: median %.2f ms, max %.2f ms (mocked services overhead; NOT a Paper timing prediction)%n",
                    solo ? "Solo" : "Team", samples[4] / 1e6, samples[7] / 1e6);
            }
        }
    }

    @SuppressWarnings("unchecked") private static <K,V> Map<K,V> map(Object target, String name) { return (Map<K,V>) field(target, name); }
    private static Object field(Object target, String name) {
        try { Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static void set(Object target, String name, Object value) {
        try { Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static Object construct(String name, Object... args) {
        Class<?> type = Arrays.stream(BattleService.class.getDeclaredClasses()).filter(c -> c.getSimpleName().equals(name)).findFirst().orElseThrow();
        try { Constructor<?> constructor = Arrays.stream(type.getDeclaredConstructors()).filter(c -> c.getParameterCount() == args.length).findFirst().orElseThrow(); constructor.setAccessible(true); return constructor.newInstance(args); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static Object invoke(Object target, String name, Object... args) {
        Method method = Arrays.stream(target.getClass().getDeclaredMethods()).filter(m -> m.getName().equals(name) && m.getParameterCount() == args.length
                && compatible(m.getParameterTypes(), args)).findFirst().orElseThrow(() -> new AssertionError("Missing method " + name));
        try {
            method.setAccessible(true);
            Object result = method.invoke(target, args);
            // Advance the next sweep after the deterministic worker has completed.
            if (name.equals("tickSoloQueue")) method.invoke(target, args);
            return result;
        }
        catch (InvocationTargetException e) { throw new AssertionError(name, e.getCause()); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static boolean compatible(Class<?>[] types, Object[] args) {
        for (int i = 0; i < types.length; i++) if (args[i] != null && !types[i].isInstance(args[i])
                && !(types[i] == boolean.class && args[i] instanceof Boolean) && !(types[i] == long.class && args[i] instanceof Long)
                && !(types[i] == int.class && args[i] instanceof Integer)) return false;
        return true;
    }
    private static void expect(boolean condition, String description) {
        assertions++; if (!condition) throw new AssertionError(description);
    }
}
