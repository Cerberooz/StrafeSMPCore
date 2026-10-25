package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemMendEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.EquippableComponent;
import org.bukkit.inventory.meta.components.UseCooldownComponent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** One durable lockout per player, shared by every carried Amethyst Elytra. Bukkit-thread only. */
final class AmethystElytraController implements Listener, AutoCloseable {
    private static final int INTERVAL = 5;
    private static final byte READY = 0, WARNING = 1, BROKEN = 2;
    private static final String ROOT = "items.amethyst_elytra.brittle.";
    private static final NamespacedKey COOLDOWN = new NamespacedKey("strafesmpcore", "amethyst_elytra");
    private static final NamespacedKey READY_MODEL = new NamespacedKey("strafesmpcore", "amethyst_elytra");
    private static final NamespacedKey BROKEN_MODEL = new NamespacedKey("strafesmpcore", "amethyst_elytra_broken");
    // Returns the already-read metadata only for a matching Elytra.
    private final Function<ItemStack, ItemMeta> inspect;
    private final Predicate<Player> inCombat;
    private final Function<Player, Predicate<Player>> opponentFilter;
    private final BooleanSupplier enabled;
    private final Supplier<YamlConfiguration> config;
    private final Messages messages;
    private final NamespacedKey phaseKey, countdownKey, repairKey, itemBrokenKey;
    private final BukkitTask task;
    private final Set<UUID> displayed = new HashSet<>();
    private YamlConfiguration settingsSource;
    private Settings settings;

    private record Settings(double radius, double minimumOpponentY, int countdownTicks, int repairTicks) {}
    private record CarriedItem(int slot, ItemStack item, ItemMeta meta) {}

