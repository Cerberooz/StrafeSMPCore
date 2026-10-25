package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.entity.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.mockito.MockedStatic;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.lang.reflect.*;

import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real tracking/transfer/journal; mocked Paper entity/chunk operations. */
public final class MatchLootVerification {
    private static int assertions;
    private static final class Fixture implements AutoCloseable {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final ArenaCellService arenas = mock(ArenaCellService.class);
        final World source = mock(World.class), destination = mock(World.class);
        final UUID sourceId = UUID.randomUUID(), destinationId = UUID.randomUUID();
        final Map<UUID, Entity> entities = new HashMap<>();
        final Queue<Runnable> callbacks = new ConcurrentLinkedQueue<>();
        final BukkitScheduler scheduler = mock(BukkitScheduler.class);
        final Path root;
        final MockedStatic<Bukkit> bukkit;
        final MatchLootService service;
        final NamespacedKey marker;
        final List<String> logs = new ArrayList<>();
        Fixture(Path directory) {
            root = directory;
            when(plugin.getName()).thenReturn("StrafeSMPCore"); when(plugin.getDataFolder()).thenReturn(root.toFile()); when(plugin.isEnabled()).thenReturn(true);
            when(plugin.namespace()).thenReturn("strafesmpcore");
            Server server = mock(Server.class); when(plugin.getServer()).thenReturn(server); when(server.getScheduler()).thenReturn(scheduler);
            var logger = mock(java.util.logging.Logger.class); when(plugin.getLogger()).thenReturn(logger);
            doAnswer(call -> { logs.add(call.getArgument(0)); return null; }).when(logger).warning(anyString());
            when(source.getUID()).thenReturn(sourceId); when(destination.getUID()).thenReturn(destinationId);
            when(source.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
            when(destination.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
            Chunk destChunk = mock(Chunk.class); when(destination.getChunkAtAsync(anyInt(), anyInt(), eq(true))).thenReturn(CompletableFuture.completedFuture(destChunk));
            bukkit = mockStatic(Bukkit.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            bukkit.when(() -> Bukkit.getEntity(any(UUID.class))).thenAnswer(call -> entities.get(call.getArgument(0)));
            bukkit.when(() -> Bukkit.getWorld(any(UUID.class))).thenAnswer(call -> call.getArgument(0).equals(sourceId) ? source : call.getArgument(0).equals(destinationId) ? destination : null);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> { callbacks.add(call.getArgument(1)); return mock(org.bukkit.scheduler.BukkitTask.class); });
            service = new MatchLootService(plugin, arenas); marker = new NamespacedKey(plugin, "match_death_loot");
        }
        void start() throws Exception { AtomicBoolean ready = new AtomicBoolean(); service.start(() -> ready.set(true)); waitFor(ready::get); }
        void pump() { Runnable next; while ((next = callbacks.poll()) != null) next.run(); }
        void tick() throws Exception { pump(); Method m = MatchLootService.class.getDeclaredMethod("tick"); m.setAccessible(true); m.invoke(service); }
        void waitFor(BooleanSupplier ready) throws Exception {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!ready.getAsBoolean() && System.nanoTime() < until) { pump(); Thread.sleep(2); }
            pump(); expect(ready.getAsBoolean(), "asynchronous completion within test deadline");
        }
        ItemStack stack() {
            ItemStack item = mock(ItemStack.class); ItemMeta meta = mock(ItemMeta.class); PersistentDataContainer pdc = pdc();
            when(item.getType()).thenReturn(Material.DIAMOND); when(item.hasItemMeta()).thenReturn(true); when(item.getItemMeta()).thenReturn(meta);
            when(meta.getPersistentDataContainer()).thenReturn(pdc);
            when(item.getAmount()).thenReturn(64);
            when(item.clone()).thenAnswer(call -> stack());
            return item;
        }
        Item item(ItemStack stack, Location at) {
            Item item = mock(Item.class); UUID id = UUID.randomUUID(); AtomicReference<Location> location = new AtomicReference<>(at);
            when(item.getUniqueId()).thenReturn(id); when(item.getItemStack()).thenReturn(stack); when(item.getLocation()).thenAnswer(call -> location.get().clone());
            PersistentDataContainer entityData = pdc(); when(item.getPersistentDataContainer()).thenReturn(entityData);
            doAnswer(call -> { when(item.getItemStack()).thenReturn(call.getArgument(0)); return null; }).when(item).setItemStack(any());
            when(item.teleport(any(Location.class))).thenAnswer(call -> { location.set(call.getArgument(0)); return true; });
            entities.put(id, item); return item;
        }
        Item deathItem(UUID match) {
            ItemStack original = stack(); List<ItemStack> drops = new ArrayList<>(List.of(original));
            PlayerDeathEvent death = mock(PlayerDeathEvent.class); when(death.getDrops()).thenReturn(drops);
            service.tagDeath(match, death);
            expect(!original.getItemMeta().getPersistentDataContainer().has(marker), "inventory original is never marked");
            Item item = item(drops.getFirst(), new Location(source, 0, 70, 0));
            ItemSpawnEvent spawn = mock(ItemSpawnEvent.class); when(spawn.getEntity()).thenReturn(item); service.spawn(spawn);
            expect(!item.getItemStack().getItemMeta().getPersistentDataContainer().has(marker), "spawn strips temporary stack marker");
            verify(item).setUnlimitedLifetime(true); assertions++;
            return item;
        }
        @Override public void close() { service.close(); bukkit.close(); }
    }
    @SuppressWarnings("unchecked") private static PersistentDataContainer pdc() {
        PersistentDataContainer container = mock(PersistentDataContainer.class); Map<NamespacedKey, Object> data = new HashMap<>();
        doAnswer(call -> { data.put(call.getArgument(0), call.getArgument(2)); return null; }).when(container).set(any(), any(PersistentDataType.class), any());
        when(container.get(any(), any(PersistentDataType.class))).thenAnswer(call -> data.get(call.getArgument(0)));
        when(container.has(any())).thenAnswer(call -> data.containsKey(call.getArgument(0)));
        doAnswer(call -> { data.remove(call.getArgument(0)); return null; }).when(container).remove(any());
        return container;
    }
    public static void main(String[] args) throws Exception {
        transfersAndMerges(); failureAndRestart(); budgetsAndFailures();
        System.out.println("Match loot verification passed: " + assertions + " assertions (mocked Paper entities/chunks; real journal)");
    }
    private static void transfersAndMerges() throws Exception {
        try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-test-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "cell", f.source, 0, 0, 40);
            expect(MatchLootService.class.getMethod("spawn", ItemSpawnEvent.class).getAnnotation(org.bukkit.event.EventHandler.class).priority()
                == org.bukkit.event.EventPriority.LOWEST, "strip stack marker before exact item ban/whitelist checks");
            Item loot = f.deathItem(match), second = f.deathItem(match), manual = f.item(f.stack(), new Location(f.source, 0, 70, 0));
            ItemSpawnEvent manualSpawn = mock(ItemSpawnEvent.class); when(manualSpawn.getEntity()).thenReturn(manual); f.service.spawn(manualSpawn);
            expect(!manual.getPersistentDataContainer().has(f.marker), "manual or picked-up-then-redropped stack is not retagged");
            ItemMergeEvent merge = mock(ItemMergeEvent.class); when(merge.getEntity()).thenReturn(loot); when(merge.getTarget()).thenReturn(manual);
            f.service.merge(merge); verify(merge).setCancelled(true); assertions++;
            ItemMergeEvent same = mock(ItemMergeEvent.class); when(same.getEntity()).thenReturn(loot); when(same.getTarget()).thenReturn(second);
            f.service.merge(same); verify(same, never()).setCancelled(true); assertions++;
            // A partial pickup changes the surviving entity stack; no inventory copies are retained.
            when(loot.getItemStack().getAmount()).thenReturn(7);
            EntityPickupItemEvent pickup = mock(EntityPickupItemEvent.class); when(pickup.getItem()).thenReturn(loot);
            f.service.pickup(pickup); verify(pickup, never()).setCancelled(true); assertions++;
            ItemStack cancelledStack = f.stack(); PlayerDeathEvent cancelled = mock(PlayerDeathEvent.class);
            when(cancelled.isCancelled()).thenReturn(true); when(cancelled.getDrops()).thenReturn(new ArrayList<>(List.of(cancelledStack)));
            f.service.tagDeath(match, cancelled);
            expect(!cancelledStack.getItemMeta().getPersistentDataContainer().has(f.marker), "cancelled death is not tagged");
            Location dest = new Location(f.destination, 123.5, 64, -234.5);
            f.service.decide(match, dest, System.currentTimeMillis()); f.service.decide(match, dest, System.currentTimeMillis());
            f.service.pickup(pickup); verify(pickup).setCancelled(true); assertions++;
            f.waitFor(() -> {
                try { f.tick(); } catch (Exception e) { throw new RuntimeException(e); }
                return f.service.complete(match);
            });
            verify(loot, times(1)).teleport(dest); verify(second, times(1)).teleport(dest); assertions += 2;
            verify(manual, never()).teleport(any(Location.class)); assertions++;
            expect(loot.getItemStack().getAmount() == 7, "only uncollected quantity travels");
            expect(!loot.getPersistentDataContainer().has(f.marker), "delivered entity marker cleared");
            verify(loot).setTicksLived(1); verify(loot).setUnlimitedLifetime(false); assertions += 2;
            verify(f.destination, times(1)).getChunkAtAsync(anyInt(), anyInt(), eq(true)); assertions++;
            verify(f.arenas).holdLoot("cell", true); verify(f.arenas).holdLoot("cell", false); assertions += 2;
            expect(f.logs.isEmpty(), "successful transfer emits no messages/logs");
            f.service.close();
            expect(!Files.exists(f.root.resolve("match-loot").resolve(match + ".json")), "completed journal removed after writer flush");
        }
        try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-removal-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "removal", f.source, 0, 0, 40);
            Item cancelledItem = f.deathItem(match), pickedUp = f.deathItem(match), unloaded = f.deathItem(match);
            ItemSpawnEvent cancelled = mock(ItemSpawnEvent.class); when(cancelled.getEntity()).thenReturn(cancelledItem); when(cancelled.isCancelled()).thenReturn(true);
            f.service.spawned(cancelled);
            EntityRemoveEvent pickup = mock(EntityRemoveEvent.class); when(pickup.getEntity()).thenReturn(pickedUp); when(pickup.getCause()).thenReturn(EntityRemoveEvent.Cause.PICKUP); f.service.removed(pickup);
            EntityRemoveEvent unload = mock(EntityRemoveEvent.class); when(unload.getEntity()).thenReturn(unloaded); when(unload.getCause()).thenReturn(EntityRemoveEvent.Cause.UNLOAD); f.service.removed(unload);
            f.service.decide(match, new Location(f.destination, 1, 70, 1), 0);
            f.waitFor(() -> { try { f.tick(); } catch (Exception e) { throw new RuntimeException(e); } return f.service.complete(match); });
            verify(cancelledItem, never()).teleport(any(Location.class)); verify(pickedUp, never()).teleport(any(Location.class)); verify(unloaded, times(1)).teleport(any(Location.class)); assertions += 3;
        }
    }
    private static void failureAndRestart() throws Exception {
        Path root = Files.createTempDirectory("strafe-loot-restart-"); UUID match = UUID.randomUUID(); UUID sourceId, destId, itemId;
        try (Fixture f = new Fixture(root)) {
            f.start(); sourceId = f.sourceId; destId = f.destinationId;
            f.service.register(match, "recover-cell", f.source, 0, 0, 40); Item item = f.deathItem(match); itemId = item.getUniqueId();
            f.service.decide(match, new Location(f.destination, 123.5, 64, -234.5), System.currentTimeMillis() + 60000);
            f.service.close();
            expect(Files.exists(root.resolve("match-loot").resolve(match + ".json")), "clean shutdown flushes waiting transfer metadata");
        }
        // Replay the persisted source/target UUIDs using new world and item wrappers.
        try (Fixture f = new Fixture(root)) {
            f.bukkit.when(() -> Bukkit.getWorld(sourceId)).thenReturn(f.source);
            f.bukkit.when(() -> Bukkit.getWorld(destId)).thenReturn(f.destination);
            when(f.source.getUID()).thenReturn(sourceId); when(f.destination.getUID()).thenReturn(destId);
            Item item = f.item(f.stack(), new Location(f.source, 0, 70, 0));
            when(item.getUniqueId()).thenReturn(itemId); f.entities.put(itemId, item);
            item.getPersistentDataContainer().set(f.marker, PersistentDataType.STRING, match.toString());
            f.start(); verify(f.arenas).holdLoot("recover-cell", true); assertions++;
            // Advance just this persisted deadline without waiting a minute in a test.
            Field bags = MatchLootService.class.getDeclaredField("bags"); bags.setAccessible(true);
            Object bag = ((Map<?, ?>) bags.get(f.service)).get(match); Field due = bag.getClass().getDeclaredField("dueAt"); due.setAccessible(true); due.setLong(bag, 0);
            when(item.teleport(any(Location.class))).thenReturn(false);
            f.waitFor(() -> { try { f.tick(); } catch (Exception e) { throw new RuntimeException(e); } return f.service.complete(match); });
            verify(item, times(1)).teleport(any(Location.class)); verify(f.arenas).holdLoot("recover-cell", false); assertions += 2;
            expect(f.logs.stream().anyMatch(s -> s.contains("transfer-incomplete")), "failed teleport completes with count-only warning");
            expect(f.logs.stream().noneMatch(s -> s.contains("123.5") || s.contains("234.5") || s.contains("Location")), "failure log never includes destination coordinates");
        }
    }

    private static void budgetsAndFailures() throws Exception {
        try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-unloaded-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "unloaded", f.source, 0, 0, 40);
            Item item = f.deathItem(match);
            // Async result is stale: adding a ticket here would synchronously reload the chunk.
            when(f.destination.isChunkLoaded(anyInt(), anyInt())).thenReturn(false);
            Chunk stale = mock(Chunk.class); when(f.destination.getChunkAtAsync(anyInt(), anyInt(), eq(true))).thenReturn(CompletableFuture.completedFuture(stale));
            f.service.decide(match, new Location(f.destination, 1, 70, 1), 0);
            f.waitFor(() -> { try { f.tick(); } catch (Exception e) { throw new RuntimeException(e); } return f.service.complete(match); });
            verify(stale, never()).addPluginChunkTicket(any()); verify(item, never()).teleport(any(Location.class)); assertions += 2;
        }
        try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-rejected-write-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "rejected-write", f.source, 0, 0, 40);
            Item item = f.deathItem(match);
            Field writer = MatchLootService.class.getDeclaredField("writer"); writer.setAccessible(true);
            ((ThreadPoolExecutor) writer.get(f.service)).shutdown();
            f.service.decide(match, new Location(f.destination, 1, 70, 1), 0);
            f.waitFor(() -> { try { f.tick(); } catch (Exception e) { throw new RuntimeException(e); } return f.service.complete(match); });
            verify(item, never()).teleport(any(Location.class)); verify(f.arenas).holdLoot("rejected-write", false); assertions += 2;
            expect(f.logs.stream().anyMatch(log -> log.contains("metadata-save-failed")), "write rejection fails cleanly and releases hold");
        }
        for (boolean ownsTicket : new boolean[]{true, false}) try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-ticket-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "tickets", f.source, 0, 0, 40);
            f.deathItem(match); Chunk destinationChunk = mock(Chunk.class);
            when(destinationChunk.addPluginChunkTicket(f.plugin)).thenReturn(ownsTicket);
            when(f.destination.getChunkAtAsync(anyInt(), anyInt(), eq(true))).thenReturn(CompletableFuture.completedFuture(destinationChunk));
            f.service.decide(match, new Location(f.destination, 1, 70, 1), 0);
            f.waitFor(() -> { try { f.tick(); } catch (Exception e) { throw new RuntimeException(e); } return f.service.complete(match); });
            verify(destinationChunk, times(ownsTicket ? 1 : 0)).removePluginChunkTicket(f.plugin); assertions++;
        }
        try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-budget-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "budget", f.source, 0, 0, 40);
            List<Item> items = new ArrayList<>();
            for (int i = 0; i < 65; i++) items.add(f.deathItem(match));
            AtomicInteger teleports = new AtomicInteger();
            for (Item item : items) when(item.teleport(any(Location.class))).thenAnswer(call -> { teleports.incrementAndGet(); return true; });
            f.service.decide(match, new Location(f.destination, 1, 70, 1), 0);
            f.waitFor(() -> Files.exists(f.root.resolve("match-loot").resolve(match + ".json")));
            for (int i = 0; i < 150 && !f.service.complete(match); i++) {
                int before = teleports.get(); f.tick();
                expect(teleports.get() - before <= 32, "shared work ceiling is 32 entities per tick");
                Thread.sleep(1);
            }
            expect(teleports.get() == 65 && f.service.complete(match), "bounded batches eventually move every original entity");
        }
        for (boolean missingWorld : new boolean[]{true, false}) try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-failed-load-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "failed", f.source, 0, 0, 40);
            Item item = f.deathItem(match);
            if (missingWorld) f.bukkit.when(() -> Bukkit.getWorld(f.destinationId)).thenReturn(null);
            else when(f.destination.getChunkAtAsync(anyInt(), anyInt(), eq(true))).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Location[123.5,-234.5]")));
            f.service.decide(match, new Location(f.destination, 123.5, 64, -234.5), 0);
            f.waitFor(() -> { try { f.tick(); } catch (Exception error) { throw new RuntimeException(error); } return f.service.complete(match); });
            verify(item, never()).teleport(any(Location.class)); verify(f.arenas).holdLoot("failed", false); assertions += 2;
            expect(f.logs.stream().noneMatch(s -> s.contains("123.5") || s.contains("234.5")), "missing world/chunk exception is sanitized");
        }
        try (Fixture f = new Fixture(Files.createTempDirectory("strafe-loot-late-"))) {
            f.start(); UUID match = UUID.randomUUID(); f.service.register(match, "late", f.source, 0, 0, 40);
            Item item = f.deathItem(match); CompletableFuture<Chunk> load = new CompletableFuture<>();
            when(f.destination.getChunkAtAsync(anyInt(), anyInt(), eq(true))).thenReturn(load);
            f.service.decide(match, new Location(f.destination, 1, 70, 1), 0);
            f.waitFor(() -> { try { f.tick(); } catch (Exception e) { throw new RuntimeException(e); }
                return mockingDetails(f.destination).getInvocations().stream().anyMatch(call -> call.getMethod().getName().equals("getChunkAtAsync")); });
            f.service.close(); Chunk chunk = mock(Chunk.class); load.complete(chunk); f.pump();
            verify(item, never()).teleport(any(Location.class)); verify(chunk, never()).addPluginChunkTicket(any()); assertions += 2;
            expect(Files.exists(f.root.resolve("match-loot").resolve(match + ".json")), "late chunk callback leaves shutdown recovery intact");
        }
    }
    private static void expect(boolean condition, String message) { assertions++; if (!condition) throw new AssertionError(message); }
}
