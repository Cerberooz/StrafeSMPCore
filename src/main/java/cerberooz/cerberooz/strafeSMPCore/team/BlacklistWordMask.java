package cerberooz.cerberooz.strafeSMPCore.team;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Immutable chat rules with whole-word matching and source offsets for masking. */
public final class BlacklistWordMask {
    private static final String WORD_CHARACTERS = "\\p{L}\\p{N}\\p{M}";
    private static final String GAP = "[^" + WORD_CHARACTERS + "]*+";

    private record IndexedText(String text, int[] starts, int[] ends) {}

    private final List<Pattern> rules;

    public BlacklistWordMask(List<String> entries) {
        var terms = new LinkedHashSet<String>();
        for (String entry : entries) {
            if (entry == null || entry.isBlank()) continue;
            String value = entry.trim();
            if (value.startsWith("=")) value = value.substring(1);
            String term =
                    TeamBlacklist.compact(TeamBlacklist.substitute(value.toLowerCase(Locale.ROOT)));
            if (term.isEmpty()) continue;
            terms.add(term);
            // Keep this plural covered on servers whose blacklist already contains the singular.
            if (term.equals("nigger")) terms.add("niggers");
        }
        List<Pattern> compiled = new ArrayList<>(terms.size());
        for (String term : terms) {
            StringBuilder pattern = new StringBuilder("(?<![" + WORD_CHARACTERS + "])");
            for (int index = 0; index < term.length();) {
                if (index > 0) pattern.append(GAP);
                char letter = term.charAt(index);
                int end = index + 1;
                while (end < term.length() && term.charAt(end) == letter) end++;
                int additional = end - index - 1;
                pattern.append(letter);
                if (additional == 0) {
                    pattern.append("++");
                } else {
                    pattern.append("(?:").append(GAP).append(letter).append("){").append(additional);
                    if (end < term.length()) pattern.append(",}+");
                    else pattern.append("}").append(letter).append("*+");
                }
                index = end;
            }
            compiled.add(Pattern.compile(pattern.append("(?![").append(WORD_CHARACTERS).append("])").toString()));
        }
        rules = List.copyOf(compiled);
    }

    public String mask(String input) {
        if (input == null || input.isEmpty() || rules.isEmpty()) return input;
        IndexedText visible = visible(input);
        boolean[] hidden = null;
        for (Pattern rule : rules) {
            var matcher = rule.matcher(visible.text());
            while (matcher.find()) {
                if (hidden == null) hidden = new boolean[input.length()];
                java.util.Arrays.fill(hidden, visible.starts()[matcher.start()], visible.ends()[matcher.end() - 1], true);
            }
        }
        if (hidden == null) return input;
        StringBuilder result = new StringBuilder(input);
        for (int index = 0; index < hidden.length; index++)
            if (hidden[index]) result.setCharAt(index, '*');
        return result.toString();
    }

    private static IndexedText visible(String input) {
        StringBuilder text = new StringBuilder(input.length());
        int[] starts = new int[input.length() * 3], ends = new int[input.length() * 3];
        for (int offset = 0; offset < input.length(); offset++) {
            char letter = input.charAt(offset);
            if ((letter == '&' || letter == '\u00a7')
                    && offset + 1 < input.length()
                    && "0123456789abcdefklmnorx"
                                    .indexOf(Character.toLowerCase(input.charAt(offset + 1)))
                            >= 0) {
                offset++;
                continue;
            }
            String lower = String.valueOf(letter).toLowerCase(Locale.ROOT);
            for (int index = 0; index < lower.length(); index++) {
                starts[text.length()] = offset;
                ends[text.length()] = offset + 1;
                text.append(lower.charAt(index));
            }
        }
        return new IndexedText(TeamBlacklist.substitute(text.toString()), starts, ends);
    }
}
