package cerberooz.cerberooz.strafeSMPCore.region;

import com.sk89q.worldedit.math.BlockVector3;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.mockito.Mockito.*;

import static cerberooz.cerberooz.strafeSMPCore.region.RegionStorage.*;

public final class RegionPlusVerification {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        var min = BlockVector3.at(-1, 60, -1);
        check(RegionPlus.validateSize(min, BlockVector3.at(798, 123, 798)) == 40_960_000,
                "An off-grid 800 x 800 warzone accepts 64 vertical layers");
        rejectSize(min, BlockVector3.at(798, 124, 798));
        rejectSize(min, BlockVector3.at(815, 60, 815));

        check(RegionPlus.validateSize(BlockVector3.at(-260, 236, -242),
                BlockVector3.at(240, 319, 258)) == 21_084_084, "Live warzone bounds fit");
        var root = Files.createTempDirectory("region-plus-verification");
        var store = new RegionStorage(root);
        check(store.load().isEmpty(), "Fresh installs opt out all regions");

        Id first = new Id(UUID.randomUUID(), "spawn");
        Id second = new Id(UUID.randomUUID(), "spawn");
        String baseline = UUID.randomUUID().toString();
        String interrupted = UUID.randomUUID().toString();
        long chunk = -4294967295L;
        var saved = List.of(new Block(0, "minecraft:air", null, null, null),
                new Block(1, "minecraft:oak_sign[rotation=0,waterlogged=false]",
                        List.of("Welcome", "", "", ""), List.of("", "", "", ""), null),
                new Block(15, "minecraft:air", null, null, null));
        store.chunk(first, baseline, chunk, saved);
        var settings = new Settings(true, false, true,
                60, "BALANCED", baseline, "original geometry", List.of(chunk), Map.of(chunk, 100L), false, java.util.Set.of(chunk), false);
        store.save(first, settings);
        store.chunk(first, interrupted, chunk, List.of(new Block(0, "minecraft:stone", null, null, null)));
        store.save(second, new Settings(false, false, true,
                60, "BALANCED", null, null, List.of(), Map.of(), null, null, null));

        var loaded = store.load().stream().filter(r -> r.id().equals(first)).findFirst().orElseThrow();
        check(loaded.settings().equals(settings), "Opt-in, full restore and dirty state survive reload");
        check(!loaded.settings().autoRestoreEnabled(), "Explicit auto-restore off survives reload");
        check(!loaded.settings().buildEnabled(), "Build off survives reload");
        var legacySettings = new com.google.gson.Gson().fromJson(
                "{\"enabled\":true,\"immunity\":true,\"rate\":\"BALANCED\"}", Settings.class);
        check(legacySettings.buildEnabled(), "Existing regions permit player builds when no build option was saved");
        check(store.load().stream().filter(r -> r.id().equals(second)).findFirst().orElseThrow()
                .settings().autoRestoreEnabled(), "Legacy settings default automatic restoration on");
        var index = loaded.chunks().get(chunk);
        check(index.size() == 3 && index.containsPosition(0) && !index.hasMapBlock(0)
                && index.hasMapBlock(1) && !index.containsPosition(2), "Protection distinguishes air, terrain and outside");
        var palette = store.readChunk(first, baseline, chunk);
        check(palette.equals(saved), "Palette round trip preserves air, decoration and order");
        check(palette.get(0).data() == palette.get(2).data(), "Repeated states share a palette entry");
        check(palette.find(2) == null && palette.find(15).equals(saved.getLast()), "Sparse lookup respects region bounds");

        var legacy = root.resolve(first.world().toString()).resolve(first.region()).resolve(baseline).resolve(chunk + ".gz");
        var sidecar = legacy.resolveSibling(legacy.getFileName() + ".idx");
        byte[] compressed = Files.readAllBytes(legacy);
        Files.writeString(legacy, "unreadable palette");
        var restarted = new RegionStorage(root);
        check(restarted.load().stream().anyMatch(r -> r.id().equals(first) && r.chunks().get(chunk).hasMapBlock(1)),
                "Startup reads only the protection index when available");
        try {
            restarted.readChunk(first, baseline, chunk);
            throw new AssertionError("Corrupt palette loaded");
        } catch (java.io.IOException expected) {
            assertions++;
        } finally {
            Files.write(legacy, compressed);
        }

