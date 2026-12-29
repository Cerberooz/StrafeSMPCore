package cerberooz.cerberooz.strafeSMPCore.module;

import java.util.*;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import static org.mockito.Mockito.*;

/** Whitelist exceptions remain narrow while Amethyst Elytra metadata changes during play. */
public final class BanItemsVerification {
    private static int checks;
    private static final NamespacedKey MARKER = new NamespacedKey("strafesmpcore", "custom_item_id");

    public static void main(String[] args) throws Exception {
        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var blocks = org.bukkit.Registry.BLOCK;
            doReturn(null).when(blocks).get(any(NamespacedKey.class));
            menuClassification();
            verifyRules();
        }
    }

    private static void verifyRules() throws Exception {
        BanItemsModule module = mock(BanItemsModule.class, CALLS_REAL_METHODS);
        set(module, "ready", true);
        set(module, "enabled", true);
        set(module, "customItemId", MARKER);
        set(module, "variants", Map.of());
        set(module, "whitelistMaterials", Set.of());
        ItemStack prototype = item(Material.ELYTRA, "amethyst_elytra");
        ItemStack normal = item(Material.ELYTRA, null);
        ItemStack damaged = item(Material.ELYTRA, "amethyst_elytra");
        ItemStack broken = item(Material.ELYTRA, "amethyst_elytra");
        set(module, "whitelistVariants", Map.of(Material.ELYTRA, List.of(prototype)));
        set(module, "materials", Set.of());
        check(!module.isBanned(normal), "a whitelist exception alone does not ban ordinary elytras");

        set(module, "materials", Set.of(Material.ELYTRA, Material.NETHERITE_CHESTPLATE));
        check(module.isBanned(normal), "a broad ELYTRA ban still rejects an ordinary elytra");
        check(!module.isBanned(damaged), "same Strafe ID exempts worn wings without requiring identical metadata");
        check(!module.isBanned(broken), "same Strafe ID exempts the broken appearance and lockout tags");
        var player = mock(org.bukkit.entity.Player.class);
        var inventory = mock(org.bukkit.inventory.PlayerInventory.class);
        when(player.getInventory()).thenReturn(inventory);
        doNothing().when(module).queueCleanup(player);
        var glide = mock(org.bukkit.event.entity.EntityToggleGlideEvent.class);
        when(glide.getEntity()).thenReturn(player);
        when(glide.isGliding()).thenReturn(true);
        when(inventory.getChestplate()).thenReturn(normal);
        module.glide(glide);
        verify(glide).setCancelled(true);
        check(true, "the real glide handler rejects a normal elytra under the material ban");
        clearInvocations(glide);
        when(inventory.getChestplate()).thenReturn(broken);
        module.glide(glide);
        verify(glide, never()).setCancelled(true);
        check(true, "item-ban enforcement leaves the Amethyst exception to its own flight controller");
        check(module.isBanned(item(Material.ELYTRA, null)), "renaming or model data alone cannot grant the exception");
        check(module.isBanned(item(Material.ELYTRA, "different_custom_item")), "another custom item ID cannot grant the exception");
        check(module.isBanned(item(Material.NETHERITE_CHESTPLATE, "amethyst_elytra")),
                "the exception never spreads to a different base material");
        check(module.isBanned(item(Material.ELYTRA, "otherplugin:amethyst_elytra")),
                "an unrelated marker value cannot grant the exception");

        ItemStack exactBan = item(Material.ELYTRA, "amethyst_elytra");
        when(exactBan.isSimilar(broken)).thenReturn(true);
        set(module, "variants", Map.of(Material.ELYTRA, List.of(exactBan)));
        check(module.isBanned(broken), "an exact item ban takes precedence over the Amethyst exception");
        set(module, "variants", Map.of());

        ItemStack ordinaryPrototype = item(Material.ELYTRA, null);
        ItemStack exactOrdinary = item(Material.ELYTRA, null);
        when(ordinaryPrototype.isSimilar(exactOrdinary)).thenReturn(true);
        set(module, "whitelistVariants", Map.of(Material.ELYTRA, List.of(ordinaryPrototype)));
        check(!module.isBanned(exactOrdinary), "non-Amethyst exact exceptions continue to match");
        check(module.isBanned(damaged), "an ordinary prototype cannot exempt an Amethyst item by material alone");
        check(module.isBanned(normal), "an ordinary variant exception does not exempt other elytras");
        set(module, "whitelistMaterials", Set.of(Material.ELYTRA));
        check(module.isBanned(normal), "an equal-specificity material whitelist cannot override the material ban");
        set(module, "enabled", false);
        check(!module.isBanned(normal), "disabled module retains its existing behavior");
        System.out.println("Banned items verification passed: " + checks + " assertions");
    }

    private static ItemStack item(Material material, String id) {
        ItemStack item = mock(ItemStack.class);
        ItemMeta meta = mock(ItemMeta.class);
        PersistentDataContainer data = mock(PersistentDataContainer.class);
        when(item.getType()).thenReturn(material);
        when(item.hasItemMeta()).thenReturn(true);
        when(item.getItemMeta()).thenReturn(meta);
        when(meta.getPersistentDataContainer()).thenReturn(data);
        when(data.get(MARKER, PersistentDataType.STRING)).thenReturn(id);
        when(data.isEmpty()).thenReturn(id == null);
        when(item.clone()).thenReturn(item);
        return item;
    }

    private static void menuClassification() throws Exception {
        ItemStack vanilla = item(Material.ELYTRA, null);
        check(prototype(vanilla) == null, "vanilla Elytra with item metadata creates a material rule");
        var worn = mock(org.bukkit.inventory.meta.Damageable.class);
        when(worn.getDamage()).thenReturn(187);
        var data = mock(PersistentDataContainer.class);
        when(data.isEmpty()).thenReturn(true);
        when(worn.getPersistentDataContainer()).thenReturn(data);
        when(vanilla.getItemMeta()).thenReturn(worn);
        check(prototype(vanilla) == null, "wear no longer turns an ordinary Elytra into an exact-item ban");
        when(worn.hasEnchants()).thenReturn(true);
        when(worn.hasDisplayName()).thenReturn(true);
        check(prototype(vanilla) == null, "vanilla enchants and anvil names still ban the entire material");
        when(worn.hasItemModel()).thenReturn(true);
        when(worn.getItemModel()).thenReturn(NamespacedKey.minecraft("elytra"));
        check(prototype(vanilla) == null, "the explicit vanilla Elytra model remains a material rule");
        when(worn.getItemModel()).thenReturn(new NamespacedKey("anotherplugin", "custom_wings"));
        check(prototype(vanilla) == vanilla, "a custom item model remains an exact variant");
        ItemStack amethyst = item(Material.ELYTRA, "amethyst_elytra");
        check(prototype(amethyst) == amethyst, "Amethyst marker keeps its rule specific to the custom item");
        ItemStack modeled = item(Material.ELYTRA, null);
        when(modeled.getItemMeta().hasCustomModelData()).thenReturn(true);
        check(prototype(modeled) == modeled, "custom model data preserves other custom Elytra variants");
        ItemStack other = item(Material.NETHERITE_CHESTPLATE, null);
        check(prototype(other) == other, "non-Elytra rules retain their existing exact-data classification");
    }

    private static Object prototype(ItemStack item) throws Exception {
        var rule = Class.forName(BanItemsModule.class.getName() + "$Rule");
        var from = rule.getDeclaredMethod("from", ItemStack.class);
        var prototype = rule.getDeclaredMethod("prototype");
        from.setAccessible(true);
        prototype.setAccessible(true);
        return prototype.invoke(from.invoke(null, item));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var field = BanItemsModule.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
