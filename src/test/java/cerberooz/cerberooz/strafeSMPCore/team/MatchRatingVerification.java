package cerberooz.cerberooz.strafeSMPCore.team;

/** Exercises the same immutable rating calculation used inside result transactions. */
public final class MatchRatingVerification {
    public static void main(String[] args) {
        expect(new MatchRating(false, true, 100, 100, 32, .15, 0).calculate(0), 0, 0);
        expect(rating(true, 100, 100).calculate(0), 16, -16);
        expect(rating(false, 100, 100).calculate(0), -16, 16);
        expect(rating(true, 100, 0).calculate(0), 12, 0);
        expect(rating(true, 100, 100).calculate(2), 8, -8);
        expect(rating(true, 100, 100).calculate(Integer.MAX_VALUE), 2, -2);
        expect(rating(true, 100, 100).calculate(-1), 16, -16);
        expect(rating(true, Integer.MAX_VALUE, 0).calculate(0), 1, 0);
        expect(rating(false, Integer.MAX_VALUE, 0).calculate(0), -32, 32);
        int checked = 9;
        int[] balances = {0, 1, 5, 16, 100, 400, 1000, Integer.MAX_VALUE};
        for (int a : balances) for (int b : balances) {
            int previousGain = Integer.MAX_VALUE;
            for (int repeats = 0; repeats <= 100; repeats++) {
                var result = rating(true, a, b).calculate(repeats);
                var reversed = rating(false, b, a).calculate(repeats);
                if (result.sideA() != reversed.sideB() || result.sideB() != reversed.sideA())
                    throw new AssertionError("Swapping sides changed the rating");
                if (result.sideA() < 1 || result.sideA() > 32 || result.sideA() > previousGain
                    || result.sideB() > 0 || (long) b + result.sideB() < 0
                    || -result.sideB() > result.sideA()) throw new AssertionError("Invalid rating bounds");
                previousGain = result.sideA();
                checked++;
            }
        }
        System.out.println("Match rating verification passed: " + checked + " cases");
    }

    private static MatchRating rating(boolean winnerIsA, int a, int b) {
        return new MatchRating(true, winnerIsA, a, b, 32, .15, 0);
    }

    private static void expect(MatchRating.Points actual, int a, int b) {
        if (actual.sideA() != a || actual.sideB() != b)
            throw new AssertionError("Expected " + a + "/" + b + ", got " + actual);
    }
}
