package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.mockito.Mockito.*;

/** Real overflow packing and commits; Bukkit world snapshots/inventories are mocked. */
public final class MatchDeathBarrelsVerification {
    private static int checks;
    private static final Map<ItemStack, String> identities = new IdentityHashMap<>();

    public static void main(String[] args) {
        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            Registry<org.bukkit.block.BlockType> blockRegistry = Registry.BLOCK;
            doReturn(null).when(blockRegistry).getOrThrow(any(net.kyori.adventure.key.Key.class));
            Map<NamespacedKey, org.bukkit.block.BlockType> types = new HashMap<>();
            doAnswer(call -> types.computeIfAbsent(call.getArgument(0), key -> {
                var type = mock(org.bukkit.block.BlockType.class);
                when(type.getHardness()).thenReturn(key.getKey().equals("bedrock") ? -1f : 1f);
                return type;
            })).when(blockRegistry).get(any(NamespacedKey.class));
            stackedOverflow(); liveInventoryCommits(); failures(); exclusionsAndBoundaries(); overflowAudits();
        }
        System.out.println("Death-barrel verification passed: " + checks + " assertions (mocked world/snapshot boundaries)");
    }

    private static ItemStack item(String identity, int amount, int maximum) {
        ItemStack stack = mock(ItemStack.class);
        AtomicInteger quantity = new AtomicInteger(amount);
        identities.put(stack, identity);
        when(stack.getAmount()).thenAnswer(call -> quantity.get());
        when(stack.getMaxStackSize()).thenReturn(maximum);
        when(stack.isEmpty()).thenAnswer(call -> quantity.get() <= 0);
        when(stack.clone()).thenAnswer(call -> item(identity, quantity.get(), maximum));
        when(stack.isSimilar(any(ItemStack.class))).thenAnswer(call -> identity.equals(identities.get(call.getArgument(0))));
        doAnswer(call -> { quantity.set(call.getArgument(0)); return null; }).when(stack).setAmount(anyInt());
        return stack;
    }

    private static final class Fixture {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final World world = mock(World.class);
        final Player player = mock(Player.class);
        final PlayerDeathEvent death = mock(PlayerDeathEvent.class);
        final Map<Integer, Cell> cells = new TreeMap<>();
        // Paper exposes death drops through this transforming list, not an ArrayList.
        final List<ItemStack> drops = new io.papermc.paper.util.TransformingRandomAccessList<>(
            new ArrayList<NativeDrop>(), NativeDrop::stack, NativeDrop::new);
        final List<ItemStack> kept = new ArrayList<>();
        final List<Runnable> audits = new ArrayList<>();
        final MatchDeathBarrels service;
        int failedUpdateY = Integer.MIN_VALUE, failedFillY = Integer.MIN_VALUE;
        int ignoredFillY = Integer.MIN_VALUE, clearedByPlacementY = Integer.MIN_VALUE;
        int partialFillY = Integer.MIN_VALUE, rollbackSpilled;
        boolean discardSnapshotContents;
        int y = 64;

        Fixture() {
            when(plugin.getName()).thenReturn("StrafeSMPCore"); when(plugin.namespace()).thenReturn("strafesmpcore");
            when(plugin.getLogger()).thenReturn(mock(Logger.class));
            when(plugin.isEnabled()).thenReturn(true);
            Server server = mock(Server.class);
            var scheduler = mock(org.bukkit.scheduler.BukkitScheduler.class);
            when(plugin.getServer()).thenReturn(server); when(server.getScheduler()).thenReturn(scheduler);
            when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), anyLong())).thenAnswer(call -> {
                audits.add(call.getArgument(1)); return mock(org.bukkit.scheduler.BukkitTask.class);
            });
            when(world.getMinHeight()).thenReturn(-64); when(world.getMaxHeight()).thenReturn(320);
            when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
            when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(call -> cell(call.getArgument(1)).block);
            when(player.getName()).thenReturn("Victim");
            when(player.getLocation()).thenAnswer(call -> new Location(world, 3.5, y, 4.5));
            when(death.getEntity()).thenReturn(player); when(death.getDrops()).thenReturn(drops); when(death.getItemsToKeep()).thenReturn(kept);
            service = new MatchDeathBarrels(plugin);
        }

        Cell cell(int at) { return cells.computeIfAbsent(at, Cell::new); }
        void add(int count) { for (int n = 0; n < count; n++) drops.add(item("enchanted-item-" + n, 1, 1)); }
        void store() { service.store(UUID.randomUUID(), death); }
        void audit() { List.copyOf(audits).forEach(Runnable::run); audits.clear(); }
        int barrels() { return (int)cells.values().stream().filter(c -> c.type == Material.BARREL).count(); }
        int storedAmount() { return cells.values().stream().mapToInt(c -> Arrays.stream(c.contents).filter(Objects::nonNull).mapToInt(ItemStack::getAmount).sum()).sum(); }
        int remainingAmount() { return drops.stream().mapToInt(ItemStack::getAmount).sum(); }

        final class Cell {
            final Block block = mock(Block.class);
            final int height;
            Material type = Material.AIR;
            ItemStack[] contents = new ItemStack[27];
            String marker;

            Cell(int height) {
                this.height = height;
                when(block.getWorld()).thenReturn(world); when(block.getX()).thenReturn(3); when(block.getZ()).thenReturn(4);
                when(block.getType()).thenAnswer(call -> type);
                when(block.getState()).thenAnswer(call -> state());
                when(block.getState(false)).thenAnswer(call -> state());
                doAnswer(call -> {
                    type = call.getArgument(0); contents = new ItemStack[27]; marker = null;
                    if(height==clearedByPlacementY)cell(height-1).contents=new ItemStack[27];
                    return null;
                })
                    .when(block).setType(any(Material.class), eq(false));
            }

            BlockState state() {
                if (type == Material.BARREL) return barrel();
                BlockState state = mock(BlockState.class); Material original = type;
                when(state.getBlock()).thenReturn(block);
                when(state.update(true, false)).thenAnswer(call -> {
                    if(type==Material.BARREL)rollbackSpilled+=Arrays.stream(contents).filter(Objects::nonNull).mapToInt(ItemStack::getAmount).sum();
                    type = original; contents = new ItemStack[27]; marker = null; return true;
                });
                return state;
            }

            Barrel barrel() {
                Barrel state = mock(Barrel.class);
                Inventory snapshot = mock(Inventory.class);
                Inventory live = mock(Inventory.class);
                ItemStack[][] staged = {contents.clone()};
                PersistentDataContainer data = mock(PersistentDataContainer.class);
                String[] stagedMarker = {marker};
                when(state.getBlock()).thenReturn(block); when(state.getSnapshotInventory()).thenReturn(snapshot);
                when(state.getInventory()).thenReturn(live);
                when(live.getSize()).thenReturn(27);
                when(live.getContents()).thenAnswer(call -> contents.clone());
                doAnswer(call -> {contents=new ItemStack[27];return null;}).when(live).clear();
                doAnswer(call -> {
                    if(height==failedFillY)throw new IllegalStateException("simulated overflow fill failure");
                    if(height==partialFillY){
                        contents[0]=((ItemStack[])call.getArgument(0))[0];
                        throw new IllegalStateException("simulated partial inventory write");
                    }
                    if(height!=ignoredFillY)contents=((ItemStack[])call.getArgument(0)).clone();
                    return null;
                }).when(live).setContents(any(ItemStack[].class));
                when(snapshot.getSize()).thenReturn(27);
                doAnswer(call -> {
                    if (height == failedFillY) throw new IllegalStateException("simulated overflow fill failure");
                    staged[0] = ((ItemStack[])call.getArgument(0)).clone(); return null;
                }).when(snapshot).setContents(any(ItemStack[].class));
                when(state.getPersistentDataContainer()).thenReturn(data);
                doAnswer(call -> { stagedMarker[0] = call.getArgument(2); return null; })
                    .when(data).set(any(NamespacedKey.class), eq(PersistentDataType.STRING), anyString());
                when(data.has(any(NamespacedKey.class), eq(PersistentDataType.STRING))).thenAnswer(call -> stagedMarker[0] != null);
                when(data.get(any(NamespacedKey.class), eq(PersistentDataType.STRING))).thenAnswer(call -> stagedMarker[0]);
                when(state.update(true, false)).thenAnswer(call -> {
                    if (height == failedUpdateY) return false;
                    contents = discardSnapshotContents ? new ItemStack[27] : staged[0].clone();
                    marker = stagedMarker[0]; return true;
                });
                return state;
            }
        }
    }

    private record NativeDrop(ItemStack stack) { }

    private static void stackedOverflow() {
        for (int amount : new int[]{1, 27, 28, 40, 54, 55}) {
            Fixture f = new Fixture(); f.add(amount); f.store();
            check(f.barrels() == (amount + 26) / 27, "overflow creates the exact number of stacked barrels for " + amount + " items");
            check(f.remainingAmount() == 0 && f.storedAmount() == amount, "all loot is stored exactly once for " + amount + " items");
            for (int n = 0; n < amount; n++) {
                ItemStack stored = f.cell(64 + n / 27).contents[n % 27];
                check(identities.get(stored).equals("enchanted-item-" + n), "overflow preserves each item's identity/metadata");
            }
            for (int n = 0; n < f.barrels(); n++) check(f.service.isDeathBarrel(f.cell(64 + n).state()), "every stacked barrel retains its match marker");
            f.audit(); verify(f.plugin.getLogger(), never()).warning(anyString()); checks++;
        }
        Fixture f = new Fixture(); f.drops.add(item("custom-oversized", 1800, 128)); f.store();
        check(f.barrels() == 2 && f.storedAmount() == 1800 && f.remainingAmount() == 0, "oversized custom stack uses consistent 64-item barrel packing and spawns overflow");
        check(f.cells.values().stream().flatMap(c -> Arrays.stream(c.contents)).filter(Objects::nonNull).allMatch(s -> s.getAmount() <= 64), "barrel stacks remain within ordinary container limits");
    }

    private static void liveInventoryCommits() {
        Fixture snapshots = new Fixture(); snapshots.add(40); snapshots.discardSnapshotContents=true; snapshots.store();
        check(snapshots.barrels()==2&&snapshots.storedAmount()==40&&snapshots.remainingAmount()==0,
            "loot is written to real inventories even when snapshot updates omit contents");
        Fixture neighbour = new Fixture(); neighbour.add(40); neighbour.clearedByPlacementY=65; neighbour.store();
        check(neighbour.barrels()==2&&neighbour.storedAmount()==40&&neighbour.remainingAmount()==0,
            "all shells are placed before neighbour placement can erase committed loot");
        Fixture ignored = new Fixture(); ignored.add(40); ignored.ignoredFillY=65; ignored.store();
        check(ignored.barrels()==1&&ignored.storedAmount()==27&&ignored.remainingAmount()==13,
            "silent upper-inventory write failure restores the uncommitted block and preserves overflow drops");
        verify(ignored.plugin.getLogger()).log(eq(java.util.logging.Level.WARNING),contains("stage=verify"),any(RuntimeException.class));checks++;
        Fixture partial = new Fixture(); partial.add(40); partial.partialFillY=65; partial.store();
        check(partial.storedAmount()==27&&partial.remainingAmount()==13&&partial.rollbackSpilled==0,
            "rollback clears partially written upper inventory before block replacement can duplicate its drops");
    }

    private static void failures() {
        for (boolean fillFailure : new boolean[]{false, true}) {
            Fixture f = new Fixture(); f.add(40);
            if (fillFailure) f.failedFillY = 65; else f.failedUpdateY = 65;
            f.store();
            check(f.cell(64).type == Material.BARREL && f.cell(65).type == Material.AIR, "overflow failure preserves lower barrel and rolls back only uncommitted upper block");
            check(f.storedAmount() == 27 && f.remainingAmount() == 13, "overflow failure neither loses nor duplicates loot");
            verify(f.plugin.getLogger()).log(eq(java.util.logging.Level.WARNING), contains("barrel=2/2"), any(RuntimeException.class)); checks++;
        }
        Fixture first = new Fixture(); first.add(40); first.failedUpdateY = 64; first.store();
        check(first.barrels() == 0 && first.remainingAmount() == 40, "first placement failure retains all death drops");
        Fixture tooMany = new Fixture(); tooMany.drops.add(item("over-limit", 1729, 1)); tooMany.store();
        check(tooMany.barrels() == 0 && tooMany.remainingAmount() == 1729, "pathological drop counts stay bounded without losing items");
    }

    private static void exclusionsAndBoundaries() {
        Fixture retained = new Fixture(); retained.drops.add(item("gem", 10, 64)); retained.kept.add(item("gem", 3, 64)); retained.store();
        check(retained.storedAmount() == 7 && retained.remainingAmount() == 0, "individually retained items are excluded from barrel loot");
        for (int mode = 0; mode < 3; mode++) {
            Fixture skipped = new Fixture(); skipped.add(40);
            if (mode == 0) when(skipped.death.isCancelled()).thenReturn(true);
            else if (mode == 1) when(skipped.death.getKeepInventory()).thenReturn(true);
            else when(skipped.world.isChunkLoaded(anyInt(), anyInt())).thenReturn(false);
            skipped.store();check(skipped.barrels() == 0 && skipped.remainingAmount() == 40, "cancelled/retained/unloaded deaths preserve ordinary handling");
        }
        Fixture obstructed = new Fixture(); obstructed.add(40); obstructed.cell(65).type = Material.BARREL; obstructed.store();
        check(obstructed.cell(65).marker == null && obstructed.cell(66).type == Material.BARREL && obstructed.cell(67).type == Material.BARREL,
            "existing container is preserved and full overflow column moves above it");
        Fixture bedrock = new Fixture(); bedrock.add(40); bedrock.cell(65).type = Material.BEDROCK; bedrock.store();
        check(bedrock.cell(65).type == Material.BEDROCK && bedrock.cell(66).type == Material.BARREL && bedrock.cell(67).type == Material.BARREL,
            "stacked placement preserves unbreakable blocks");
        Fixture ceiling = new Fixture(); ceiling.y = 319; ceiling.add(40); ceiling.store();
        check(ceiling.cell(318).type == Material.BARREL && ceiling.cell(319).type == Material.BARREL && !ceiling.cells.containsKey(320), "overflow fits below the build-height ceiling");
    }

    private static void overflowAudits() {
        Fixture removed = new Fixture(); removed.add(40); removed.store();
        removed.cell(65).type = Material.AIR; removed.audit();
        verify(removed.plugin.getLogger(), times(1)).warning(contains("changed-barrels=[2:AIR]")); checks++;
        check(removed.cell(65).type == Material.AIR, "diagnostics never recreate a barrel or duplicate dropped contents");

        Fixture lateDrops = new Fixture(); lateDrops.add(40); lateDrops.store();
        lateDrops.drops.add(item("late-drop", 1, 1)); lateDrops.audit();
        verify(lateDrops.plugin.getLogger()).warning(contains("added-drop-stacks=1")); checks++;
        check(lateDrops.remainingAmount() == 1 && lateDrops.storedAmount() == 40, "late-event diagnostics preserve external drops without copying them");
        Fixture lateOverflow = new Fixture(); lateOverflow.add(27); lateOverflow.store();
        lateOverflow.drops.add(item("late-overflow", 1, 1)); lateOverflow.audit();
        verify(lateOverflow.plugin.getLogger()).warning(contains("added-drop-stacks=1")); checks++;

        Fixture reset = new Fixture(); reset.add(40);
        boolean[] active = {true}; reset.service.store(UUID.randomUUID(), reset.death, () -> active[0]);
        active[0] = false; reset.cell(65).type = Material.AIR; reset.audit();
        verify(reset.plugin.getLogger(), never()).warning(anyString()); checks++;

        Fixture shutdown = new Fixture(); shutdown.add(40); shutdown.store();
        when(shutdown.plugin.isEnabled()).thenReturn(false); shutdown.cell(65).type = Material.AIR; shutdown.audit();
        verify(shutdown.plugin.getLogger(), never()).warning(anyString()); checks++;

        Fixture unloaded = new Fixture(); unloaded.add(40); unloaded.store();
        when(unloaded.world.isChunkLoaded(anyInt(), anyInt())).thenReturn(false); unloaded.cell(65).type = Material.AIR; unloaded.audit();
        verify(unloaded.plugin.getLogger(), never()).warning(anyString()); checks++;
    }

    private static void check(boolean condition, String message) { checks++; if (!condition) throw new AssertionError(message); }
}
