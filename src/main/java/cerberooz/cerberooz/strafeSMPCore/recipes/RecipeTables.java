package cerberooz.cerberooz.strafeSMPCore.recipes;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;

/** Portable special tables. Grids are ghost patterns; real items never enter a menu or escrow. */
public final class RecipeTables implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final RecipesModule module;
    private boolean closed;
    public RecipeTables(JavaPlugin plugin, RecipesModule module) { this.plugin = plugin; this.module = module; }

    public void open(Player player) {
        if (!canUse(player)) { say(player, "Recipes are unavailable or you do not have permission."); return; }
        Table table = new Table(player.getUniqueId());
        table.inventory = Bukkit.createInventory(table, 45, Component.text("Advanced crafting · 3×3", NamedTextColor.DARK_AQUA));
        render(player, table); player.openInventory(table.inventory);
    }
    public void openRecipe(Player player, RecipeDefinition recipe) {
        if (!canUse(player) || !recipe.enabled() || !recipe.specialTable() || !module.allowed(recipe, player)) { say(player, "This recipe is not available here."); return; }
        Table table = new Table(player.getUniqueId());
        List<ItemStack> ingredients = recipe.ingredients();
        for (int n = 0; n < ingredients.size(); n++) table.grid[n] = ingredients.get(n);
        table.recipeId = recipe.id();
        table.inventory = Bukkit.createInventory(table, 45, Component.text("Advanced crafting · 3×3", NamedTextColor.DARK_AQUA));
        render(player, table); player.openInventory(table.inventory);
    }
    private boolean canUse(Player player) {
        return !closed && module.ready() && !player.isDead() && player.getGameMode() != org.bukkit.GameMode.SPECTATOR && (player.hasPermission("strafesmpcore.recipes.use") || player.hasPermission("strafesmpcore.recipes.admin") || player.hasPermission("strafesmpcore.admin"));
    }
    private static void say(Player player, String text) { player.sendMessage(Component.text(text, NamedTextColor.AQUA)); }
    private static ItemStack icon(Material type, String name) { return icon(type, name, ""); }
    private static ItemStack icon(Material type, String name, String description) {
        return preview(new ItemStack(type), name, description);
    }
    private static ItemStack preview(ItemStack item, String name, String description) {
        ItemStack copy = item.clone(); ItemMeta meta = copy.getItemMeta();
        meta.displayName(Component.text(RecipeGui.line(name, 48), NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        String hint = RecipeGui.line(description, 64);
        meta.lore(hint.isBlank() ? List.of() : List.of(Component.text(hint, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
        copy.setItemMeta(meta); return copy;
    }
    private void render(Player player, Table table) {
        RecipeGui.frame(table.inventory);
        for (int n = 0; n < table.grid.length; n++) {
            ItemStack item = table.grid[n];
            table.inventory.setItem(RecipeGui.GRID[n], item == null ? icon(Material.LIGHT_BLUE_STAINED_GLASS_PANE, "Ingredient " + (n + 1), "Click: place selected item · Right-click: clear") : preview(item, item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' '), "Right-click to clear"));
        }
        List<RecipeDefinition> matches = matching(player, table);
        RecipeDefinition match = choose(table, matches);
        table.inventory.setItem(2, icon(Material.CHEST, "Ingredients", "Select an inventory item, then a slot"));
        table.inventory.setItem(4, icon(Material.CRAFTING_TABLE, "Advanced crafting · 3×3", matches.size() > 1 ? matches.size() + " matches · Click to switch" : "Click the result to craft"));
        table.inventory.setItem(7, icon(Material.PAPER, "Result", "Click below to craft"));
        table.inventory.setItem(16, table.selected == null ? icon(Material.CHEST, "Select ingredient", "Click an inventory item") : preview(table.selected, "Selected ingredient", "Click a slot to place"));
        table.inventory.setItem(23, icon(Material.ARROW, "Produces"));
        table.inventory.setItem(25, match == null ? icon(Material.BARRIER, "No matching recipe", "Check ingredients and recipe requirements") : preview(match.result(), "Craft · " + match.title(), "Click to craft " + match.result().getAmount() + " item(s)"));
        table.inventory.setItem(40, icon(Material.RED_DYE, "Clear pattern", "Keeps your inventory items"));
        table.inventory.setItem(RecipeGui.BACK, icon(Material.BOOK, "Back to recipes", "View recipes"));
        table.inventory.setItem(RecipeGui.CLOSE, icon(Material.BARRIER, "Close"));
    }
    private List<RecipeDefinition> matching(Player player, Table table) {
        List<RecipeDefinition> matches = new ArrayList<>();
        for (RecipeDefinition recipe : module.list()) {
            if (!recipe.enabled() || !recipe.specialTable() || !module.allowed(recipe, player)) continue;
            if (gridMatches(recipe, table.grid, 3)) matches.add(recipe);
        }
        return matches;
    }
    private static RecipeDefinition choose(Table table, List<RecipeDefinition> matches) {
        for (RecipeDefinition recipe : matches) if (recipe.id().equals(table.recipeId)) return recipe;
        if (matches.isEmpty()) { table.recipeId = null; return null; }
        table.recipeId = matches.getFirst().id(); return matches.getFirst();
    }
    private boolean gridMatches(RecipeDefinition recipe, ItemStack[] grid, int size) {
        List<ItemStack> wanted = recipe.ingredients();
        if (!recipe.shaped()) {
            List<ItemStack> actual = Arrays.stream(grid).filter(Objects::nonNull).toList();
            if (wanted.size() != actual.size()) return false;
            boolean[][] compatible = new boolean[wanted.size()][actual.size()];
            for (int i = 0; i < wanted.size(); i++) for (int j = 0; j < actual.size(); j++) compatible[i][j] = module.matches(recipe, wanted.get(i), actual.get(j));
            int[] capacities = new int[actual.size()]; Arrays.fill(capacities, 1);
            return RecipeAllocation.assign(compatible, capacities) != null;
        }
        int minX = size, maxX = -1, minY = size, maxY = -1;
        for (int i = 0; i < wanted.size(); i++) if (wanted.get(i) != null) {
            minX = Math.min(minX, i % size); maxX = Math.max(maxX, i % size); minY = Math.min(minY, i / size); maxY = Math.max(maxY, i / size);
        }
        int width = maxX - minX + 1, height = maxY - minY + 1;
        for (int yOffset = 0; yOffset <= size - height; yOffset++) for (int xOffset = 0; xOffset <= size - width; xOffset++) for (int flip = 0; flip < 2; flip++) {
            boolean valid = true;
            for (int y = 0; y < size && valid; y++) for (int x = 0; x < size; x++) {
                ItemStack target = x >= xOffset && x < xOffset + width && y >= yOffset && y < yOffset + height ? wanted.get((minY + y - yOffset) * size + minX + (flip == 0 ? x - xOffset : width - 1 - (x - xOffset))) : null;
                if (!module.matches(recipe, target, grid[y * size + x])) { valid = false; break; }
            }
            if (valid) return true;
        }
        return false;
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Table table)) return;
        boolean previouslyCancelled = event.isCancelled();
        event.setCancelled(true);
        if (previouslyCancelled) return;
        if (!(event.getWhoClicked() instanceof Player player) || !player.getUniqueId().equals(table.owner)) return;
        if (event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT && event.getClick() != ClickType.SHIFT_LEFT && event.getClick() != ClickType.SHIFT_RIGHT) return;
        int raw = event.getRawSlot();
        int sourceSlot = event.getSlot();
        boolean fromPlayer = event.getClickedInventory() == player.getInventory();
        boolean right = event.isRightClick();
        // All mutations occur after native click processing. Ignore queued clicks if the view changed.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (closed || !player.isOnline() || player.getOpenInventory().getTopInventory() != table.inventory) return;
            if (!canUse(player)) { player.closeInventory(); return; }
            if (raw >= table.inventory.getSize()) {
                if (!fromPlayer || sourceSlot < 0 || sourceSlot >= player.getInventory().getSize()) return;
                ItemStack selected = player.getInventory().getItem(sourceSlot);
                if (selected == null || selected.getType().isAir()) return;
                table.selected = selected.clone(); table.selected.setAmount(1); render(player, table); return;
            }
            for (int n = 0; n < table.grid.length; n++) if (RecipeGui.GRID[n] == raw) {
                if (right) table.grid[n] = null;
                else if (table.selected != null) table.grid[n] = table.selected.clone();
                else say(player, "Select an ingredient from your inventory below first.");
                render(player, table); return;
            }
            switch (raw) {
                case 4 -> {
                    List<RecipeDefinition> choices = matching(player, table);
                    RecipeDefinition current = choose(table, choices);
                    if (choices.size() > 1) table.recipeId = choices.get((choices.indexOf(current) + (right ? choices.size() - 1 : 1)) % choices.size()).id();
                    render(player, table);
                }
                case 25 -> craft(player, table);
                case 40 -> { Arrays.fill(table.grid, null); render(player, table); }
                case RecipeGui.BACK -> player.performCommand(plugin.getName().toLowerCase(Locale.ROOT) + ":recipes");
                case RecipeGui.CLOSE -> player.closeInventory();
                default -> { }
            }
        });
    }
    private void craft(Player player, Table table) {
        RecipeDefinition recipe = choose(table, matching(player, table));
        if (recipe == null) { say(player, "This recipe is no longer available."); render(player, table); return; }
        List<ItemStack> wanted = recipe.ingredients().stream().filter(Objects::nonNull).toList();
        ItemStack[] source = player.getInventory().getStorageContents();
        ItemStack[] next = new ItemStack[source.length]; int[] capacities = new int[source.length];
        for (int i = 0; i < source.length; i++) { next[i] = source[i] == null ? null : source[i].clone(); capacities[i] = source[i] == null ? 0 : source[i].getAmount(); }
        boolean[][] compatible = new boolean[wanted.size()][source.length];
        for (int i = 0; i < wanted.size(); i++) for (int j = 0; j < source.length; j++) compatible[i][j] = module.matches(recipe, wanted.get(i), source[j]);
        int[] allocation = RecipeAllocation.assign(compatible, capacities);
        if (allocation == null) { say(player, "You do not have all the required ingredients in your inventory."); return; }
        List<ItemStack> remainders = new ArrayList<>();
        for (int slot : allocation) {
            Material remainder = next[slot].getType().getCraftingRemainingItem();
            if (remainder != null && !remainder.isAir()) remainders.add(new ItemStack(remainder));
            int amount = next[slot].getAmount() - 1;
            if (amount == 0) next[slot] = null; else next[slot].setAmount(amount);
        }
        remainders.add(recipe.result());
        for (ItemStack result : remainders) if (!insert(next, result)) { say(player, "Make room for the result and any returned containers first."); return; }
        if (recipe.levelCost() > player.getLevel()) { say(player, "You need " + recipe.levelCost() + " experience levels."); return; }
        // One main-thread commit after every check; no output is granted before consumption.
        player.getInventory().setStorageContents(next);
        if (recipe.levelCost() > 0) player.setLevel(player.getLevel() - recipe.levelCost());
        say(player, "Crafted " + recipe.title() + "."); render(player, table);
    }
    private static boolean insert(ItemStack[] inventory, ItemStack result) {
        int left = result.getAmount();
        for (ItemStack item : inventory) if (item != null && item.isSimilar(result)) {
            int added = Math.min(left, Math.max(0, item.getMaxStackSize() - item.getAmount())); item.setAmount(item.getAmount() + added); left -= added;
            if (left == 0) return true;
        }
        for (int n = 0; n < inventory.length && left > 0; n++) if (inventory[n] == null || inventory[n].getType().isAir()) {
            ItemStack stack = result.clone(); stack.setAmount(Math.min(left, stack.getMaxStackSize())); inventory[n] = stack; left -= stack.getAmount();
        }
        return left == 0;
    }
    @EventHandler(priority = EventPriority.HIGHEST) public void drag(InventoryDragEvent event) { if (event.getView().getTopInventory().getHolder() instanceof Table) event.setCancelled(true); }
    @Override public void close() { closed = true; for (Player player : Bukkit.getOnlinePlayers()) if (player.getOpenInventory().getTopInventory().getHolder() instanceof Table) player.closeInventory(); HandlerList.unregisterAll(this); }
    private static final class Table implements InventoryHolder {
        final UUID owner; final ItemStack[] grid; Inventory inventory; ItemStack selected; String recipeId;
        Table(UUID owner) { this.owner = owner; this.grid = new ItemStack[9]; }
        @Override public Inventory getInventory() { return inventory; }
    }
}
