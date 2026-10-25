package cerberooz.cerberooz.strafeSMPCore.recipes;

import java.util.Arrays;

/** Bounded bipartite matching with stack capacities; independent of Bukkit for verification. */
public final class RecipeAllocation {
    private RecipeAllocation() {}

    /** Maps each required ingredient to a source slot, or returns null if any is unavailable. */
    public static int[] assign(boolean[][] compatible, int[] capacities) {
        int count = compatible.length;
        if (count > 36 || capacities.length > 36) throw new IllegalArgumentException("Recipe allocation exceeds inventory bounds");
        int total = 0;
        for (int capacity : capacities) total += Math.min(count, Math.max(0, capacity));
        if (total < count) return null;
        int[] slots = new int[total];
        int at = 0;
        for (int slot = 0; slot < capacities.length; slot++) {
            for (int n = 0; n < Math.min(count, Math.max(0, capacities[slot])); n++) slots[at++] = slot;
        }
        int[] owners = new int[total]; Arrays.fill(owners, -1);
        for (int ingredient = 0; ingredient < count; ingredient++) {
            if (compatible[ingredient].length != capacities.length) throw new IllegalArgumentException("Invalid allocation matrix");
            if (!augment(ingredient, compatible, slots, owners, new boolean[total])) return null;
        }
        int[] result = new int[count];
        for (int unit = 0; unit < owners.length; unit++) if (owners[unit] >= 0) result[owners[unit]] = slots[unit];
        return result;
    }

    private static boolean augment(int ingredient, boolean[][] compatible, int[] slots, int[] owners, boolean[] visited) {
        for (int unit = 0; unit < owners.length; unit++) {
            if (visited[unit] || !compatible[ingredient][slots[unit]]) continue;
            visited[unit] = true;
            if (owners[unit] < 0 || augment(owners[unit], compatible, slots, owners, visited)) {
                owners[unit] = ingredient;
                return true;
            }
        }
        return false;
    }
}
