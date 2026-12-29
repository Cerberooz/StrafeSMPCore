package cerberooz.cerberooz.strafeSMPCore.team;

import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.minimessage.tag.standard.StandardTags;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import java.util.Locale;

/** Validates team labels and stores prefix MiniMessage styling as compact legacy RGB codes. */
public final class TeamFormatting {
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.builder().character('&').hexColors().build();
    private static final MiniMessage PREFIX_MINI = MiniMessage.builder().tags(TagResolver.resolver(
        StandardTags.color(), StandardTags.gradient(), StandardTags.rainbow(), StandardTags.reset(),
        StandardTags.decorations(TextDecoration.BOLD), StandardTags.decorations(TextDecoration.ITALIC),
        StandardTags.decorations(TextDecoration.UNDERLINED), StandardTags.decorations(TextDecoration.STRIKETHROUGH)
    )).build();
    private TeamFormatting() {}

    public static String name(String input, int maximumVisibleLength) {
        return normalize(input, maximumVisibleLength, 255, false);
    }

    public static String prefix(String input, int maximumVisibleLength) {
        if (input != null && input.indexOf('<') >= 0) {
            if (input.length() > 2048) throw new IllegalArgumentException("invalid");
            // A restricted resolver leaves unknown/event tags literal; label validation rejects them.
            input = LEGACY.serialize(PREFIX_MINI.deserialize(input.trim()));
        }
        return normalize(input, maximumVisibleLength, 64, true);
    }

    public static String plain(String value) {
        if (value == null) return "";
        return PlainTextComponentSerializer.plainText().serialize(LEGACY.deserialize(value.replace('§', '&'))).trim();
    }

    public static String key(String value) {
        return plain(value).toLowerCase(Locale.ROOT);
    }

    /** Applies the team gold default only when no explicit legacy or RGB text color was supplied. */
    public static String withDefaultGold(String value) {
        String text = value == null ? "" : value;
        for (int index = 0; index + 1 < text.length(); index++) {
            char marker = text.charAt(index);
            if ((marker == '&' || marker == '\u00a7')
                && ("0123456789abcdef".indexOf(Character.toLowerCase(text.charAt(index + 1))) >= 0
                    || text.charAt(index + 1) == '#' && index + 8 <= text.length()
                        && text.substring(index + 2, index + 8).matches("[0-9a-fA-F]{6}"))) {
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
                if (prefix && code == '#') {
                    if (index + 7 > value.length() || !value.substring(index + 1, index + 7).matches("[0-9a-fA-F]{6}"))
                        throw new IllegalArgumentException("invalid");
                    encoded.append("&#").append(value.substring(index + 1, index + 7).toLowerCase(Locale.ROOT));
                    index += 6;
                    continue;
                }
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
