package cerberooz.cerberooz.strafeSMPCore.module;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareGrindstoneEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemMendEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.GrindstoneInventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Durability migration and actual repair event paths, including legacy items. */
final class AmethystDurabilityVerification {
    private static final NamespacedKey VERSION = new NamespacedKey("strafesmpcore", "amethyst_durability");

    static void run() {
        var config = new YamlConfiguration();
        var identities = new IdentityHashMap<ItemStack, String>();
        var listener = new AmethystDurability(identities::get, () -> config);
        for (var entry : Map.of("pickaxe", 150, "hoe", 350, "sword", 2000, "elytra", 200).entrySet()) {
            String id = "amethyst_" + entry.getKey();
            Material material = entry.getKey().equals("elytra") ? Material.ELYTRA
                : Material.valueOf("NETHERITE_" + entry.getKey().toUpperCase(java.util.Locale.ROOT));
            Gear gear = gear(material, 0);
            identities.put(gear.item(), id);
            check(AmethystDurability.apply(gear.meta(), material, id, config), "Existing item is migrated");
            check(gear.meta().getMaxDamage() == entry.getValue(), "Default maximum for " + id);
            check(!AmethystDurability.apply(gear.meta(), material, id, config), "Unchanged item avoids metadata writes");
            var mend = mock(PlayerItemMendEvent.class);
            when(mend.getItem()).thenReturn(gear.item());
            listener.mend(mend);
            verify(mend, never()).setCancelled(anyBoolean());
            config.set("items." + id + ".unmendable", true);
            listener.mend(mend);
            verify(mend).setCancelled(true);
            config.set("items." + id + ".unmendable", false);
            clearInvocations(mend);
            listener.mend(mend);
            verify(mend, never()).setCancelled(anyBoolean());
            var damage = mock(PlayerItemDamageEvent.class);
            when(damage.getItem()).thenReturn(gear.item());
            when(damage.getDamage()).thenReturn(0); // Vanilla Unbreaking prevented this wear.
            listener.damage(damage);
            verify(damage, never()).setDamage(anyInt());
            verify(damage, never()).setCancelled(anyBoolean());
            when(damage.getDamage()).thenReturn(1);
            listener.damage(damage);
            verify(damage, never()).setDamage(anyInt());
        }

        Gear worn = gear(Material.NETHERITE_PICKAXE, 1015);
        AmethystDurability.apply(worn.meta(), Material.NETHERITE_PICKAXE, "amethyst_pickaxe", config);
        check(worn.meta().getDamage() == 75, "Legacy tool retains half wear");
        config.set("items.amethyst_pickaxe.max-durability", 300);
        AmethystDurability.apply(worn.meta(), Material.NETHERITE_PICKAXE, "amethyst_pickaxe", config);
        check(worn.meta().getDamage() == 150, "Reload preserves wear fraction");
        check(!AmethystDurability.apply(worn.meta(), Material.NETHERITE_PICKAXE, "molers_dream", config),
            "Other custom tools retain their durability policy");
        Gear legacyElytra = gear(Material.ELYTRA, 431);
        when(legacyElytra.meta().isUnbreakable()).thenReturn(true);
        AmethystDurability.apply(legacyElytra.meta(), Material.ELYTRA, "amethyst_elytra", config);
        check(legacyElytra.meta().getDamage() == 0 && legacyElytra.meta().getMaxDamage() == 200,
            "Legacy proximity damage does not exhaust a migrated Elytra");

        Gear original = gear(Material.NETHERITE_SWORD, 100);
        Gear repaired = gear(Material.NETHERITE_SWORD, 10);
        Gear unchanged = gear(Material.NETHERITE_SWORD, 100);
        identities.put(original.item(), "amethyst_sword");
        identities.put(repaired.item(), "amethyst_sword");
        identities.put(unchanged.item(), "amethyst_sword");
        config.set("items.amethyst_sword.unmendable", true);
        var anvil = mock(AnvilInventory.class);
        when(anvil.getItem(0)).thenReturn(original.item());
        var prepare = mock(PrepareAnvilEvent.class);
        when(prepare.getInventory()).thenReturn(anvil);
        when(prepare.getResult()).thenReturn(repaired.item());
        listener.anvil(prepare);
        verify(prepare).setResult(null);

        clearInvocations(prepare);
        when(prepare.getResult()).thenReturn(unchanged.item());
        listener.anvil(prepare);
        verify(prepare, never()).setResult(any());
        when(anvil.getItem(1)).thenReturn(repaired.item());
        listener.anvil(prepare);
        verify(prepare).setResult(null);

        when(anvil.getItem(1)).thenReturn(null);
        var click = mock(InventoryClickEvent.class);
        var view = mock(InventoryView.class);
        when(click.getView()).thenReturn(view);
        when(view.getTopInventory()).thenReturn(anvil);
        when(click.getRawSlot()).thenReturn(2);
        when(click.getCurrentItem()).thenReturn(repaired.item());
        listener.click(click);
        verify(click).setCancelled(true);

        var grindstone = mock(GrindstoneInventory.class);
        when(grindstone.getItem(0)).thenReturn(original.item());
        var grind = mock(PrepareGrindstoneEvent.class);
        when(grind.getInventory()).thenReturn(grindstone);
        when(grind.getResult()).thenReturn(repaired.item());
        listener.grindstone(grind);
        verify(grind).setResult(null);

        var crafting = mock(CraftingInventory.class);
        when(crafting.getMatrix()).thenReturn(new ItemStack[] {original.item(), repaired.item()});
        var craft = mock(PrepareItemCraftEvent.class);
        when(craft.isRepair()).thenReturn(true);
        when(craft.getInventory()).thenReturn(crafting);
        listener.craft(craft);
        verify(crafting).setResult(null);

        config.set("items.amethyst_sword.unmendable", false);
        clearInvocations(prepare, click, grind, crafting);
        when(prepare.getResult()).thenReturn(repaired.item());
        listener.anvil(prepare);
        verify(prepare, never()).setResult(any());
        listener.click(click);
        verify(click, never()).setCancelled(anyBoolean());
        listener.grindstone(grind);
        verify(grind, never()).setResult(any());
        listener.craft(craft);
        verify(crafting, never()).setResult(any());

        // Restrictions on one item never affect another, including when used as a repair ingredient.
        config.set("items.amethyst_pickaxe.unmendable", true);
        var restricted = gear(Material.NETHERITE_PICKAXE, 10);
        identities.put(restricted.item(), "amethyst_pickaxe");
        var allowedMend = mock(PlayerItemMendEvent.class);when(allowedMend.getItem()).thenReturn(original.item());
        listener.mend(allowedMend);verify(allowedMend, never()).setCancelled(anyBoolean());
        when(anvil.getItem(1)).thenReturn(restricted.item());listener.anvil(prepare);verify(prepare).setResult(null);
        when(crafting.getMatrix()).thenReturn(new ItemStack[]{original.item(),restricted.item()});listener.craft(craft);verify(crafting).setResult(null);
        config.set("items.amethyst_pickaxe.unmendable", false);
        clearInvocations(prepare, crafting);listener.anvil(prepare);listener.craft(craft);
        verify(prepare, never()).setResult(any());verify(crafting, never()).setResult(any());

        var vanillaMend = mock(PlayerItemMendEvent.class);
        Gear vanilla = gear(Material.DIAMOND_SWORD, 30);
        when(vanillaMend.getItem()).thenReturn(vanilla.item());
        listener.mend(vanillaMend);
        verify(vanillaMend, never()).setCancelled(anyBoolean());
        clearInvocations(prepare);
        Gear vanillaOriginal = gear(Material.NETHERITE_SWORD, 100);
        Gear vanillaRepaired = gear(Material.NETHERITE_SWORD, 10);
        when(anvil.getItem(0)).thenReturn(vanillaOriginal.item());
        when(prepare.getResult()).thenReturn(vanillaRepaired.item());
        listener.anvil(prepare);
        verify(prepare, never()).setResult(any());
        System.out.println("Amethyst durability verification passed: maxima, migration, Unbreaking, Mending and repair paths.");
    }

