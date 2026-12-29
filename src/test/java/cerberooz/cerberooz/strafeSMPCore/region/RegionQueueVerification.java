package cerberooz.cerberooz.strafeSMPCore.region;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.*;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import static org.mockito.Mockito.*;

final class RegionQueueVerification {
    private static int assertions;
    private static final Class<?> REGION = nested("Region");

    static int run() throws Exception {
        RegionPlus module = mock(RegionPlus.class, CALLS_REAL_METHODS);
        StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.namespace()).thenReturn("strafesmpcore");
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("RegionQueueVerification"));
        set(module, "plugin", plugin);
        set(module, "messages", mock(Messages.class));
        set(module, "saving", new CompletableFuture<>());
        set(module, "confirmations", new HashMap<UUID, String>());
        set(module, "discoveries", new LinkedHashMap<>());
        World world = mock(World.class);
        UUID worldId = UUID.randomUUID();
        when(world.getUID()).thenReturn(worldId);
        when(world.getPlayers()).thenReturn(List.of());
        var constructor = REGION.getDeclaredConstructor(RegionStorage.Id.class);
        constructor.setAccessible(true);
        var id = new RegionStorage.Id(worldId, "warzone");
        Object region = constructor.newInstance(id);
        set(region, "enabled", true);
        set(region, "active", true);
        set(region, "autoRestore", true);
        set(region, "revision", UUID.randomUUID().toString());
        set(module, "regions", Map.of(id, region));
        Map<Long, Long> dirty = get(region, "dirty");
        Set<Long> full = get(region, "fullPending");
        Map<Long, Long> retry = get(region, "retry");
        Map<Long, String> reasons = get(region, "retryReasons");
        long first = 1L, second = 2L;
        long now = System.currentTimeMillis();
        dirty.put(first, now);
        dirty.put(second, now - 1_800_000);
        var index = RegionStorage.ChunkIndex.from(new RegionStorage.Palette(List.of(
                new RegionStorage.Block(0, "minecraft:stone", null, null, null))));
        set(region, "chunks", Map.of(first, index, second, index));
        Method chunks = method("queuedChunks", REGION);
        Method status = method("chunkStatus", REGION, World.class, long.class, long.class);
        Method request = method("restoreChunkNow", REGION, World.class, long.class);
        Method timer = method("remainingRestoreTime", long.class, long.class);
        Method render = method("renderQueue", Inventory.class, World.class, REGION, long.class);
        check(timer.invoke(null, now, now).equals("30m 0s"), "Countdown begins at the first edit");
        check(timer.invoke(null, now, now + 1_800_000).equals("ready now"), "Countdown ends at eligibility");

        PluginManager plugins = mock(PluginManager.class);
        when(plugins.isPluginEnabled("WorldGuard")).thenReturn(true);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        List<Runnable> tasks = new ArrayList<>();
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            tasks.add(call.getArgument(1)); return mock(org.bukkit.scheduler.BukkitTask.class);
        });
        Player viewer = mock(Player.class);
        when(viewer.getUniqueId()).thenReturn(UUID.randomUUID());
        when(viewer.isOnline()).thenReturn(true);
        when(viewer.hasPermission("strafe.region.admin")).thenReturn(true);
        when(viewer.getLocation()).thenReturn(new Location(world, 8, 70, 24));

        try (var bukkit = mockStatic(Bukkit.class);
             var items = mockConstruction(ItemStack.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(world);
            when(world.getPlayers()).thenReturn(List.of(viewer));
            check(status.invoke(module, region, world, first, now).equals("Players nearby; waiting for first-edit timer"),
                    "Automatic repair uses the first-edit countdown while a player is nearby");
            check(status.invoke(module, region, world, second, now).equals("Ready"), "Due chunk is ready");
            when(world.getPlayers()).thenReturn(List.of());
            check(status.invoke(module, region, world, first, now).equals("Ready"),
                    "An empty area makes a newly edited chunk immediately eligible");
            retry.put(second, now + 5000);
            reasons.put(second, "Waiting for a nonempty container to be cleared");
            check(status.invoke(module, region, world, second, now).toString().contains("nonempty container"), "Queue shows the selected chunk's retry reason");
            retry.clear(); reasons.clear();
            set(module, "loadPaused", true);
            request.invoke(module, region, world, first);
            check(full.equals(Set.of(first)) && dirty.size() == 2, "Restore now targets only the selected dirty chunk");
            check(status.invoke(module, region, world, first, now).equals("Paused for server load"), "Immediate requests respect load pauses");
            check(((List<?>) chunks.invoke(module, region)).equals(List.of(first, second)), "Manual requests appear first without duplicate dirty entries");
            set(module, "loadPaused", false);
            when(world.getPlayers()).thenReturn(List.of(viewer));
            check(status.invoke(module, region, world, first, now).equals("Ready"), "Forced chunk reset is eligible with nearby players");
            set(region, "paused", true);
            request.invoke(module, region, world, first);
            verify(world, never()).getChunkAtAsync(anyInt(), anyInt(), anyBoolean(), anyBoolean());
            assertions++;
            when(world.getPlayers()).thenReturn(List.of());
            set(region, "paused", true);

            var queueType = nested("QueueMenu");
            var queueConstructor = queueType.getDeclaredConstructors()[0];
            queueConstructor.setAccessible(true);
            Object holder = queueConstructor.newInstance(id, 0);
            Inventory inventory = mock(Inventory.class);
            when(inventory.getHolder()).thenReturn((InventoryHolder) holder);
            InventoryView view = mock(InventoryView.class);
            when(view.getTopInventory()).thenReturn(inventory);
            when(viewer.getOpenInventory()).thenReturn(view);
            render.invoke(module, inventory, world, region, now);
            check(((List<?>) get(holder, "chunks")).equals(List.of(first, second)), "Rendered slots keep their actual chunk identities");
            InventoryClickEvent click = mock(InventoryClickEvent.class);
            when(click.getView()).thenReturn(view);
            when(click.getWhoClicked()).thenReturn(viewer);
            when(click.getRawSlot()).thenReturn(1);
            when(click.isRightClick()).thenReturn(true);
            module.queueClick(click);
            tasks.removeFirst().run();
            check(!full.contains(second), "First restore click asks for confirmation before changing the queue");
            module.queueClick(click);
            tasks.removeFirst().run();
            check(full.equals(Set.of(first, second)), "Confirmed GUI action queues the chunk shown in that slot");
            verify(click, times(2)).setCancelled(true); assertions++;

            when(viewer.hasPermission("strafe.region.admin")).thenReturn(false);
            full.clear();
            module.queueClick(click);
            tasks.removeFirst().run();
            check(full.isEmpty(), "Revoked permission prevents queue mutations");
            when(viewer.hasPermission("strafe.region.admin")).thenReturn(true);
            set(region, "active", false);
            try { request.invoke(module, region, world, second); throw new AssertionError("Inactive region restored"); }
            catch (InvocationTargetException error) {
                check(error.getCause() instanceof IllegalArgumentException, "Inactive snapshot cannot be manually reset");
            }
            set(region, "active", true);

            for (long key = 3; key <= 50; key++) dirty.put(key, now);
            set(holder, "page", 1);
            clearInvocations(inventory);
            render.invoke(module, inventory, world, region, now);
            verify(inventory).setItem(eq(45), any(ItemStack.class));
            verify(inventory, never()).setItem(eq(53), any(ItemStack.class)); assertions++;
            dirty.clear();
            render.invoke(module, inventory, world, region, now);
            check((int) get(holder, "page") == 0 && ((List<?>) get(holder, "chunks")).isEmpty(), "Live refresh clamps an emptied page");

            dirty.put(first, now);
            render.invoke(module, inventory, world, region, now);
            when(click.getRawSlot()).thenReturn(0);
            when(click.isRightClick()).thenReturn(false);
            when(click.isLeftClick()).thenReturn(true);
            when(world.getChunkAtAsync(0, 1, false, false)).thenReturn(CompletableFuture.completedFuture(null));
            module.queueClick(click);
            tasks.removeFirst().run();
            verify(viewer).closeInventory(); assertions++;
            verify(world).getChunkAtAsync(0, 1, false, false); assertions++;
            tasks.removeFirst().run();
            check(full.isEmpty(), "Left-click inspects the selected chunk without requesting a reset");
            clearInvocations(world);
            set(region, "paused", false);
            when(world.getPlayers()).thenReturn(List.of(viewer));
            set(module, "disk", mock(java.util.concurrent.ExecutorService.class));
            when(world.getChunkAtAsync(0, 1, false, false)).thenReturn(new CompletableFuture<>());
            request.invoke(module, region, world, first);
            Object job = get(module, "job");
            check(job != null && (long) get(job, "key") == first && get(job, "work").toString().equals("FULL"),
                    "An idle worker starts the selected chunk reset immediately even with players nearby");
            verify(world).getChunkAtAsync(0, 1, false, false); assertions++;
            check(status.invoke(module, region, world, first, now).equals("Loading chunk"), "Queue displays the active loading stage");
            Object repair = Arrays.stream(nested("Work").getEnumConstants())
                    .filter(work -> work.toString().equals("REPAIR")).findFirst().orElseThrow();
            set(job, "work", repair);
            request.invoke(module, region, world, first);
            Object upgraded = get(module, "job");
            check(upgraded != job && get(upgraded, "work").toString().equals("FULL")
                            && dirty.get(first) == now,
                    "GUI force upgrades an active automatic repair without changing the first-edit time");
            resetSavedBlocks(module, region, world, bukkit, first);
        }
        return assertions;
    }

    @SuppressWarnings("unchecked")
    private static void resetSavedBlocks(RegionPlus module, Object region, World world,
                                         org.mockito.MockedStatic<Bukkit> bukkit, long key) throws Exception {
        long now = System.currentTimeMillis();
        String revision = get(region, "revision");
        RegionStorage.Id id = get(region, "id");
        var root = java.nio.file.Files.createTempDirectory("region-reset-restart-");
        var store = new RegionStorage(root);
        int first = 128 * 256;
        var baseline = List.of(
                new RegionStorage.Block(first, "minecraft:air", null, null, null),
                new RegionStorage.Block(first + 1, "minecraft:air", null, null, null),
                new RegionStorage.Block(first + 2, "minecraft:stone", null, null, null));
        store.chunk(id, revision, key, baseline);
        store.save(id, new RegionStorage.Settings(true, false, true, 1800, "BALANCED", revision,
                "geometry", List.of(key), Map.of(key, now), true, Set.of(key), true));
        var restarted = new RegionStorage(root);
        var loaded = restarted.load().getFirst();
        set(region, "chunks", loaded.chunks());
        set(region, "keys", List.of(key));
        var chunkId = nested("ChunkId").getDeclaredConstructors()[0];
        chunkId.setAccessible(true);
        set(module, "index", Map.of(chunkId.newInstance(world.getUID(), key), List.of(region)));
        var air = blockData(Material.AIR, "minecraft:air");
        var stone = blockData(Material.STONE, "minecraft:stone");
        bukkit.when(() -> Bukkit.createBlockData("minecraft:air")).thenReturn(air);
        bukkit.when(() -> Bukkit.createBlockData("minecraft:stone")).thenReturn(stone);
        when(world.getMinHeight()).thenReturn(-64);
        when(world.getMaxHeight()).thenReturn(320);
        Chunk chunk = mock(Chunk.class);
        when(chunk.getWorld()).thenReturn(world);
        when(chunk.getX()).thenReturn((int)(key >> 32));when(chunk.getZ()).thenReturn((int)key);
        when(chunk.isLoaded()).thenReturn(true);
        var pdc = mock(org.bukkit.persistence.PersistentDataContainer.class);
        Map<NamespacedKey, String> tags = new HashMap<>();
        when(chunk.getPersistentDataContainer()).thenReturn(pdc);
        when(pdc.getKeys()).thenAnswer(call -> new HashSet<>(tags.keySet()));
        when(pdc.get(any(NamespacedKey.class), eq(org.bukkit.persistence.PersistentDataType.STRING)))
                .thenAnswer(call -> tags.get(call.getArgument(0)));
        doAnswer(call -> { tags.put(call.getArgument(0), call.getArgument(2)); return null; })
                .when(pdc).set(any(NamespacedKey.class), eq(org.bukkit.persistence.PersistentDataType.STRING), anyString());
        doAnswer(call -> { tags.remove(call.getArgument(0)); return null; }).when(pdc).remove(any(NamespacedKey.class));
        Player admin = mock(Player.class);
        when(admin.isOp()).thenReturn(true);
        List<org.bukkit.block.Block> live = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            var block = mock(org.bukkit.block.Block.class);
            var initial = i == 0 ? blockData(Material.RAIL, "minecraft:rail[shape=north_south,waterlogged=false]")
                    : i == 1 ? blockData(Material.COBWEB, "minecraft:cobweb") : air;
            var state = new java.util.concurrent.atomic.AtomicReference<>(initial);
            when(block.getBlockData()).thenAnswer(call -> state.get());
            when(block.getType()).thenAnswer(call -> state.get().getMaterial());
            doAnswer(call -> { state.set(call.getArgument(0)); return null; })
                    .when(block).setBlockData(any(org.bukkit.block.data.BlockData.class), eq(false));
            when(block.getWorld()).thenReturn(world);
            when(block.getChunk()).thenReturn(chunk);
            when(block.getX()).thenReturn(i);
            when(block.getY()).thenReturn(64);
            when(block.getZ()).thenReturn(16);
            when(chunk.getBlock(i, 64, 0)).thenReturn(block);
            live.add(block);
            if (i < 2) {
                var event = mock(org.bukkit.event.block.BlockPlaceEvent.class);
                var replaced = mock(org.bukkit.block.BlockState.class);
                when(replaced.getBlock()).thenReturn(block);
                when(event.getBlockReplacedState()).thenReturn(replaced);
                when(event.getPlayer()).thenReturn(admin);
                module.placed(event);
            }
        }
        check(tags.keySet().stream().filter(tag -> tag.getKey().matches("rp_[0-9]+" )).count() == 2,
                "Admin rails and cobwebs are tracked after loading an existing snapshot");
        var workType = nested("Work");
        Object full = Arrays.stream(workType.getEnumConstants()).filter(work -> work.toString().equals("FULL")).findFirst().orElseThrow();
        var jobConstructor = nested("Job").getDeclaredConstructors()[0];
        jobConstructor.setAccessible(true);
        Method restore = method("restore", nested("Job"), long.class, long.class);
        Object job = jobConstructor.newInstance(region, full, key, CompletableFuture.completedFuture(chunk));
        set(job, "chunk", chunk);
        set(job, "palette", restarted.readChunk(id, revision, key));
        set(module, "job", job);
        ((Set<Long>) get(region, "fullPending")).add(key);
        restore.invoke(module, job, now, System.nanoTime() + 1_000_000_000L);
        check(live.get(0).getType() == Material.AIR && live.get(1).getType() == Material.AIR
                        && live.get(2).getType() == Material.STONE
                        && tags.size() == 1 && tags.values().iterator().next().equals(revision + ":0"),
                "Full reset removes admin rails and cobwebs and restores removed terrain from the persisted snapshot");
        check(!((Set<?>) get(region, "fullPending")).contains(key), "Verified reset can leave the queue");

        // Reproduce the empty-menu bug: placed blocks exist in the chunk but JSON has no queued work.
        when(world.isChunkLoaded((int)(key >> 32), (int)key)).thenReturn(true);
        when(world.getChunkAt((int)(key >> 32), (int)key)).thenReturn(chunk);
        set(module, "discoveries", new LinkedHashMap<>());
        Method discover = method("discover", Chunk.class), recover = method("recoverDirtyChunks", long.class);
        var journalKey = tags.keySet().iterator().next();
        Object automatic = Arrays.stream(workType.getEnumConstants()).filter(work -> work.toString().equals("REPAIR")).findFirst().orElseThrow();
        live.get(0).setBlockData(blockData(Material.RAIL, "minecraft:rail[shape=north_south,waterlogged=false]"), false);
        live.get(1).setBlockData(blockData(Material.COBWEB, "minecraft:cobweb"), false);
        live.get(2).setBlockData(air, false);
        tags.put(new NamespacedKey(modulePlugin(module), "rp_" + first), revision + ":RAIL:0");
        tags.put(new NamespacedKey(modulePlugin(module), "rp_" + (first+1)), revision + ":COBWEB:0");
        tags.remove(journalKey);
        ((Map<?, ?>)get(region,"dirty")).clear();((Set<?>)get(region,"playerDirty")).clear();
        set(module,"loaded",true);
        var chunkLoad=mock(org.bukkit.event.world.ChunkLoadEvent.class);when(chunkLoad.getChunk()).thenReturn(chunk);
        module.chunkLoaded(chunkLoad);
        check(!((Map<?, ?>)get(module,"discoveries")).isEmpty(),"Chunk load schedules recovery of previously lost queue entries");
        for(int i=0;i<200&&!((Map<?, ?>)get(module,"discoveries")).isEmpty();i++)recover.invoke(module,now);
        check(((Map<?, ?>)get(region,"dirty")).containsKey(key)&&((Set<?>)get(region,"playerDirty")).contains(key),
                "A legacy chunk with live player builds recovers its queue entry without another player edit");
        check(tags.get(journalKey).equals(revision+":"+now),"Recovered first-edit time is journaled in the chunk");
        job = jobConstructor.newInstance(region,automatic,key,CompletableFuture.completedFuture(chunk));
        set(job,"chunk",chunk);set(job,"palette",restarted.readChunk(id,revision,key));set(module,"job",job);
        restore.invoke(module,job,now,System.nanoTime()+1_000_000_000L);
        check(live.get(0).getType()==Material.AIR&&live.get(1).getType()==Material.AIR&&live.get(2).getType()==Material.STONE,
                "Automatic restoration removes tracked player builds and resets terrain to the snapshot");
        check(!((Map<?, ?>)get(region,"dirty")).containsKey(key)&&tags.get(journalKey).equals(revision+":0"),
                "An automatic reset clears the queue only after restoring builds and records completion");
        discover.invoke(module,chunk);recover.invoke(module,now);
        check(((Map<?, ?>)get(region,"dirty")).isEmpty(),"Completed chunks stay clean when rediscovered");
        // A world save and a JSON save need not complete together. Chunk metadata repairs either direction.
        tags.put(journalKey,revision+":"+(now-600_000));
        discover.invoke(module,chunk);recover.invoke(module,now);
        check(((Map<Long,Long>)get(region,"dirty")).get(key)==now-600_000,"Saved dirty journal recovers the original first-edit deadline after settings loss");
        tags.put(journalKey,revision+":0");discover.invoke(module,chunk);recover.invoke(module,now);
        check(((Map<?, ?>)get(region,"dirty")).isEmpty()&&((Set<?>)get(region,"playerDirty")).isEmpty(),
                "A completed chunk journal removes stale JSON queue entries after restart");
        live.get(0).setBlockData(blockData(Material.RAIL,"minecraft:rail[shape=north_south,waterlogged=false]"),false);
        tags.remove(journalKey);tags.put(new NamespacedKey(modulePlugin(module), "rp_"+first),UUID.randomUUID()+":RAIL:0");
        discover.invoke(module,chunk);
        for(int i=0;i<200&&!((Map<?, ?>)get(module,"discoveries")).isEmpty();i++)recover.invoke(module,now);
        check(((Map<?, ?>)get(region,"dirty")).isEmpty(),"Old snapshot provenance cannot reactivate untouched chunks");
        tags.put(journalKey,revision+":"+now);when(world.isChunkLoaded((int)(key>>32),(int)key)).thenReturn(false);
        discover.invoke(module,chunk);clearInvocations(world);recover.invoke(module,now);
        verify(world,never()).getChunkAt(anyInt(),anyInt());assertions++;
        check(((Map<?, ?>)get(region,"dirty")).isEmpty(),"Recovery does not load an unloaded chunk or falsely enqueue it");
        when(world.isChunkLoaded((int)(key>>32),(int)key)).thenReturn(true);
        set(region,"autoRestore",false);discover.invoke(module,chunk);
        check(((Map<?, ?>)get(module,"discoveries")).isEmpty(),"Recovery respects Auto Restore off");set(region,"autoRestore",true);
        discover.invoke(module,chunk);recover.invoke(module,now);
        job=jobConstructor.newInstance(region,automatic,key,CompletableFuture.completedFuture(chunk));
        set(job,"chunk",chunk);set(job,"palette",restarted.readChunk(id,revision,key));set(module,"job",job);
        ((Map<Long,Long>)get(region,"editVersions")).merge(key,1L,Long::sum);
        restore.invoke(module,job,now,System.nanoTime()+1_000_000_000L);
        check(((Map<?, ?>)get(region,"dirty")).containsKey(key)&&!tags.get(journalKey).equals(revision+":0"),
                "An edit during an automatic reset preserves pending work and its chunk journal");
        job=jobConstructor.newInstance(region,automatic,key,CompletableFuture.completedFuture(chunk));
        set(job,"chunk",chunk);set(job,"palette",restarted.readChunk(id,revision,key));set(module,"job",job);
        restore.invoke(module,job,now,System.nanoTime()+1_000_000_000L);
        check(((Map<?, ?>)get(region,"dirty")).isEmpty(),"A subsequent verified automatic reset completes the newer work");

        // Another active region owns the same positions. This must stay queued instead of silently completing.
        var regionConstructor = REGION.getDeclaredConstructor(RegionStorage.Id.class);
        regionConstructor.setAccessible(true);
        Object overlap = regionConstructor.newInstance(new RegionStorage.Id(world.getUID(), "spawn"));
        set(overlap, "revision", revision);
        set(overlap, "chunks", loaded.chunks());
        set(module, "index", Map.of(chunkId.newInstance(world.getUID(), key), List.of(overlap, region)));
        live.get(0).setBlockData(blockData(Material.RAIL, "minecraft:rail[shape=north_south,waterlogged=false]"), false);
        ((Map<Long,Long>)get(region,"dirty")).put(key,now);((Set<Long>)get(region,"playerDirty")).add(key);
        job = jobConstructor.newInstance(region, automatic, key, CompletableFuture.completedFuture(chunk));
        set(job, "chunk", chunk);
        set(job, "palette", restarted.readChunk(id, revision, key));
        set(module, "job", job);
        ((Set<Long>) get(region, "fullPending")).add(key);
        restore.invoke(module, job, now, System.nanoTime() + 1_000_000_000L);
        check(((Set<?>) get(region, "fullPending")).contains(key)
                        && ((Map<?, ?>)get(region,"dirty")).containsKey(key)
                        && ((Map<?, ?>) get(region, "retryReasons")).get(key).toString().contains("overlapping region"),
                "A reset blocked by overlapping region ownership remains queued with a visible reason");

        set(module, "index", Map.of(chunkId.newInstance(world.getUID(), key), List.of(region)));
        doNothing().when(live.get(0)).setBlockData(any(org.bukkit.block.data.BlockData.class), eq(false));
        job = jobConstructor.newInstance(region, automatic, key, CompletableFuture.completedFuture(chunk));
        set(job, "chunk", chunk);
        set(job, "palette", restarted.readChunk(id, revision, key));
        set(module, "job", job);
        restore.invoke(module, job, now, System.nanoTime() + 1_000_000_000L);
        check(((Set<?>) get(region, "fullPending")).contains(key)
                        && ((Map<?, ?>)get(region,"dirty")).containsKey(key)
                        && ((Map<?, ?>) get(region, "retryReasons")).get(key).toString().contains("did not match"),
                "A failed automatic block write stays queued instead of reporting a completed reset");
    }

    private static org.bukkit.block.data.BlockData blockData(Material material, String value) {
        var data = mock(org.bukkit.block.data.BlockData.class);
        when(data.getMaterial()).thenReturn(material);
        when(data.getAsString()).thenReturn(value);
        return data;
    }
    private static StrafeSMPCore modulePlugin(RegionPlus module)throws Exception{return get(module,"plugin");}

    private static Class<?> nested(String name) {
        try { return Class.forName(RegionPlus.class.getName() + "$" + name); }
        catch (ClassNotFoundException error) { throw new AssertionError(error); }
    }
    private static Method method(String name, Class<?>... args) throws Exception {
        Method method = RegionPlus.class.getDeclaredMethod(name, args);
        method.setAccessible(true);
        return method;
    }
    private static Field field(Object target, String name) throws Exception {
        Class<?> type = target instanceof RegionPlus ? RegionPlus.class : target.getClass();
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
    @SuppressWarnings("unchecked")
    private static <T> T get(Object target, String name) throws Exception { return (T) field(target, name).get(target); }
    private static void set(Object target, String name, Object value) throws Exception { field(target, name).set(target, value); }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        assertions++;
    }
}
