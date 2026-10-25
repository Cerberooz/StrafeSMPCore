package cerberooz.cerberooz.strafeSMPCore.team;

import org.bukkit.ChatColor;

import java.util.Locale;

/** Validates legacy Minecraft formatting without counting formatting codes as visible characters. */
public final class TeamFormatting {
    private TeamFormatting() {}

    public static String name(String input, int maximumVisibleLength) {
        return normalize(input, maximumVisibleLength, 255, false);
    }

    public static String prefix(String input, int maximumVisibleLength) {
        return normalize(input, maximumVisibleLength, 64, true);
    }

    public static String plain(String value) {
        if (value == null) return "";
        String translated = ChatColor.translateAlternateColorCodes('&', value);
        return ChatColor.stripColor(translated).trim();
    }

    public static String key(String value) {
        return plain(value).toLowerCase(Locale.ROOT);
    }

    /** Applies the team gold default only when no explicit legacy text color was supplied. */
    public static String withDefaultGold(String value) {
        String text = value == null ? "" : value;
        for (int index = 0; index + 1 < text.length(); index++) {
            char marker = text.charAt(index);
            if ((marker == '&' || marker == '\u00a7')
                && "0123456789abcdef".indexOf(Character.toLowerCase(text.charAt(index + 1))) >= 0) {
                return text;
            }
        }
        return "&6" + text;
    }

    private static String normalize(String input, int maximumVisibleLength, int maximumStoredLength, boolean prefix) {
        if (input == null) throw new IllegalArgumentException("invalid");
        String value = input.trim();
        StringBuilder encoded = new StringBuilder(value.length());
        StringBuilder visible = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '&' || character == '§') {
                if (++index >= value.length()) throw new IllegalArgumentException("invalid");
                char code = Character.toLowerCase(value.charAt(index));
                // Obfuscated text (&k) is deliberately excluded from player-controlled labels.
                if ("0123456789abcdeflmnor".indexOf(code) < 0) throw new IllegalArgumentException("invalid");
                encoded.append('&').append(code);
                continue;
            }
            boolean allowed = character >= 'A' && character <= 'Z'
                || character >= 'a' && character <= 'z'
                || character >= '0' && character <= '9'
                || !prefix && (character == '_' || character == '-');
            if (!allowed) throw new IllegalArgumentException("invalid");
            visible.append(character);
            encoded.append(character);
        }
        if (visible.length() == 0 || !visible.toString().equals(visible.toString().trim())
            || visible.length() > Math.max(1, maximumVisibleLength) || encoded.length() > maximumStoredLength) {
            throw new IllegalArgumentException("invalid");
        }
        if (!prefix && visible.chars().noneMatch(character -> Character.isLetterOrDigit(character))) {
            throw new IllegalArgumentException("invalid");
        }
        return withDefaultGold(encoded.toString());
    }
}
