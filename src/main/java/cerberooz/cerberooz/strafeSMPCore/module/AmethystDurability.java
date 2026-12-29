package cerberooz.cerberooz.strafeSMPCore.module;

import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareGrindstoneEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerItemMendEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.GrindstoneInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

/** Native item durability keeps vanilla Unbreaking and item-break handling. */
final class AmethystDurability implements Listener {
    private static final Map<String, Integer> DEFAULTS = Map.of(
        "amethyst_pickaxe", 150, "amethyst_hoe", 350, "amethyst_sword", 2000, "amethyst_elytra", 200);
    private static final NamespacedKey VERSION = new NamespacedKey("strafesmpcore", "amethyst_durability");
    private static final NamespacedKey BROKEN = new NamespacedKey("strafesmpcore", "elytra_broken");
    private final Function<ItemStack, String> identify;
    private final Supplier<? extends ConfigurationSection> config;

    AmethystDurability(Function<ItemStack, String> identify, Supplier<? extends ConfigurationSection> config) {
        this.identify = identify;
        this.config = config;
    }

    static boolean supports(String id) { return id != null && DEFAULTS.containsKey(id); }

    static boolean unmendable(String id, ConfigurationSection config) {
        return supports(id) && config.getBoolean("items." + id + ".unmendable", false);
    }

    private boolean unmendable(ItemStack item) { return unmendable(identify.apply(item), config.get()); }

    static boolean apply(ItemMeta meta, Material material, String id, ConfigurationSection config) {
        if (!supports(id) || !(meta instanceof Damageable damageable)) return false;
        int maximum = Math.max(1, config.getInt("items." + id + ".max-durability", DEFAULTS.get(id)));
        boolean legacy = !meta.getPersistentDataContainer().has(VERSION, PersistentDataType.BYTE);
        boolean changed = legacy || !damageable.hasMaxDamage() || damageable.getMaxDamage() != maximum
            || meta.isUnbreakable();
        if (changed) {
            int oldMaximum = damageable.hasMaxDamage() ? damageable.getMaxDamage() : material.getMaxDurability();
            int damage = damageable.getDamage();
            // Legacy Elytras used synthetic damage only to display their proximity lockout.
            if (legacy && id.equals("amethyst_elytra") && meta.isUnbreakable()) damage = 0;
            int adjusted = oldMaximum > 0
                ? (int) Math.min(maximum, Math.ceil((double) damage * maximum / oldMaximum)) : damage;
            damageable.setMaxDamage(maximum);
            damageable.setDamage(Math.max(0, adjusted));
            meta.setUnbreakable(false);
            meta.getPersistentDataContainer().set(VERSION, PersistentDataType.BYTE, (byte) 1);
        }
        return changed;
    }

    private void normalize(ItemStack item) {
        String id = identify.apply(item);
        if (id == null) return;
        ItemMeta meta = item.getItemMeta();
        if (apply(meta, item.getType(), id, config.get())) {
            if (id.equals("amethyst_elytra")) {
                boolean broken = meta.getPersistentDataContainer().getOrDefault(BROKEN, PersistentDataType.BYTE, (byte) 0) == 1;
                AmethystElytraController.appearance(meta, broken);
            }
            item.setItemMeta(meta);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mend(PlayerItemMendEvent event) {
        if (unmendable(event.getItem())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void damage(PlayerItemDamageEvent event) {
        normalize(event.getItem());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void anvil(PrepareAnvilEvent event) {
        if (blocksRepair(event.getInventory().getItem(0), event.getInventory().getItem(1), event.getResult()))
            event.setResult(null);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void grindstone(PrepareGrindstoneEvent event) {
        if (blocksRepair(event.getInventory().getItem(0), event.getInventory().getItem(1), event.getResult()))
            event.setResult(null);
    }

    private boolean blocksRepair(ItemStack first, ItemStack second, ItemStack result) {
        if (result == null) return false;
        if (unmendable(second)) return true;
        if (!unmendable(first)) return false;
        if (!(first.getItemMeta() instanceof Damageable before)
            || !(result.getItemMeta() instanceof Damageable after)) return true;
        // Compare wear fractions so changing the configured maximum cannot count as repair.
        int beforeMax = before.hasMaxDamage() ? before.getMaxDamage() : first.getType().getMaxDurability();
        int afterMax = after.hasMaxDamage() ? after.getMaxDamage() : result.getType().getMaxDurability();
        return identify.apply(result) == null
            || (long) after.getDamage() * beforeMax < (long) before.getDamage() * afterMax;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void craft(PrepareItemCraftEvent event) {
        if (!event.isRepair()) return;
        for (ItemStack item : event.getInventory().getMatrix()) {
            if (unmendable(item)) { event.getInventory().setResult(null); return; }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        var inventory = event.getView().getTopInventory();
        if (event.getRawSlot() == 2 && (inventory instanceof AnvilInventory || inventory instanceof GrindstoneInventory)
            && blocksRepair(inventory.getItem(0), inventory.getItem(1), event.getCurrentItem())) {
            event.setCancelled(true);
            return;
        }
        normalize(event.getCurrentItem());
        normalize(event.getCursor());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void open(InventoryOpenEvent event) {
        for (ItemStack item : event.getInventory().getContents()) normalize(item);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void held(PlayerItemHeldEvent event) {
        normalize(event.getPlayer().getInventory().getItem(event.getNewSlot()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        normalize(event.getItem().getItemStack());
    }
}
