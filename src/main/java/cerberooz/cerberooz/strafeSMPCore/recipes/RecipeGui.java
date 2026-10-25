package cerberooz.cerberooz.strafeSMPCore.recipes;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/** Shared slot layout: open fields are editable; glass separates navigation from recipe items. */
final class RecipeGui {
    static final int[] GRID = {10,11,12,19,20,21,28,29,30};
    static final int[] CONTENT = {
        10,11,12,13,14,15,16,19,20,21,22,23,24,25,
        28,29,30,31,32,33,34,37,38,39,40,41,42,43
    };
    static final int RESULT = 25;
    static final int BACK = 36;
    static final int CLOSE = 44;

    private RecipeGui() {}

    static String line(String text, int limit) {
        String value = text.replaceAll("\\s+", " ").strip();
        return value.codePointCount(0, value.length()) <= limit ? value
                : value.substring(0, value.offsetByCodePoints(0, limit - 1)) + "…";
    }

    static void frame(Inventory inventory) {
        ItemStack pane = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        var meta = pane.getItemMeta();
        meta.displayName(Component.text(" ", NamedTextColor.GRAY));
        pane.setItemMeta(meta);
        for (int slot = 0; slot < inventory.getSize(); slot++) inventory.setItem(slot, pane.clone());
    }
}
