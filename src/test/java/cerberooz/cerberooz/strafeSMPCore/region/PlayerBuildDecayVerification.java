package cerberooz.cerberooz.strafeSMPCore.region;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.Barrel;
import org.bukkit.block.data.BlockData;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.*;

final class PlayerBuildDecayVerification {
    private static int assertions;

    static int run() throws Exception {
        check(PlayerBuildDecay.Placement.read("STONE:123").deadline() == 123
                && PlayerBuildDecay.Placement.read("STONE:123").material() == Material.STONE,
                "Persistent placement keeps type and absolute deadline");
        check(PlayerBuildDecay.Placement.read("invalid") == null
                && PlayerBuildDecay.Placement.read("STONE:-1") == null,
                "Invalid placement data cannot schedule writes");
        try (Fixture f = new Fixture()) {
            when(f.flags.decaySeconds(f.block)).thenReturn(0);
            f.place();
            check(!f.data.containsKey(f.tag), "Unflagged regions create no decay records");
            when(f.flags.decaySeconds(f.block)).thenReturn(300);
            f.place();
            var placement = PlayerBuildDecay.Placement.read((String) f.data.get(f.tag));
            check(placement != null && placement.deadline() > System.currentTimeMillis(), "Flagged placements get persistent deadlines without a snapshot");
            f.ticks();
            check(f.material.get() == Material.STONE, "Future deadline cannot remove a placement");
            f.worker.forget(f.block);
            f.ticks();
            check(f.material.get() == Material.STONE && !f.data.containsKey(f.tag), "Removed or replaced placement cannot decay later");
        }
        try (Fixture f = new Fixture()) {
            f.expired();
            f.ticks();
            check(f.material.get() == Material.AIR && !f.data.containsKey(f.tag), "Expired placement decays with no player proximity requirement");
            verify(f.block, never()).breakNaturally();
            check(!f.data.containsKey(new NamespacedKey(f.plugin, "rp_0")), "Decay invalidates restore provenance");
        }
        try (Fixture f = new Fixture()) {
            f.expired();
            when(f.flags.decaySeconds(f.block)).thenReturn(0);
            f.ticks();
            check(f.material.get() == Material.STONE && !f.data.containsKey(f.tag), "Disabling the flag revalidates and skips pending decay");
        }
        try (Fixture f = new Fixture()) {
            f.expired();
            f.material.set(Material.DIAMOND_BLOCK);
            f.ticks();
            check(f.material.get() == Material.DIAMOND_BLOCK, "A changed block does not inherit the old placement's decay");
        }
        try (Fixture f = new Fixture()) {
            f.material.set(Material.BARREL);
            Barrel barrel = mock(Barrel.class);
            Inventory inventory = mock(Inventory.class);
            when(f.block.getState(false)).thenReturn(barrel);
            when(barrel.getInventory()).thenReturn(inventory);
            when(inventory.isEmpty()).thenReturn(false);
            f.expired(); f.ticks();
            check(f.material.get() == Material.BARREL && f.data.containsKey(f.tag), "Nonempty containers defer without losing their placement record");
        }
        try (Fixture f = new Fixture()) {
            f.expired();
            f.worker.close();
            PlayerBuildDecay restarted = new PlayerBuildDecay(f.plugin, f.flags);
            f.worker = restarted;
            f.ticks();
            check(f.material.get() == Material.AIR, "Restart discovers persisted deadlines in already loaded chunks");
        }
        try (Fixture f = new Fixture()) {
            f.expired();
            when(f.world.isChunkLoaded(0, 0)).thenReturn(false);
            clearInvocations(f.world);
            f.ticks();
            verify(f.world, never()).getChunkAt(anyInt(), anyInt());
            check(f.data.containsKey(f.tag) && f.material.get() == Material.STONE, "Unloaded chunks retain records without being loaded or ticketed");
        }
        try (Fixture f = new Fixture()) {
            f.expired();
            f.bukkit.when(Bukkit::getAverageTickTime).thenReturn(60.0);
            f.ticks();
            check(f.material.get() == Material.STONE && f.data.containsKey(f.tag), "High server load pauses decay without dropping persistent state");
        }
        paired(false);
        paired(true);
        try (Fixture f = new Fixture()) {
            f.expired();
            Block destination = mock(Block.class);
            when(destination.getChunk()).thenReturn(f.chunk);
            when(destination.getWorld()).thenReturn(f.world);
            when(destination.getX()).thenReturn(1);
            when(f.block.getRelative(org.bukkit.block.BlockFace.EAST)).thenReturn(destination);
            var event = mock(org.bukkit.event.block.BlockPistonExtendEvent.class);
            when(event.getBlocks()).thenReturn(List.of(f.block));
            when(event.getDirection()).thenReturn(org.bukkit.block.BlockFace.EAST);
            String record = (String) f.data.get(f.tag);
            f.worker.piston(event);
            check(!f.data.containsKey(f.tag) && record.equals(f.data.get(new NamespacedKey(f.plugin, "rpd_1"))),
                    "Pistons move the original deadline instead of leaving stale ownership behind");
        }
        return assertions;
    }

