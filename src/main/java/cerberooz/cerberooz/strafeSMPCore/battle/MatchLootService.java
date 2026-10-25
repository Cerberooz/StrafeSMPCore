package cerberooz.cerberooz.strafeSMPCore.battle;

import com.google.gson.Gson;
import org.bukkit.*;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Main-thread item ownership; ordered asynchronous metadata, never serialized copies of loot. */
final class MatchLootService implements Listener, AutoCloseable {
    private static final int ITEM_BUDGET = 32;
    private static final long TIME_BUDGET = 2_000_000L;
    private final JavaPlugin plugin;
    private final ArenaCellService arenas;
    private final NamespacedKey marker;
    private final Path directory;
    private final Gson gson = new Gson();
    private final Map<UUID, Bag> bags = new LinkedHashMap<>();
    private final Map<Chunk, Ticket> tickets = new HashMap<>();
    private static final class Ticket { int users; boolean owned; }
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(256), r -> { Thread t = new Thread(r, "strafe-match-loot"); t.setDaemon(true); return t; },
        new ThreadPoolExecutor.AbortPolicy());
    private BukkitTask ticker;
    private volatile boolean closed;
    private boolean loaded;

    private static final class Bag {
        UUID id, world;
        String cell;
        double centerX, centerZ, half;
        final Map<UUID, Entry> items = new LinkedHashMap<>();
        Destination destination;
        long dueAt;
        boolean decided, durable, loading, destinationReady, discarding;
        int failed;
        final Set<Chunk> tickets = new HashSet<>();
    }
    record Entry(UUID id, UUID world, int x, int z) {}
    record Destination(UUID world, double x, double y, double z, float yaw, float pitch) {
        static Destination of(Location at) {
            return at == null || at.getWorld() == null ? null : new Destination(at.getWorld().getUID(), at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch());
        }
        Location location() {
            World found = Bukkit.getWorld(world);
            return found == null ? null : new Location(found, x, y, z, yaw, pitch);
        }
    }
    record Saved(UUID id, UUID world, String cell, double centerX, double centerZ, double half,
                 Destination destination, long dueAt, List<Entry> items) {}

    MatchLootService(JavaPlugin plugin, ArenaCellService arenas) {
        this.plugin = plugin; this.arenas = arenas;
        marker = new NamespacedKey(plugin, "match_death_loot");
        directory = plugin.getDataFolder().toPath().resolve("match-loot");
    }

    /** Start arena cleanup only after all pending loot holds have been restored. */
    void start(Runnable arenaStart) {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        submit(() -> {
            Files.createDirectories(directory);
            List<Saved> saved = new ArrayList<>();
            try (var files = Files.newDirectoryStream(directory, "*.json")) {
                for (Path file : files) {
                    if (Files.size(file) > 8 * 1024 * 1024) throw new IllegalStateException("oversized-record");
                    Saved record = gson.fromJson(Files.readString(file), Saved.class);
                    if (record == null || record.id == null || record.world == null || record.items == null
                        || !Double.isFinite(record.centerX) || !Double.isFinite(record.centerZ)
                        || !Double.isFinite(record.half) || record.half <= 0
                        || record.items.stream().anyMatch(entry -> entry == null || entry.id == null || entry.world == null)
                        || !file.getFileName().toString().equals(record.id + ".json")) throw new IllegalStateException("invalid-record");
                    saved.add(record);
                }
            }
            return saved;
        }).orTimeout(30, TimeUnit.SECONDS).whenComplete((saved, error) -> main(() -> {
            if (error != null) {
                // Fail closed at initialization: cleanup must not silently erase recoverable files.
                warn(null, "metadata-load-failed", 0); return;
            }
            for (Saved record : saved) {
                Bag bag = new Bag(); bag.id = record.id; bag.world = record.world; bag.cell = record.cell;
                bag.centerX = record.centerX; bag.centerZ = record.centerZ; bag.half = record.half;
                bag.destination = record.destination; bag.dueAt = record.dueAt; bag.decided = bag.durable = true;
                record.items.forEach(entry -> bag.items.put(entry.id, entry));
                bags.put(bag.id, bag); hold(bag, true);
            }
            loaded = true;
            ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
            arenaStart.run();
        }));
    }

    void register(UUID id, String cell, World world, double centerX, double centerZ, double half) {
        Bag bag = new Bag(); bag.id = id; bag.cell = cell; bag.world = world.getUID();
        bag.centerX = centerX; bag.centerZ = centerZ; bag.half = half;
        bags.putIfAbsent(id, bag);
    }

    /** Clone list entries so temporary markers cannot alter retained inventory/soulbound items. */
    void tagDeath(UUID id, PlayerDeathEvent event) {
        if (!bags.containsKey(id) || event.isCancelled()) return;
        List<ItemStack> drops = event.getDrops();
        for (int i = 0; i < drops.size(); i++) {
            ItemStack item = drops.get(i);
            if (item == null || item.isEmpty()) continue;
            ItemStack copy = item.clone();
            var meta = copy.getItemMeta();
            meta.getPersistentDataContainer().set(marker, PersistentDataType.STRING, id.toString());
            copy.setItemMeta(meta); drops.set(i, copy);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void spawn(ItemSpawnEvent event) {
        Item entity = event.getEntity(); ItemStack stack = entity.getItemStack();
        if (!stack.hasItemMeta()) return;
        var meta = stack.getItemMeta();
        String value = meta.getPersistentDataContainer().get(marker, PersistentDataType.STRING);
        if (value == null) return;
        meta.getPersistentDataContainer().remove(marker); stack.setItemMeta(meta); entity.setItemStack(stack);
        Bag bag = bags.get(parse(value));
        // Strip before variant-ban/whitelist filters compare the actual item metadata.
        if (bag == null || event.isCancelled() || !inside(bag, entity.getLocation())) return;
        entity.getPersistentDataContainer().set(marker, PersistentDataType.STRING, value);
        entity.setUnlimitedLifetime(true);
        bag.items.put(entity.getUniqueId(), entry(entity));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void spawned(ItemSpawnEvent event) {
        // A later same-priority listener may cancel a spawn after our marker conversion.
        Item item = event.getEntity(); Bag bag = bags.get(owner(item));
        if (bag != null && event.isCancelled()) bag.items.remove(item.getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void merge(ItemMergeEvent event) {
        UUID from = owner(event.getEntity()), to = owner(event.getTarget());
        if ((from != null || to != null) && !Objects.equals(from, to)) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) { if (transferring(event.getItem())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void hopper(InventoryPickupItemEvent event) { if (transferring(event.getItem())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.MONITOR)
    public void removed(EntityRemoveEvent event) {
        if (event.getEntity() instanceof Item item) {
            Bag bag = bags.get(owner(item));
            // World changes replace the NMS entity; do not forget an in-flight cross-world item.
            if (bag != null && !bag.decided && event.getCause() != EntityRemoveEvent.Cause.UNLOAD)
                bag.items.remove(item.getUniqueId());
        }
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void entitiesLoaded(EntitiesLoadEvent event) {
        if (!loaded) return;
        for (Entity entity : event.getEntities()) if (entity instanceof Item item && owner(item) != null) {
            Bag bag = bags.get(owner(item));
            if (bag == null) clear(item, false);
        }
    }

    void decide(UUID id, Location destination, long dueAt) {
        Bag bag = bags.get(id);
        if (bag == null || bag.decided) return;
        bag.decided = true; bag.destination = Destination.of(destination); bag.dueAt = dueAt;
        hold(bag, true);
        refreshEntries(bag);
        save(bag).orTimeout(10, TimeUnit.SECONDS).whenComplete((ignored, error) -> main(() -> {
            if (bags.get(id) != bag) return;
            if (error != null) { warn(id, "metadata-save-failed", bag.items.size()); discardTransfer(bag); }
            else bag.durable = true;
        }));
    }
    boolean complete(UUID id) { Bag bag = bags.get(id); return bag == null; }
    void discard(UUID id) {
        Bag bag = bags.get(id);
        if (bag == null || bag.decided) return;
        for (UUID itemId : bag.items.keySet()) if (Bukkit.getEntity(itemId) instanceof Item item) clear(item, false);
        bags.remove(id);
    }
    private boolean transferring(Item item) {
        Bag bag = bags.get(owner(item));
        return bag != null && bag.decided && System.currentTimeMillis() >= bag.dueAt;
    }

    private void tick() {
        if (closed) return;
        long started = System.nanoTime(); int work = 0;
        // Rotate bags as well as limiting total work so one large team cannot starve other matches.
        for (int pass = 0; pass < ITEM_BUDGET; pass++) {
          int before = work;
          for (Bag bag : new ArrayList<>(bags.values())) {
            if (!bag.decided || !bag.durable || bag.loading || System.currentTimeMillis() < bag.dueAt) continue;
            if (work >= ITEM_BUDGET || System.nanoTime() - started >= TIME_BUDGET) break;
            if (bag.items.isEmpty()) { finish(bag); continue; }
            Location destination = bag.destination == null ? null : bag.destination.location();
            if (!bag.discarding && (destination == null || !Double.isFinite(destination.getX()) || !Double.isFinite(destination.getY()) || !Double.isFinite(destination.getZ()))) {
                discardTransfer(bag);
            }
            if (!bag.discarding && (!bag.destinationReady
                || !destination.getWorld().isChunkLoaded(destination.getBlockX() >> 4, destination.getBlockZ() >> 4))) {
                load(bag, destination.getWorld(), destination.getBlockX() >> 4, destination.getBlockZ() >> 4, ok -> {
                    if (ok) bag.destinationReady = true;
                    else discardTransfer(bag);
                }); continue;
            }
            Entry next = bag.items.values().iterator().next();
            Entity entity = Bukkit.getEntity(next.id);
            if (entity == null && !bag.discarding) {
                World source = Bukkit.getWorld(next.world);
                if (source == null) bag.failed++;
                if (source != null && !source.isChunkLoaded(next.x, next.z)) {
                    load(bag, source, next.x, next.z, ok -> { if (!ok) { bag.items.remove(next.id); bag.failed++; } });
                    continue;
                }
            }
            bag.items.remove(next.id); work++;
            if (entity instanceof Item item && idEquals(bag.id, owner(item))) {
                if (bag.discarding || !inside(bag, item.getLocation())) clear(item, false);
                else {
                    try {
                        if (item.teleport(destination)) {
                            // Resolve by UUID because cross-world teleport may replace the wrapper.
                            Entity moved = Bukkit.getEntity(next.id);
                            clear(moved instanceof Item target ? target : item, true);
                        } else { clear(item, false); bag.failed++; }
                    } catch (RuntimeException failure) { clear(item, false); bag.failed++; }
                }
            }
            if (bag.items.isEmpty()) finish(bag);
            else { bags.remove(bag.id); bags.put(bag.id, bag); }
          }
          if (work == before || work >= ITEM_BUDGET || System.nanoTime() - started >= TIME_BUDGET) break;
        }
    }

    private void discardTransfer(Bag bag) {
        if (!bag.discarding) bag.failed += bag.items.size();
        bag.discarding = bag.durable = true;
        bag.dueAt = 0;
    }

    private void load(Bag bag, World world, int x, int z, Consumer<Boolean> done) {
        bag.loading = true;
        CompletableFuture<Chunk> future;
        try { future = world.getChunkAtAsync(x, z, true); }
        catch (RuntimeException error) { bag.loading = false; done.accept(false); return; }
        future.orTimeout(10, TimeUnit.SECONDS).whenComplete((chunk, error) -> main(() -> {
            if (bags.get(bag.id) != bag) return;
            bag.loading = false;
            boolean available = error == null && chunk != null && world.isChunkLoaded(x, z);
            if (available && !bag.tickets.contains(chunk)) {
                try {
                    Ticket ticket = tickets.get(chunk);
                    if (ticket == null) {
                        ticket = new Ticket(); ticket.owned = chunk.addPluginChunkTicket(plugin); tickets.put(chunk, ticket);
                    }
                    ticket.users++; bag.tickets.add(chunk);
                } catch (RuntimeException failure) {
                    available = false;
                }
            }
            done.accept(available);
        }));
    }
    private void finish(Bag bag) {
        if (bags.remove(bag.id, bag)) {
            releaseTickets(bag);
            hold(bag, false);
            if (bag.failed > 0) warn(bag.id, "transfer-incomplete", bag.failed);
            submit(() -> { Files.deleteIfExists(directory.resolve(bag.id + ".json")); return null; });
        }
    }
    private void releaseTickets(Bag bag) {
        for (Chunk chunk : bag.tickets) {
            Ticket ticket = tickets.get(chunk);
            if (ticket != null && --ticket.users == 0) {
                tickets.remove(chunk);
                if (ticket.owned) chunk.removePluginChunkTicket(plugin);
            }
        }
        bag.tickets.clear();
    }
    private CompletableFuture<Void> save(Bag bag) {
        Saved snapshot = new Saved(bag.id, bag.world, bag.cell, bag.centerX, bag.centerZ, bag.half,
            bag.destination, bag.dueAt, List.copyOf(bag.items.values()));
        return submit(() -> {
            Files.createDirectories(directory);
            Path target = directory.resolve(snapshot.id + ".json"), temp = directory.resolve(snapshot.id + ".tmp");
            Files.writeString(temp, gson.toJson(snapshot), StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
            return null;
        });
    }
    private void refreshEntries(Bag bag) {
        for (UUID id : new ArrayList<>(bag.items.keySet())) {
            if (Bukkit.getEntity(id) instanceof Item item && idEquals(bag.id, owner(item))) bag.items.put(id, entry(item));
            else if (!bag.decided) bag.items.remove(id);
        }
    }
    private Entry entry(Item item) {
        Location at = item.getLocation();
        return new Entry(item.getUniqueId(), at.getWorld().getUID(), at.getBlockX() >> 4, at.getBlockZ() >> 4);
    }
    private boolean inside(Bag bag, Location at) {
        return at.getWorld() != null && at.getWorld().getUID().equals(bag.world)
            && Math.abs(at.getX() - bag.centerX) <= bag.half && Math.abs(at.getZ() - bag.centerZ) <= bag.half;
    }
    private UUID owner(Item item) { return parse(item.getPersistentDataContainer().get(marker, PersistentDataType.STRING)); }
    private static UUID parse(String value) { try { return value == null ? null : UUID.fromString(value); } catch (IllegalArgumentException bad) { return null; } }
    private static boolean idEquals(UUID a, UUID b) { return Objects.equals(a, b); }
    private void clear(Item item, boolean delivered) {
        item.getPersistentDataContainer().remove(marker); item.setUnlimitedLifetime(false);
        if (delivered) { item.setTicksLived(1); item.setPickupDelay(10); item.setVelocity(new Vector()); item.setOwner(null); item.setThrower(null); }
    }
    private void hold(Bag bag, boolean held) { if (bag.cell != null) arenas.holdLoot(bag.cell, held); }
    private void warn(UUID id, String reason, int count) { plugin.getLogger().warning("Match loot: match=" + id + ", reason=" + reason + ", items=" + count); }
    private <T> CompletableFuture<T> submit(Callable<T> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        try { writer.execute(() -> { try { result.complete(operation.call()); } catch (Exception error) { result.completeExceptionally(error); } }); }
        catch (RejectedExecutionException error) { result.completeExceptionally(error); }
        return result;
    }
    private void main(Runnable action) {
        if (closed || !plugin.isEnabled()) return;
        try { plugin.getServer().getScheduler().runTask(plugin, () -> { if (!closed && plugin.isEnabled()) action.run(); }); }
        catch (org.bukkit.plugin.IllegalPluginAccessException shutdown) {
            // Pending journal/entity data remains available to the next full server start.
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (ticker != null) ticker.cancel();
        HandlerList.unregisterAll(this);
        for (Bag bag : bags.values()) {
            if (bag.decided) {
                refreshEntries(bag);
                save(bag).whenComplete((ignored, error) -> { if (error != null) warn(bag.id, "shutdown-save-failed", bag.items.size()); });
            }
            else for (UUID id : bag.items.keySet()) if (Bukkit.getEntity(id) instanceof Item item) clear(item, false);
            releaseTickets(bag);
        }
        writer.shutdown();
        // Shutdown only: normal tick/event paths never wait for storage.
        try { if (!writer.awaitTermination(5, TimeUnit.SECONDS)) warn(null, "shutdown-save-timeout", 0); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
