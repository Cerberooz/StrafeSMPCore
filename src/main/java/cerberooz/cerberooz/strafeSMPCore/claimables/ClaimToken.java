package cerberooz.cerberooz.strafeSMPCore.claimables;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

record ClaimToken(UUID serial, Kind kind, String id, long value) {
    enum Kind {
        CASH,
        KIT,
        RANK
    }

    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_+\\-]{0,47}");
    private static final Pattern MONEY =
            Pattern.compile("([0-9]+(?:\\.[0-9]{1,2})?)([kmb]?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TIME =
            Pattern.compile("([0-9]+)([wdhms])", Pattern.CASE_INSENSITIVE);

    ClaimToken {
        if (serial == null
                || kind == null
                || id == null
                || !ID.matcher(id).matches()
                || kind == Kind.KIT && value != 0
                || kind != Kind.KIT && value <= 0)
            throw new IllegalArgumentException("Invalid claimable data");
    }

    String payload() {
        return "1|" + serial + "|" + kind + "|" + id + "|" + value;
    }

    static ClaimToken parse(String text) {
        if (text == null || text.length() > 160)
            throw new IllegalArgumentException("Invalid claimable data");
        String[] parts = text.split("\\|", -1);
        if (parts.length != 5 || !parts[0].equals("1"))
            throw new IllegalArgumentException("Unknown claimable format");
        return new ClaimToken(
                UUID.fromString(parts[1]),
                Kind.valueOf(parts[2]),
                parts[3],
                Long.parseLong(parts[4]));
    }

    static long cents(String text) {
        var match = MONEY.matcher(text);
        if (!match.matches() || text.length() > 32)
            throw new IllegalArgumentException("Enter a valid amount.");
        BigDecimal value = new BigDecimal(match.group(1));
        int exponent =
                switch (match.group(2).toLowerCase(Locale.ROOT)) {
                    case "k" -> 3;
                    case "m" -> 6;
                    case "b" -> 9;
                    default -> 0;
                };
        long cents = value.movePointRight(exponent + 2).longValueExact();
        if (cents <= 0) throw new IllegalArgumentException("Enter a positive amount.");
        return cents;
    }

    static long seconds(String text) {
        if (text.length() > 48)
            throw new IllegalArgumentException("Use a duration such as 7d or 12h.");
        var match = TIME.matcher(text);
        long total = 0;
        int end = 0;
        while (match.find()) {
            if (match.start() != end)
                throw new IllegalArgumentException("Use a duration such as 7d or 12h.");
            long unit =
                    switch (match.group(2).toLowerCase(Locale.ROOT)) {
                        case "w" -> 604800;
                        case "d" -> 86400;
                        case "h" -> 3600;
                        case "m" -> 60;
                        default -> 1;
                    };
            total = Math.addExact(total, Math.multiplyExact(Long.parseLong(match.group(1)), unit));
            end = match.end();
        }
        if (end != text.length() || total <= 0)
            throw new IllegalArgumentException("Use a duration such as 7d or 12h.");
        return total;
    }

    static String money(long cents) {
        return BigDecimal.valueOf(cents, 2).stripTrailingZeros().toPlainString();
    }

    static String shortMoney(long cents) {
        String[] units = {"b", "m", "k"};
        long[] divisors = {100000000000L, 100000000L, 100000L};
        for (int index = 0; index < units.length; index++) {
            if (cents < divisors[index]) continue;
            BigDecimal amount =
                    BigDecimal.valueOf(cents).divide(BigDecimal.valueOf(divisors[index]));
            if (amount.stripTrailingZeros().scale() <= 2)
                return amount.stripTrailingZeros().toPlainString() + units[index];
        }
        return money(cents);
    }

    static String duration(long seconds) {
        StringBuilder result = new StringBuilder();
        long[] units = {86400, 3600, 60, 1};
        String[] labels = {"d", "h", "m", "s"};
        for (int index = 0; index < units.length; index++) {
            long amount = seconds / units[index];
            if (amount > 0) result.append(amount).append(labels[index]);
            seconds %= units[index];
        }
        return result.toString();
    }
}
