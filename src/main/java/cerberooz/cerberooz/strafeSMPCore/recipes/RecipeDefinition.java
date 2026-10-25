package cerberooz.cerberooz.strafeSMPCore.recipes;

import org.bukkit.inventory.ItemStack;
import java.util.*;

/** Immutable recipe snapshot. Inventory objects never escape the snapshot without cloning. */
public record RecipeDefinition(String id, String title, String category, Type type,
        List<ItemStack> ingredients, ItemStack result, boolean enabled, MatchMode matchMode,
        String permission, Set<String> worlds, int cookingTicks, float experience, int levelCost) {
    public enum Type { SHAPED, SHAPELESS, FURNACE, BLAST_FURNACE, SMOKER, CAMPFIRE, STONECUTTER, SMITHING, ANVIL, GRINDSTONE, BREWING, CAULDRON,
        ADVANCED_SHAPED, ADVANCED_SHAPELESS }
    public boolean specialTable() { return type == Type.ADVANCED_SHAPED || type == Type.ADVANCED_SHAPELESS; }
    public boolean shaped() { return type == Type.SHAPED || type == Type.ADVANCED_SHAPED; }
    public static boolean supportsTicks(Type type) { return switch(type) { case FURNACE, BLAST_FURNACE, SMOKER, CAMPFIRE, BREWING -> true; default -> false; }; }
    public static boolean supportsExperience(Type type) { return switch(type) { case FURNACE, BLAST_FURNACE, SMOKER, CAMPFIRE -> true; default -> false; }; }
    public static boolean supportsLevelCost(Type type) { return switch(type) { case FURNACE, BLAST_FURNACE, SMOKER, CAMPFIRE, BREWING, STONECUTTER -> false; default -> true; }; }
    public enum MatchMode { MATERIAL, EXACT, CUSTOM_ID }
    public RecipeDefinition {
        Objects.requireNonNull(id); Objects.requireNonNull(type); Objects.requireNonNull(matchMode);
        title = title == null || title.isBlank() ? id : title;
        category = category == null || category.isBlank() ? "General" : category;
        permission = permission == null ? "" : permission.trim();
        worlds = worlds == null ? Set.of() : Set.copyOf(worlds);
        ingredients = Collections.unmodifiableList(cloneItems(Objects.requireNonNull(ingredients)));
        result = result == null ? null : result.clone();
    }
    @Override public List<ItemStack> ingredients() { return cloneItems(ingredients); }
    @Override public ItemStack result() { return result == null ? null : result.clone(); }
    public org.bukkit.Material resultMaterial() { return result == null ? org.bukkit.Material.AIR : result.getType(); }
    private static List<ItemStack> cloneItems(List<ItemStack> items) {
        List<ItemStack> copy = new ArrayList<>(items.size());
        for (ItemStack item : items) copy.add(item == null || item.getType().isAir() ? null : item.clone());
        return copy;
    }
    public void validate() {
        if (!id.matches("[a-z0-9][a-z0-9_/-]{0,63}")) throw new IllegalArgumentException("ID must contain lowercase letters, numbers, _, / or - (maximum 64).");
        if (title.length() > 80 || category.length() > 40 || permission.length() > 128 || worlds.size() > 100)
            throw new IllegalArgumentException("Recipe text or world list is too long.");
        if (result == null || result.getType().isAir() || result.getAmount() < 1 || result.getAmount() > result.getMaxStackSize())
            throw new IllegalArgumentException("Choose a valid result stack.");
        int slots = switch(type) { case SHAPED, ADVANCED_SHAPED -> 9; case SHAPELESS, ADVANCED_SHAPELESS -> -1; case SMITHING -> 3; case ANVIL, GRINDSTONE, BREWING -> 2; default -> 1; };
        if ((slots >= 0 && ingredients.size() != slots) || (slots < 0 && (ingredients.isEmpty() || ingredients.size() > 9)))
            throw new IllegalArgumentException("Incorrect ingredient slots for " + type + ".");
        if (ingredients.stream().noneMatch(Objects::nonNull)) throw new IllegalArgumentException("Choose at least one ingredient.");
        if (!shaped() && ingredients.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("All ingredient slots are required.");
        for (ItemStack item : ingredients) if (item != null && item.getAmount() != 1)
            throw new IllegalArgumentException("Each ingredient slot must contain exactly one item.");
        if (cookingTicks < 1 || cookingTicks > 72000 || !Float.isFinite(experience) || experience < 0 || experience > 10000 || levelCost < 0 || levelCost > 1000)
            throw new IllegalArgumentException("Invalid cooking time, experience or level cost.");
        if (!permission.isEmpty() && switch(type) { case FURNACE, BLAST_FURNACE, SMOKER, CAMPFIRE, BREWING -> true; default -> false; })
            throw new IllegalArgumentException("Automated cooking and brewing recipes cannot have player permissions.");
        if (type == Type.BREWING && result.getAmount() != 1) throw new IllegalArgumentException("Brewing results must contain one item.");
        if (experience != 0 && !supportsExperience(type)) throw new IllegalArgumentException("Cooking experience applies only to cooking recipes.");
        if(levelCost>0&&switch(type){case FURNACE,BLAST_FURNACE,SMOKER,CAMPFIRE,BREWING,STONECUTTER->true;default->false;})
            throw new IllegalArgumentException("Level costs are supported by crafting tables, smithing, anvil, grindstone and cauldron recipes.");
    }
}