        Files.delete(sidecar);
        try (var gzip = new java.util.zip.GZIPOutputStream(Files.newOutputStream(legacy))) {
            gzip.write(new com.google.gson.Gson().toJson(saved).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        check(restarted.load().stream().anyMatch(r -> r.id().equals(first) && r.chunks().get(chunk).hasMapBlock(1))
                && Files.isRegularFile(sidecar) && restarted.readChunk(first, baseline, chunk).equals(saved),
                "Existing array-format snapshots rebuild the protection index and still load on demand");
        check(store.load().stream().anyMatch(r -> r.id().equals(second) && !r.settings().enabled()),
                "Same region ID in another world stays disabled");
        store.discard(first, interrupted);
        check(store.load().stream().anyMatch(r -> r.id().equals(first) && r.chunks().get(chunk).size() == saved.size())
                && restarted.readChunk(first, baseline, chunk).equals(saved),
                "Interrupted capture can be discarded without affecting active snapshot");
        PlacementIndex placements = new PlacementIndex(null);
        placements.put(500, 900);
        placements.put(40, 100);
        placements.put(3, 100);
        var earliest = placements.next(null, 100);
        check(earliest.position() == 3 && placements.next(earliest, 100).position() == 40,
                "Equal expiries visit both positions, ahead of future placements");
        placements.put(3, 0);
        placements.put(40, 200);
        check(placements.next(null, 100) == null && placements.firstExpiry() == 200,
                "Removed and replaced positions cannot retain old deadlines");
        decayQueue();
        capturePause();
        overlappingRules();
        dormantChunks();
        buildRules();
        assertions += RegionFlagsVerification.run();
        assertions += PlayerBuildDecayVerification.run();
        assertions += RegionQueueVerification.run();
        System.out.println("RegionPlus verification passed: " + assertions + " assertions");
    }

    private static void decayQueue() {
        DecaySchedule queue = new DecaySchedule();
        UUID world = UUID.randomUUID();
        Id first = new Id(world, "a"), second = new Id(world, "b");
        Id otherWorld = new Id(UUID.randomUUID(), "a");
        queue.put(first, 1, 200);
        queue.put(second, 1, 100);
        queue.put(otherWorld, 1, 100);
        var entry = queue.next(null, 100);
        var next = queue.next(entry, 100);
        check(entry != null && next != null && !entry.region().equals(next.region())
                        && queue.next(next, 100) == null && queue.size() == 3,
                "Global deadlines distinguish overlapping regions and worlds, excluding future chunks");
        queue.remove(entry.region(), entry.chunk());
        check(queue.next(entry, 100).equals(next), "Removing a visited deadline preserves traversal of equal expiries");
        queue.clear();
        for (int i = 1; i <= 10000; i++) queue.put(first, 1, i);
        check(queue.size() == 1 && queue.next(null, 9999) == null
                        && queue.next(null, 10000).expiry() == 10000,
                "Repeated placement updates keep one entry without stale deadlines");
        queue.discover(first, 1);
        check(queue.next(null, 9999) == null, "Chunk load notifications do not replace known deadlines");
        queue.discover(first, 2);
        check(queue.next(null, 0).chunk() == 2, "Unknown placement indexes are discovered before their deadlines are known");
        queue.put(second, 3, 50);
        queue.removeRegion(first);
        check(queue.size() == 1 && !queue.containsRegion(first) && queue.containsRegion(second),
                "Disabling one region removes its deadlines without affecting other regions");
        queue.remove(second, 3);
        check(queue.size() == 0 && !queue.containsRegion(second), "Unloading the last chunk releases region queue storage");
        queue.discover(first, 1);
        queue.clear();
        check(queue.next(null, Long.MAX_VALUE) == null && queue.size() == 0,
                "Shutdown releases both queue indexes");
    }

    private static void dormantChunks() throws Exception {
        RegionPlus module = org.mockito.Mockito.mock(RegionPlus.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        Class<?> type = Class.forName(RegionPlus.class.getName() + "$Region");
        var constructor = type.getDeclaredConstructor(Id.class);
        constructor.setAccessible(true);
        Object region = constructor.newInstance(new Id(UUID.randomUUID(), "warzone"));
        var autoRestore = type.getDeclaredField("autoRestore");
        autoRestore.setAccessible(true);
        check(!autoRestore.getBoolean(region), "New protection-only regions do not implicitly enable restoration");
        var dirtyField = type.getDeclaredField("dirty");
        var proofField = type.getDeclaredField("playerDirty");
        var waitField = type.getDeclaredField("editVersions");
        dirtyField.setAccessible(true);
        proofField.setAccessible(true);
        waitField.setAccessible(true);
        @SuppressWarnings("unchecked") Map<Long, Long> dirty = (Map<Long, Long>) dirtyField.get(region);
        @SuppressWarnings("unchecked") java.util.Set<Long> proof = (java.util.Set<Long>) proofField.get(region);
        @SuppressWarnings("unchecked") Map<Long, Long> wait = (Map<Long, Long>) waitField.get(region);
        dirty.put(1L, 100L);
        dirty.put(2L, 100L);
        wait.put(1L, 50L);
        wait.put(2L, 50L);
        proof.add(2L);
        var reconcile = RegionPlus.class.getDeclaredMethod("reconcile", type);
        reconcile.setAccessible(true);
        reconcile.invoke(module, region);
        check(dirty.equals(Map.of(2L, 100L)),
                "Reconciliation retains proven player edits and discards unproven old queue entries");
        reconcile.invoke(module, region);
        check(dirty.size() == 1, "Repeated reconciliation never activates untouched chunks");
        var automatic = type.getDeclaredField("autoRestore");
        automatic.setAccessible(true);
        automatic.setBoolean(region, true);
        var revision = type.getDeclaredField("revision");
        revision.setAccessible(true);
        revision.set(region, UUID.randomUUID().toString());
        var block = org.mockito.Mockito.mock(org.bukkit.block.Block.class);
        var plugin = mock(cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore.class);
        when(plugin.getName()).thenReturn("StrafeSMPCore");
        when(plugin.namespace()).thenReturn("strafesmpcore");
        var pluginField = RegionPlus.class.getDeclaredField("plugin");pluginField.setAccessible(true);pluginField.set(module, plugin);
        var chunk = mock(org.bukkit.Chunk.class);when(block.getChunk()).thenReturn(chunk);
        when(chunk.getPersistentDataContainer()).thenReturn(mock(org.bukkit.persistence.PersistentDataContainer.class));
        var touch = RegionPlus.class.getDeclaredMethod("playerEdit", type, org.bukkit.block.Block.class);
        touch.setAccessible(true);
        dirty.put(0L, 100L);
        touch.invoke(module, region, block);
        check(dirty.get(0L) == 100L, "Further player edits cannot extend a queued restore deadline");
        var repair = RegionPlus.class.getDeclaredMethod("nextRepair", type, org.bukkit.World.class, long.class,
                Class.forName(RegionPlus.class.getName() + "$Repair"));
        repair.setAccessible(true);
        dirty.clear();
        proof.clear();
        dirty.put(0L, 100L);
        proof.add(0L);
        var world = mock(org.bukkit.World.class);
        var player = mock(org.bukkit.entity.Player.class);
        when(player.getLocation()).thenReturn(new org.bukkit.Location(world, 0, 70, 0));
        when(world.getPlayers()).thenReturn(List.of(player));
        check(repair.invoke(module, region, world, 1_800_099L, null) == null,
                "Player-touched chunk waits the full 30 minutes");
        check(repair.invoke(module, region, world, 1_800_100L, null) != null,
                "Player-touched chunk becomes eligible at 30 minutes even with players nearby");
        when(world.getPlayers()).thenReturn(List.of());
        check(repair.invoke(module, region, world, 101L, null) != null,
                "A newly edited chunk is immediately eligible once its surrounding area is empty");
        when(world.getPlayers()).thenReturn(List.of(player));
        check(repair.invoke(module, region, world, 1_800_099L, null) == null,
                "Returning players do not move the original first-edit deadline");
    }

    private static void overlappingRules() throws Exception {
        RegionPlus module = org.mockito.Mockito.mock(RegionPlus.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        Class<?> regionType = Class.forName(RegionPlus.class.getName() + "$Region");
        var constructor = regionType.getDeclaredConstructor(Id.class);
        constructor.setAccessible(true);
        UUID worldId = UUID.randomUUID();
        Object low = constructor.newInstance(new Id(worldId, "low"));
        Object high = constructor.newInstance(new Id(worldId, "high"));
        var revision = regionType.getDeclaredField("revision");
        revision.setAccessible(true);
        revision.set(low, UUID.randomUUID().toString());
        revision.set(high, UUID.randomUUID().toString());
        var chunksField = regionType.getDeclaredField("chunks");
        chunksField.setAccessible(true);
        chunksField.set(low, Map.of(0L, ChunkIndex.from(new Palette(List.of(
                new Block(0, "minecraft:stone", null, null, null),
                new Block(1, "minecraft:stone", null, null, null))))));
        chunksField.set(high, Map.of(0L, ChunkIndex.from(new Palette(List.of(
                new Block(0, "minecraft:air", null, null, null))))));
        Class<?> chunkType = Class.forName(RegionPlus.class.getName() + "$ChunkId");
        var chunkConstructor = chunkType.getDeclaredConstructors()[0];
        chunkConstructor.setAccessible(true);
        var indexField = RegionPlus.class.getDeclaredField("index");
        indexField.setAccessible(true);
        indexField.set(module, Map.of(chunkConstructor.newInstance(worldId, 0L), List.of(high, low)));
        org.bukkit.World world = org.mockito.Mockito.mock(org.bukkit.World.class);
        org.mockito.Mockito.when(world.getUID()).thenReturn(worldId);
        org.mockito.Mockito.when(world.getMinHeight()).thenReturn(0);
        var block = org.mockito.Mockito.mock(org.bukkit.block.Block.class);
        org.mockito.Mockito.when(block.getWorld()).thenReturn(world);
        var at = RegionPlus.class.getDeclaredMethod("at", org.bukkit.block.Block.class);
        at.setAccessible(true);
        check(at.invoke(module, block) == high, "Highest-priority region owns overlap including saved air");
        org.mockito.Mockito.when(block.getX()).thenReturn(1);
        check(at.invoke(module, block) == low, "Lower-priority rules apply outside higher region's mask");
        revision.set(high, null);
        var shape = regionType.getDeclaredField("liveShape");
        shape.setAccessible(true);
        shape.set(high, new com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion("high",
                BlockVector3.at(0, 0, 0), BlockVector3.at(0, 10, 0)));
        org.mockito.Mockito.when(block.getX()).thenReturn(0);
        check(at.invoke(module, block) == high, "Protection-only region applies inside its live WorldGuard bounds without a snapshot");
        org.mockito.Mockito.when(block.getX()).thenReturn(1);
        check(at.invoke(module, block) == low, "Protection-only region respects its boundary");
        var generation = RegionPlus.class.getDeclaredMethod("placementRevision", regionType);
        generation.setAccessible(true);
        check(generation.invoke(null, high).equals(generation.invoke(null, high)),
                "Snapshot-free placements have stable restart-safe provenance");
    }

    private static void buildRules() throws Exception {
        RegionPlus module = mock(RegionPlus.class, CALLS_REAL_METHODS);
        Class<?> regionType = Class.forName(RegionPlus.class.getName() + "$Region");
        var constructor = regionType.getDeclaredConstructor(Id.class);
        constructor.setAccessible(true);
        UUID worldId = UUID.randomUUID();
        Id id = new Id(worldId, "warzone");
        Object region = constructor.newInstance(id);
        var revisionField = regionType.getDeclaredField("revision");
        var chunksField = regionType.getDeclaredField("chunks");
        var buildField = regionType.getDeclaredField("build");
        var immunityField = regionType.getDeclaredField("immunity");
        for (var field : List.of(revisionField, chunksField, buildField, immunityField)) field.setAccessible(true);
        String revision = UUID.randomUUID().toString();
        revisionField.set(region, revision);
        chunksField.set(region, Map.of(0L, ChunkIndex.from(new Palette(List.of(
                new Block(0, "minecraft:stone", null, null, null),
                new Block(1, "minecraft:air", null, null, null))))));
        Class<?> chunkType = Class.forName(RegionPlus.class.getName() + "$ChunkId");
        var chunkConstructor = chunkType.getDeclaredConstructors()[0];
        chunkConstructor.setAccessible(true);
        var indexField = RegionPlus.class.getDeclaredField("index");
        indexField.setAccessible(true);
        indexField.set(module, Map.of(chunkConstructor.newInstance(worldId, 0L), List.of(region)));
        var plugin = mock(cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore.class);
        when(plugin.getName()).thenReturn("StrafeSMPCore");
        when(plugin.namespace()).thenReturn("strafesmpcore");
        var pluginField = RegionPlus.class.getDeclaredField("plugin");
        pluginField.setAccessible(true);
        pluginField.set(module, plugin);
        var world = mock(org.bukkit.World.class);
        when(world.getUID()).thenReturn(worldId);
        var chunk = mock(org.bukkit.Chunk.class);
        var pdc = mock(org.bukkit.persistence.PersistentDataContainer.class);
        when(chunk.getPersistentDataContainer()).thenReturn(pdc);
        Map<org.bukkit.NamespacedKey, String> provenance = new java.util.HashMap<>();
        when(pdc.get(any(org.bukkit.NamespacedKey.class), eq(org.bukkit.persistence.PersistentDataType.STRING)))
                .thenAnswer(call -> provenance.get(call.getArgument(0)));
        doAnswer(call -> { provenance.put(call.getArgument(0), call.getArgument(2)); return null; })
                .when(pdc).set(any(org.bukkit.NamespacedKey.class), eq(org.bukkit.persistence.PersistentDataType.STRING), anyString());
        var block = mock(org.bukkit.block.Block.class);
        when(block.getWorld()).thenReturn(world);
        when(block.getChunk()).thenReturn(chunk);
        when(block.getType()).thenReturn(org.bukkit.Material.STONE);
        when(block.getLocation()).thenReturn(new org.bukkit.Location(world, 0, 0, 0));
        var otherPlayer = mock(org.bukkit.entity.Player.class);
        var owner = mock(org.bukkit.entity.Player.class);
        when(otherPlayer.getWorld()).thenReturn(world);
        when(owner.getWorld()).thenReturn(world);
        var local = mock(com.sk89q.worldguard.LocalPlayer.class);
        var weWorld = mock(com.sk89q.worldedit.world.World.class);
        var weLocation = mock(com.sk89q.worldedit.util.Location.class);
        var api = mock(com.sk89q.worldguard.WorldGuard.class, RETURNS_DEEP_STUBS);
        var wgPlugin = mock(com.sk89q.worldguard.bukkit.WorldGuardPlugin.class);
        var query = mock(com.sk89q.worldguard.protection.regions.RegionQuery.class);
        var allowed = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(wgPlugin.wrapPlayer(any(org.bukkit.entity.Player.class))).thenReturn(local);
        when(api.getPlatform().getRegionContainer().createQuery()).thenReturn(query);
        when(query.testBuild(eq(weLocation), eq(local), any(com.sk89q.worldguard.protection.flags.StateFlag.class)))
                .thenAnswer(call -> allowed.get());

        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class);
             var worldEdit = mockStatic(com.sk89q.worldedit.bukkit.WorldEditPlugin.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var blocks = org.bukkit.Registry.BLOCK;
            doReturn(null).when(blocks).getOrThrow(any(net.kyori.adventure.key.Key.class));
            doAnswer(call -> {
                org.bukkit.NamespacedKey key = call.getArgument(0);
                var type = mock(org.bukkit.block.BlockType.class);
                boolean air = List.of("air", "cave_air", "void_air").contains(key.getKey());
                when(type.isAir()).thenReturn(air);
                when(type.isSolid()).thenReturn(!air);
                return type;
            }).when(blocks).get(any(org.bukkit.NamespacedKey.class));
            worldEdit.when(com.sk89q.worldedit.bukkit.WorldEditPlugin::getInstance)
                    .thenReturn(mock(com.sk89q.worldedit.bukkit.WorldEditPlugin.class));
            try (var guard = mockStatic(com.sk89q.worldguard.WorldGuard.class);
                 var wg = mockStatic(com.sk89q.worldguard.bukkit.WorldGuardPlugin.class);
                 var adapter = mockStatic(com.sk89q.worldedit.bukkit.BukkitAdapter.class)) {
                guard.when(com.sk89q.worldguard.WorldGuard::getInstance).thenReturn(api);
                wg.when(com.sk89q.worldguard.bukkit.WorldGuardPlugin::inst).thenReturn(wgPlugin);
                adapter.when(() -> com.sk89q.worldedit.bukkit.BukkitAdapter.adapt(world)).thenReturn(weWorld);
                adapter.when(() -> com.sk89q.worldedit.bukkit.BukkitAdapter.adapt(any(org.bukkit.Location.class))).thenReturn(weLocation);
                var terrainBreak = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(terrainBreak);
                check(terrainBreak.isCancelled(), "Map immunity blocks player mining of original terrain");
                for (var vegetation : List.of(org.bukkit.Material.SHORT_GRASS, org.bukkit.Material.TALL_GRASS,
                        org.bukkit.Material.BUSH, org.bukkit.Material.FIREFLY_BUSH, org.bukkit.Material.FERN,
                        org.bukkit.Material.LARGE_FERN, org.bukkit.Material.SHORT_DRY_GRASS, org.bukkit.Material.TALL_DRY_GRASS,
                        org.bukkit.Material.DANDELION, org.bukkit.Material.ROSE_BUSH, org.bukkit.Material.WHEAT,
                        org.bukkit.Material.OAK_SAPLING, org.bukkit.Material.RED_MUSHROOM)) {
                    when(block.getType()).thenReturn(vegetation);
                    var clearPlant = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                    module.breakBlock(clearPlant);
                    check(!clearPlant.isCancelled(), "Build on allows clearing map vegetation with immunity on: " + vegetation);
                    allowed.set(false);
                    var deniedPlant = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                    module.breakBlock(deniedPlant);
                    check(deniedPlant.isCancelled(), "Plant clearing still respects WorldGuard denial: " + vegetation);
                    allowed.set(true);buildField.setBoolean(region, false);
                    var noPlantBuild = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                    module.breakBlock(noPlantBuild);
                    check(noPlantBuild.isCancelled(), "Build off protects plants: " + vegetation);
                    buildField.setBoolean(region, true);
                }
                for (var structural : List.of(org.bukkit.Material.STONE, org.bukkit.Material.GRASS_BLOCK,
                        org.bukkit.Material.OAK_LOG, org.bukkit.Material.OAK_LEAVES, org.bukkit.Material.MOSS_BLOCK,
                        org.bukkit.Material.RAIL, org.bukkit.Material.COBWEB, org.bukkit.Material.TORCH)) {
                    when(block.getType()).thenReturn(structural);
                    var protectedMap = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                    module.breakBlock(protectedMap);
                    check(protectedMap.isCancelled(), "The plant exception does not expose map blocks: " + structural);
                }
                when(block.getType()).thenReturn(org.bukkit.Material.STONE);
                immunityField.setBoolean(region, false);
                var noImmunity = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(noImmunity);
                check(!noImmunity.isCancelled(), "Build on permits map mining when immunity is off");
                immunityField.setBoolean(region, true);

                when(block.getX()).thenReturn(1);
                var replaced = mock(org.bukkit.block.BlockState.class);
                when(replaced.getBlock()).thenReturn(block);
                when(replaced.getType()).thenReturn(org.bukkit.Material.AIR);
                var place = mock(org.bukkit.event.block.BlockPlaceEvent.class);
                when(place.getPlayer()).thenReturn(owner);
                when(place.getBlockReplacedState()).thenReturn(replaced);
                module.place(place);
                verify(place, never()).setCancelled(true);
                module.placed(place);
                var builtBreak = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(builtBreak);
                check(!builtBreak.isCancelled() && !provenance.isEmpty(),
                        "Any player can break another player's placed block while map immunity is on");
                allowed.set(false);
                var wgDenied = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(wgDenied);
                check(wgDenied.isCancelled(), "Build on respects a WorldGuard block-break denial");
                allowed.set(true);
                buildField.setBoolean(region, false);
                var buildOff = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(buildOff);
                check(buildOff.isCancelled(), "Build off blocks breaking player-placed blocks");
                clearInvocations(place);
                module.place(place);
                verify(place).setCancelled(true);
                assertions++;
                var empty = mock(org.bukkit.event.player.PlayerBucketEmptyEvent.class);
                when(empty.getPlayer()).thenReturn(otherPlayer);
                when(empty.getBlock()).thenReturn(block);
                module.bucketEmpty(empty);
                verify(empty).setCancelled(true);
                var fill = mock(org.bukkit.event.player.PlayerBucketFillEvent.class);
                when(fill.getPlayer()).thenReturn(otherPlayer);
                when(fill.getBlock()).thenReturn(block);
                module.bucketFill(fill);
                verify(fill).setCancelled(true);
                assertions += 2;
                buildField.setBoolean(region, true);
                when(block.getX()).thenReturn(0);
                when(replaced.getType()).thenReturn(org.bukkit.Material.TALL_GRASS);
                clearInvocations(place);
                module.place(place);
                verify(place).setCancelled(true);
                assertions++;

                // Snapshot-free regions also protect terrain and retain placement provenance.
                revisionField.set(region, null);
                var shapeField = regionType.getDeclaredField("liveShape");
                shapeField.setAccessible(true);
                shapeField.set(region, new com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion("warzone",
                        BlockVector3.at(0, 0, 0), BlockVector3.at(15, 10, 15)));
                when(replaced.getType()).thenReturn(org.bukkit.Material.AIR);
                clearInvocations(place);
                module.place(place);
                verify(place, never()).setCancelled(true);
                module.placed(place);
                var withoutSnapshot = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(withoutSnapshot);
                check(!withoutSnapshot.isCancelled(), "New player builds are breakable without a snapshot");
                provenance.clear();
                var originalTerrain = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(originalTerrain);
                check(originalTerrain.isCancelled(), "Map immunity protects terrain without a snapshot");
                when(block.getType()).thenReturn(org.bukkit.Material.SHORT_GRASS);
                var noSnapshotPlant = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(noSnapshotPlant);
                check(!noSnapshotPlant.isCancelled(), "Build on allows clearing vegetation without a snapshot");
                when(block.getType()).thenReturn(org.bukkit.Material.STONE);
                waterWashing(module, block);
                when(api.getPlatform().getSessionManager().hasBypass(local, weWorld)).thenReturn(true);
                var bypass = new org.bukkit.event.block.BlockBreakEvent(block, otherPlayer);
                module.breakBlock(bypass);
                check(!bypass.isCancelled(), "WorldGuard bypass permits staff map editing");
            }
        }
    }

    private static void waterWashing(RegionPlus module, org.bukkit.block.Block target) throws Exception {
        var flags = mock(RegionFlags.class);
        var flagsField = RegionPlus.class.getDeclaredField("flags");
        flagsField.setAccessible(true);
        flagsField.set(module, flags);
        when(flags.waterGriefing(target)).thenReturn(true);
        var source = mock(org.bukkit.block.Block.class);
        when(source.getType()).thenReturn(org.bukkit.Material.WATER);
        var water = mock(org.bukkit.block.data.BlockData.class);
        when(water.getMaterial()).thenReturn(org.bukkit.Material.WATER);
        var plant = mock(org.bukkit.block.data.BlockData.class);
        when(plant.getMaterial()).thenReturn(org.bukkit.Material.BUSH);
        when(target.getBlockData()).thenReturn(plant);

        for (var material : List.of(org.bukkit.Material.SHORT_GRASS, org.bukkit.Material.TALL_GRASS,
                org.bukkit.Material.BUSH, org.bukkit.Material.FIREFLY_BUSH, org.bukkit.Material.SWEET_BERRY_BUSH, org.bukkit.Material.SHORT_DRY_GRASS,
                org.bukkit.Material.TALL_DRY_GRASS, org.bukkit.Material.LEAF_LITTER, org.bukkit.Material.DEAD_BUSH)) {
            when(target.getType()).thenReturn(material);
            var flow = new org.bukkit.event.block.BlockFromToEvent(source, target);
            module.flow(flow);
            check(!flow.isCancelled(), "Water can wash " + material + " with map immunity and water-griefing true");
            var physics = new org.bukkit.event.block.BlockPhysicsEvent(target, plant, source);
            module.physics(physics);
            check(!physics.isCancelled(), "Water-triggered plant physics remains allowed for " + material);
            when(flags.waterGriefing(target)).thenReturn(false);
            var denied = new org.bukkit.event.block.BlockFromToEvent(source, target);
            module.flow(denied);
            check(denied.isCancelled(), "Water denial retains map immunity for " + material);
            when(flags.waterGriefing(target)).thenReturn(true);
        }

        when(target.getType()).thenReturn(org.bukkit.Material.BUSH);
        var changedWater = new org.bukkit.event.block.BlockPhysicsEvent(target, water, target);
        module.physics(changedWater);
        check(!changedWater.isCancelled(), "Water replacement physics works when the event source is the target block");
        var ordinaryPhysics = new org.bukkit.event.block.BlockPhysicsEvent(target, plant, target);
        module.physics(ordinaryPhysics);
        check(ordinaryPhysics.isCancelled(), "Ordinary bush physics remains protected");
        when(source.getType()).thenReturn(org.bukkit.Material.LAVA);
        var lava = new org.bukkit.event.block.BlockFromToEvent(source, target);
        module.flow(lava);
        check(lava.isCancelled(), "Water permission does not allow lava to destroy the map");
        when(source.getType()).thenReturn(org.bukkit.Material.WATER);

        var upper = mock(org.bukkit.block.Block.class);
        when(upper.getType()).thenReturn(org.bukkit.Material.TALL_GRASS);
        var halves = mock(org.bukkit.block.data.Bisected.class);
        when(halves.getHalf()).thenReturn(org.bukkit.block.data.Bisected.Half.BOTTOM);
        when(target.getType()).thenReturn(org.bukkit.Material.TALL_GRASS);
        when(target.getBlockData()).thenReturn(halves);
        when(target.getRelative(org.bukkit.block.BlockFace.UP)).thenReturn(upper);
        when(flags.waterGriefing(upper)).thenReturn(true);
        var tall = new org.bukkit.event.block.BlockFromToEvent(source, target);
        module.flow(tall);
        check(!tall.isCancelled(), "Water can remove two-block grass when both halves permit it");
        when(flags.waterGriefing(upper)).thenReturn(false);
        var upperDenied = new org.bukkit.event.block.BlockFromToEvent(source, target);
        module.flow(upperDenied);
        check(upperDenied.isCancelled(), "A protected upper half prevents water removal across region boundaries");
        when(target.getType()).thenReturn(org.bukkit.Material.STONE);
        when(target.getBlockData()).thenReturn(plant);
    }

    private static void capturePause() throws Exception {
        RegionPlus module = org.mockito.Mockito.mock(RegionPlus.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        Class<?> regionType = Class.forName(RegionPlus.class.getName() + "$Region");
        var regionConstructor = regionType.getDeclaredConstructor(Id.class);
        regionConstructor.setAccessible(true);
        Object region = regionConstructor.newInstance(new Id(UUID.randomUUID(), "warzone"));
        Class<?> workType = Class.forName(RegionPlus.class.getName() + "$Work");
        Object capture = java.util.Arrays.stream(workType.getEnumConstants())
                .filter(value -> value.toString().equals("CAPTURE")).findFirst().orElseThrow();
        Class<?> jobType = Class.forName(RegionPlus.class.getName() + "$Job");
        var constructor = jobType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var chunkLoad = new java.util.concurrent.CompletableFuture<org.bukkit.Chunk>();
        Object job = constructor.newInstance(region, capture, 0L, chunkLoad);
        Class<?> captureType = Class.forName(RegionPlus.class.getName() + "$Capture");
        var captureConstructor = captureType.getDeclaredConstructors()[0];
        captureConstructor.setAccessible(true);
        Object snapshot = captureConstructor.newInstance("geometry", List.of(0L), 256L);
        var jobCapture = jobType.getDeclaredField("capture");
        jobCapture.setAccessible(true);
        jobCapture.set(job, snapshot);
        var isBlitz = RegionPlus.class.getDeclaredMethod("blitzJob", jobType);
        isBlitz.setAccessible(true);
        check(!(boolean) isBlitz.invoke(null, job), "Normal captures start with Blitz off");
        var blitz = captureType.getDeclaredField("blitz");
        blitz.setAccessible(true);
        blitz.setBoolean(snapshot, true);
        check((boolean) isBlitz.invoke(null, job), "Blitz opt-in belongs to this snapshot job");
        Class<?> rate = Class.forName(RegionPlus.class.getName() + "$Rate");
        check(java.util.Arrays.stream(rate.getEnumConstants()).noneMatch(value -> value.toString().equals("BLITZ")),
                "Restore-rate cycling cannot activate Blitz");
        var cursor = jobType.getDeclaredField("cursor");
        cursor.setAccessible(true);
        cursor.setInt(job, 12000);
        var field = RegionPlus.class.getDeclaredField("job");
        field.setAccessible(true);
        field.set(module, job);
        var pause = RegionPlus.class.getDeclaredMethod("pauseJob");
        pause.setAccessible(true);
        pause.invoke(module);
        pause.invoke(module);
        check(field.get(module) == job && cursor.getInt(job) == 12000 && !chunkLoad.isCancelled(),
                "Repeated load pauses preserve the partial capture and pending chunk request");
        var suspended = RegionPlus.class.getDeclaredField("suspendedCaptures");
        suspended.setAccessible(true);
        java.util.Map<Object, Object> captures = new java.util.HashMap<>();
        suspended.set(module, captures);
        var yieldJob = RegionPlus.class.getDeclaredMethod("yieldPausedJob");
        yieldJob.setAccessible(true);
        yieldJob.invoke(module);
        check(field.get(module) == null && captures.containsValue(job) && cursor.getInt(job) == 12000,
                "Manual pause releases the shared queue while retaining this region's partial capture");
        field.set(module, job);
        captures.clear();
        var plugin = org.mockito.Mockito.mock(cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore.class);
        org.mockito.Mockito.when(plugin.getConfig()).thenReturn(new org.bukkit.configuration.file.YamlConfiguration());
        var pluginField = RegionPlus.class.getDeclaredField("plugin");
        pluginField.setAccessible(true);
        pluginField.set(module, plugin);
        var enabled = regionType.getDeclaredField("enabled");
        enabled.setAccessible(true);
        enabled.setBoolean(region, true);
        var chunk = org.mockito.Mockito.mock(org.bukkit.Chunk.class);
        org.mockito.Mockito.when(chunk.addPluginChunkTicket(plugin)).thenReturn(true);
        var manager = org.mockito.Mockito.mock(org.bukkit.plugin.PluginManager.class);
        org.mockito.Mockito.when(manager.isPluginEnabled("WorldGuard")).thenReturn(true);
        var accept = RegionPlus.class.getDeclaredMethod("acceptChunk", jobType,
                java.util.concurrent.CompletableFuture.class, org.bukkit.Chunk.class, Throwable.class);
        accept.setAccessible(true);
        try (var bukkit = org.mockito.Mockito.mockStatic(org.bukkit.Bukkit.class)) {
            bukkit.when(org.bukkit.Bukkit::getPluginManager).thenReturn(manager);
            accept.invoke(module, job, chunkLoad, chunk, null);
            org.mockito.Mockito.verify(chunk).addPluginChunkTicket(plugin);
            check(chunkLoad.getNow(null) == chunk, "Chunk is pinned before its load handoff completes");
            pause.invoke(module);
            org.mockito.Mockito.verify(chunk).removePluginChunkTicket(plugin);
            check(cursor.getInt(job) == 12000, "Releasing a pinned chunk retains partial progress");
            org.mockito.Mockito.clearInvocations(chunk);
            field.set(module, null);
            accept.invoke(module, job, chunkLoad, chunk, null);
            org.mockito.Mockito.verifyNoInteractions(chunk);
            check(true, "Late load completions cannot pin chunks for cancelled jobs");
        }
    }

    private static void rejectSize(BlockVector3 min, BlockVector3 max) {
        try {
            RegionPlus.validateSize(min, max);
            throw new AssertionError("Oversized region accepted");
        } catch (IllegalArgumentException expected) {
            assertions++;
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        assertions++;
    }
}