    private record Gear(ItemStack item, Damageable meta) {}

    private static Gear gear(Material material, int damage) {
        var item = mock(ItemStack.class);
        var meta = mock(Damageable.class);
        var data = mock(PersistentDataContainer.class);
        var maximum = new AtomicInteger(material == Material.ELYTRA ? 432 : 2031);
        var wear = new AtomicInteger(damage);
        var tagged = new AtomicBoolean();
        when(item.getType()).thenReturn(material);
        when(item.getItemMeta()).thenReturn(meta);
        when(meta.getPersistentDataContainer()).thenReturn(data);
        when(data.has(VERSION, PersistentDataType.BYTE)).thenAnswer(call -> tagged.get());
        doAnswer(call -> { tagged.set(true); return null; }).when(data).set(VERSION, PersistentDataType.BYTE, (byte) 1);
        when(meta.hasMaxDamage()).thenAnswer(call -> maximum.get() > 0);
        when(meta.getMaxDamage()).thenAnswer(call -> maximum.get());
        doAnswer(call -> { maximum.set(call.getArgument(0)); return null; }).when(meta).setMaxDamage(anyInt());
        when(meta.getDamage()).thenAnswer(call -> wear.get());
        doAnswer(call -> { wear.set(call.getArgument(0)); return null; }).when(meta).setDamage(anyInt());
        return new Gear(item, meta);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