    AmethystElytraController(JavaPlugin plugin, Messages messages, Function<ItemStack, ItemMeta> inspect,
                            Predicate<Player> inCombat, Function<Player, Predicate<Player>> opponentFilter,
                            BooleanSupplier enabled, Supplier<YamlConfiguration> config) {
        this.messages = messages; this.inspect = inspect; this.inCombat = inCombat;
        this.opponentFilter = opponentFilter;
        this.enabled = enabled; this.config = config;
        phaseKey = new NamespacedKey(plugin, "amethyst_elytra_phase");
        countdownKey = new NamespacedKey(plugin, "amethyst_elytra_countdown_ticks");
        repairKey = new NamespacedKey(plugin, "amethyst_elytra_repair_ticks");
        itemBrokenKey = new NamespacedKey(plugin, "elytra_broken");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, INTERVAL);
    }

    static void appearance(ItemMeta meta, boolean broken) {
        meta.setUnbreakable(true);
        meta.addItemFlags(ItemFlag.HIDE_UNBREAKABLE);
        if (meta instanceof Damageable damageable) {
            int maxDamage = damageable.hasMaxDamage() ? damageable.getMaxDamage() : Material.ELYTRA.getMaxDurability();
            damageable.setDamage(broken ? Math.max(1, maxDamage - 1) : 0);
        }
        EquippableComponent equipment = meta.getEquippable();
        equipment.setSlot(EquipmentSlot.CHEST);
        equipment.setModel(broken ? BROKEN_MODEL : READY_MODEL);
        equipment.setDamageOnHurt(false);
        meta.setEquippable(equipment);
    }

    private static int ticks(YamlConfiguration source, String name, int fallback) {
        return Math.max(1, Math.min(300, source.getInt(ROOT + name, fallback))) * 20;
    }

    private Settings settings() {
        YamlConfiguration source = config.get();
        // CustomItemsModule publishes a new configuration object on each reload.
        if (settings == null || source != settingsSource) {
            settings = new Settings(Math.max(1, Math.min(1024, source.getDouble(ROOT + "player-radius", 200))),
                source.getDouble(ROOT + "minimum-opponent-y", 60),
                ticks(source, "deactivate-seconds", 3), ticks(source, "repair-seconds", 10));
            settingsSource = source;
        }
        return settings;
    }

    private boolean matches(ItemStack item) {
        return inspect.apply(item) != null;
    }

    private byte phase(Player player) {
        return player.getPersistentDataContainer().getOrDefault(phaseKey, PersistentDataType.BYTE, READY);
    }

    private void tick() {
        if (!enabled.getAsBoolean()) {
            for (Player player : Bukkit.getOnlinePlayers()) clearOverlay(player);
            return;
        }
        Settings current = settings();
        for (Player player : Bukkit.getOnlinePlayers()) update(player, current);
    }

    private void update(Player player, Settings settings) {
        ItemStack[] contents = player.getInventory().getContents();
        List<CarriedItem> carried = null;
        for (int slot = 0; slot < contents.length; slot++) {
            ItemMeta meta = inspect.apply(contents[slot]);
            if (meta == null) continue;
            if (carried == null) carried = new ArrayList<>(2);
            carried.add(new CarriedItem(slot, contents[slot], meta));
        }
        boolean carrying = carried != null;
        var data = player.getPersistentDataContainer();
        byte phase = phase(player);
        if (!carrying && phase == READY) { clearOverlay(player); return; }
        Location origin = player.getLocation();
        boolean nearby = nearbyOpponent(player, origin, settings);
        int countdownTicks = settings.countdownTicks(), repairTicks = settings.repairTicks();
        int beep = 0;
        boolean justBroken = false, repaired = false;
        if (phase != BROKEN) {
            if (!nearby) {
                phase = READY; data.remove(countdownKey);
            } else if (phase == READY) {
                phase = WARNING;
                data.set(countdownKey, PersistentDataType.INTEGER, countdownTicks);
                beep = countdownTicks / 20;
                messages.send(player, "custom-items.elytra-entering-combat", Map.of("seconds", countdownTicks / 20));
            } else {
                int previous = Math.min(countdownTicks, Math.max(INTERVAL,
                    data.getOrDefault(countdownKey, PersistentDataType.INTEGER, countdownTicks)));
                int left = Math.max(0, previous - INTERVAL);
                if (left == 0) {
                    phase = BROKEN; justBroken = true;
                    data.remove(countdownKey); data.set(repairKey, PersistentDataType.INTEGER, repairTicks);
                } else {
                    data.set(countdownKey, PersistentDataType.INTEGER, left);
                    if ((left + 19) / 20 != (previous + 19) / 20) beep = (left + 19) / 20;
                }
            }
        }
        if (phase == BROKEN) {
            int remaining = Math.min(repairTicks, Math.max(INTERVAL,
                data.getOrDefault(repairKey, PersistentDataType.INTEGER, repairTicks)));
            if (nearby || inCombat.test(player)) {
                remaining = repairTicks;
                // A long cooldown keeps the shared client overlay visually full while unsafe.
                if (player.getCooldown(COOLDOWN) < 900_000) player.setCooldown(COOLDOWN, 1_000_000);
            } else if (!displayed.contains(player.getUniqueId()) || player.getCooldown(COOLDOWN) > repairTicks) {
                player.setCooldown(COOLDOWN, remaining);
            } else {
                remaining -= INTERVAL;
            }
            if (remaining <= 0) {
                phase = READY; repaired = true; data.remove(repairKey); clearOverlay(player);
            } else {
                data.set(repairKey, PersistentDataType.INTEGER, remaining);
                displayed.add(player.getUniqueId());
            }
        }
        if (phase == READY) data.remove(phaseKey);
        else data.set(phaseKey, PersistentDataType.BYTE, phase);
        // Item metadata represents the player's state only; it never owns a repair timer.
        if (carrying) synchronizeItems(player, carried, phase == BROKEN, repairTicks);
        if (beep > 0) player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.7f,
            Math.min(2f, 1f + (countdownTicks / 20f - beep) * 0.25f));
        if (justBroken) player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 1f, 1f);
        if (phase == BROKEN && player.isGliding() && matches(player.getInventory().getChestplate())) player.setGliding(false);
        if (repaired && carrying) player.playSound(player.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.7f, 1.2f);
    }

    private boolean nearbyOpponent(Player player, Location origin, Settings settings) {
        boolean belowCutoff = origin.getY() < settings.minimumOpponentY();
        double radiusSquared = settings.radius() * settings.radius();
        Predicate<Player> counts = null;
        // Retain Paper's spatial index; stop expensive filtering at the first valid opponent.
        // getNearbyPlayers still creates a candidate collection, but never loads chunks.
        for (Player other : player.getWorld().getNearbyPlayers(origin, settings.radius())) {
            if (other.getUniqueId().equals(player.getUniqueId())) continue;
            Location at = other.getLocation();
            if (!belowCutoff && at.getY() < settings.minimumOpponentY()) continue;
            if (at.distanceSquared(origin) > radiusSquared) continue;
            if (counts == null) counts = opponentFilter.apply(player);
            if (counts.test(other)) return true;
        }
        return false;
    }

    private void synchronizeItems(Player player, List<CarriedItem> carried, boolean broken, int repairTicks) {
        NamespacedKey expectedModel = broken ? BROKEN_MODEL : READY_MODEL;
        for (CarriedItem carriedItem : carried) {
            ItemStack item = carriedItem.item();
            ItemMeta meta = carriedItem.meta();
            boolean oldBroken = meta.getPersistentDataContainer().getOrDefault(itemBrokenKey, PersistentDataType.BYTE, (byte) 0) == 1;
            int expectedDamage = 0;
            if (broken && meta instanceof Damageable damageable)
                expectedDamage = Math.max(1, (damageable.hasMaxDamage() ? damageable.getMaxDamage() : Material.ELYTRA.getMaxDurability()) - 1);
            boolean correctDamage = meta instanceof Damageable damageable && damageable.getDamage() == expectedDamage;
            UseCooldownComponent existingCooldown = meta.hasUseCooldown() ? meta.getUseCooldown() : null;
            boolean correctCooldown = broken ? existingCooldown != null && COOLDOWN.equals(existingCooldown.getCooldownGroup())
                && existingCooldown.getCooldownSeconds() == repairTicks / 20f
                : !meta.hasUseCooldown();
            if (oldBroken == broken && meta.isUnbreakable() && correctDamage && correctCooldown
                && expectedModel.equals(meta.getEquippable().getModel())) continue;
            if (broken) {
                meta.getPersistentDataContainer().set(itemBrokenKey, PersistentDataType.BYTE, (byte) 1);
                UseCooldownComponent cooldown = meta.getUseCooldown();
                cooldown.setCooldownGroup(COOLDOWN); cooldown.setCooldownSeconds(repairTicks / 20f);
                meta.setUseCooldown(cooldown);
            } else {
                meta.getPersistentDataContainer().remove(itemBrokenKey);
                meta.setUseCooldown(null);
            }
            appearance(meta, broken);
            item.setItemMeta(meta); player.getInventory().setItem(carriedItem.slot(), item);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void glide(EntityToggleGlideEvent event) {
        if (event.isGliding() && event.getEntity() instanceof Player player
            && matches(player.getInventory().getChestplate()) && phase(player) == BROKEN) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(PlayerItemDamageEvent event) {
        if (matches(event.getItem())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mend(PlayerItemMendEvent event) {
        if (matches(event.getItem()) && phase(event.getPlayer()) == BROKEN) event.setCancelled(true);
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        // Logging out cannot contribute safe time or retain partially completed repair.
        if (phase(event.getPlayer()) == BROKEN) event.getPlayer().getPersistentDataContainer()
            .set(repairKey, PersistentDataType.INTEGER, settings().repairTicks());
        clearOverlay(event.getPlayer());
    }

    private void clearOverlay(Player player) {
        if (displayed.remove(player.getUniqueId())) player.setCooldown(COOLDOWN, 0);
    }

    @Override public void close() {
        task.cancel();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (phase(player) == BROKEN) player.getPersistentDataContainer()
                .set(repairKey, PersistentDataType.INTEGER, settings().repairTicks());
            clearOverlay(player);
        }
        org.bukkit.event.HandlerList.unregisterAll(this);
    }
}