    private static void paired(boolean disabledPartner) throws Exception {
        try (Fixture f = new Fixture()) {
            f.material.set(Material.RED_BED);
            var foot = mock(org.bukkit.block.data.type.Bed.class);
            when(foot.getPart()).thenReturn(org.bukkit.block.data.type.Bed.Part.FOOT);
            when(foot.getFacing()).thenReturn(org.bukkit.block.BlockFace.EAST);
            when(f.block.getBlockData()).thenReturn(foot);
            Block head = mock(Block.class);
            AtomicReference<Material> headMaterial = new AtomicReference<>(Material.RED_BED);
            when(head.getType()).thenAnswer(call -> headMaterial.get());
            when(head.getChunk()).thenReturn(f.chunk);
            when(head.getWorld()).thenReturn(f.world);
            when(head.getX()).thenReturn(1);
            when(f.chunk.getBlock(1, 0, 0)).thenReturn(head);
            when(f.block.getRelative(org.bukkit.block.BlockFace.EAST)).thenReturn(head);
            var headData = mock(org.bukkit.block.data.type.Bed.class);
            when(headData.getPart()).thenReturn(org.bukkit.block.data.type.Bed.Part.HEAD);
            when(headData.getFacing()).thenReturn(org.bukkit.block.BlockFace.EAST);
            when(head.getBlockData()).thenReturn(headData);
            when(head.getRelative(org.bukkit.block.BlockFace.WEST)).thenReturn(f.block);
            doAnswer(call -> { headMaterial.set(call.getArgument(0)); return null; }).when(head).setType(any(Material.class), anyBoolean());
            when(f.flags.decaySeconds(head)).thenReturn(disabledPartner ? 0 : 300);
            f.expired();
            f.data.put(new NamespacedKey(f.plugin, "rpd_1"), f.data.get(f.tag));
            f.ticks();
            check(disabledPartner ? f.material.get() == Material.RED_BED && headMaterial.get() == Material.RED_BED
                            : f.material.get() == Material.AIR && headMaterial.get() == Material.AIR,
                    disabledPartner ? "Paired decay does not cross a flag-disabled boundary" : "Both bed halves decay together without drops");
            if (disabledPartner) check(!f.data.containsKey(f.tag), "Disabled paired blocks leave no endlessly retried orphan record");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final JavaPlugin plugin = mock(JavaPlugin.class, RETURNS_DEEP_STUBS);
        final RegionFlags flags = mock(RegionFlags.class);
        final World world = mock(World.class);
        final Chunk chunk = mock(Chunk.class);
        final Block block = mock(Block.class);
        final AtomicReference<Material> material = new AtomicReference<>(Material.STONE);
        final PersistentDataContainer pdc = mock(PersistentDataContainer.class);
        final Map<NamespacedKey, Object> data = new HashMap<>();
        final org.mockito.MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
        final NamespacedKey tag;
        PlayerBuildDecay worker;
        Fixture() {
            when(plugin.getName()).thenReturn("StrafeSMPCore");
            when(plugin.namespace()).thenReturn("strafesmpcore");
            tag = new NamespacedKey(plugin, "rpd_0");
            UUID uuid = UUID.randomUUID();
            when(world.getUID()).thenReturn(uuid);
            when(world.getMaxHeight()).thenReturn(256);
            when(world.isChunkLoaded(0, 0)).thenReturn(true);
            when(world.getChunkAt(0, 0)).thenReturn(chunk);
            when(world.getLoadedChunks()).thenReturn(new Chunk[]{chunk});
            when(chunk.getWorld()).thenReturn(world);
            when(chunk.getPersistentDataContainer()).thenReturn(pdc);
            when(chunk.getBlock(0, 0, 0)).thenReturn(block);
            when(block.getChunk()).thenReturn(chunk);
            when(block.getWorld()).thenReturn(world);
            when(block.getType()).thenAnswer(call -> material.get());
            when(block.getBlockData()).thenReturn(mock(BlockData.class));
            doAnswer(call -> { material.set(call.getArgument(0)); return null; }).when(block).setType(any(Material.class), anyBoolean());
            when(pdc.getKeys()).thenAnswer(call -> new HashSet<>(data.keySet()));
            when(pdc.get(any(), eq(PersistentDataType.STRING))).thenAnswer(call -> data.get(call.getArgument(0)));
            when(pdc.has(any(), eq(PersistentDataType.BYTE))).thenAnswer(call -> data.containsKey(call.getArgument(0)));
            doAnswer(call -> { data.put(call.getArgument(0), call.getArgument(2)); return null; }).when(pdc).set(any(), any(), any());
            doAnswer(call -> { data.remove(call.getArgument(0)); return null; }).when(pdc).remove(any());
            when(flags.decaySeconds(block)).thenReturn(300);
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), eq(1L), eq(1L))).thenReturn(mock(BukkitTask.class));
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getWorlds).thenReturn(List.of(world));
            bukkit.when(() -> Bukkit.getWorld(uuid)).thenReturn(world);
            bukkit.when(Bukkit::getAverageTickTime).thenReturn(10.0);
            bukkit.when(Bukkit::getTPS).thenReturn(new double[]{20, 20, 20});
            worker = new PlayerBuildDecay(plugin, flags);
        }
        void place() {
            BlockPlaceEvent event = mock(BlockPlaceEvent.class);
            when(event.getBlockPlaced()).thenReturn(block);
            worker.placed(event);
        }
        void expired() {
            place();
            data.put(tag, new PlayerBuildDecay.Placement(material.get(), System.currentTimeMillis() - 1000).encode());
            data.put(new NamespacedKey(plugin, "rp_0"), "baseline:STONE:0");
        }
        void ticks() throws Exception {
            var tick = PlayerBuildDecay.class.getDeclaredMethod("tick"); tick.setAccessible(true);
            for (int i = 0; i < 80; i++) tick.invoke(worker);
        }
        @Override public void close() { worker.close(); bukkit.close(); }
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); assertions++; }
}
