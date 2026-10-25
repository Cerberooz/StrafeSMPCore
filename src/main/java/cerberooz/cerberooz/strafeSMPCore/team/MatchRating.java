package cerberooz.cerberooz.strafeSMPCore.team;

/** Immutable server-thread inputs; calculation is safe on the database worker. */
public record MatchRating(boolean enabled, boolean winnerIsA, int pointsA, int pointsB,
                          double k, double minimumMultiplier, long repeatSince) {
    public Points calculate(int repeats) {
        if (!enabled) return new Points(0, 0);
        int winnerPoints = winnerIsA ? pointsA : pointsB;
        int loserPoints = winnerIsA ? pointsB : pointsA;
        double expectedWinner = 1.0 / (1.0 + Math.pow(10.0, ((double) loserPoints - winnerPoints) / 400.0));
        double minimum = Math.max(0.0, Math.min(1.0, minimumMultiplier));
        double multiplier = Math.max(minimum, 1.0 / (1.0 + Math.max(0, repeats) * 0.5));
        int gain = Math.max(1, (int) Math.round(Math.max(1, k) * (1.0 - expectedWinner) * multiplier));
        return winnerIsA ? new Points(gain, -Math.min(pointsB, gain)) : new Points(-Math.min(pointsA, gain), gain);
    }

    public record Points(int sideA, int sideB) {}
}
