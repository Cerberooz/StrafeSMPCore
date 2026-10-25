package cerberooz.cerberooz.strafeSMPCore.recipes;

import java.util.Arrays;
import java.util.Random;

/** Exhaustive small graphs plus capacity and adversarial shapeless regression checks. */
public final class RecipeAllocationVerification {
    private static int checks;
    public static void main(String[] args) {
        for (int bits = 0; bits < 512; bits++) for (int capacities = 0; capacities < 27; capacities++) {
            boolean[][] matrix = new boolean[3][3];
            for (int i = 0; i < 9; i++) matrix[i / 3][i % 3] = (bits & 1 << i) != 0;
            int[] count = {capacities % 3, capacities / 3 % 3, capacities / 9};
            int[] assignment = RecipeAllocation.assign(matrix, count);
            check((assignment != null) == brute(matrix, count.clone(), 0), "Matching disagrees with exhaustive oracle");
            if (assignment != null) validate(matrix, count, assignment);
        }
        boolean[][] mismatch = new boolean[9][9];
        for (boolean[] row : mismatch) Arrays.fill(row, 0, 8, true);
        int[] ones = new int[9]; Arrays.fill(ones, 1);
        long started = System.nanoTime();
        for (int i = 0; i < 1000; i++) check(RecipeAllocation.assign(mismatch, ones) == null, "Tagged ninth item must reject");
        System.out.println("Adversarial shapeless case, 1000 checks: " + (System.nanoTime() - started) / 1_000_000 + " ms");
        Random random = new Random(12345);
        for (int n = 0; n < 200; n++) {
            boolean[][] matrix = new boolean[36][36]; int[] count = new int[36];
            for (int i = 0; i < 36; i++) { count[i] = random.nextInt(65); for (int j = 0; j < 36; j++) matrix[i][j] = random.nextBoolean(); }
            int[] assignment = RecipeAllocation.assign(matrix, count);
            if (assignment != null) validate(matrix, count, assignment);
        }
        check(RecipeAllocation.assign(new boolean[][] {{true}, {true}}, new int[] {1}) == null, "One source item cannot supply two ingredients");
        validate(new boolean[][] {{true}, {true}}, new int[] {2}, RecipeAllocation.assign(new boolean[][] {{true}, {true}}, new int[] {2}));
        System.out.println("RecipeAllocation verification passed: " + checks + " checks");
    }
    private static boolean brute(boolean[][] matrix, int[] count, int ingredient) {
        if (ingredient == matrix.length) return true;
        for (int source = 0; source < count.length; source++) if (count[source] > 0 && matrix[ingredient][source]) {
            count[source]--; boolean result = brute(matrix, count, ingredient + 1); count[source]++;
            if (result) return true;
        }
        return false;
    }
    private static void validate(boolean[][] matrix, int[] count, int[] assignment) {
        check(assignment.length == matrix.length, "Every ingredient assigned exactly once");
        int[] used = new int[count.length];
        for (int n = 0; n < assignment.length; n++) { check(matrix[n][assignment[n]], "Assigned item must match"); used[assignment[n]]++; }
        for (int n = 0; n < count.length; n++) check(used[n] <= count[n], "Cannot consume beyond a source stack");
    }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); checks++; }
}
