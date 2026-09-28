package cerberooz.cerberooz.strafeSMPCore.team;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Matches configurable terms against visible team text, including common spacing and number substitutions. */
public final class TeamBlacklist {
    private TeamBlacklist() {}

    public static boolean blocks(String formattedText, List<String> entries) {
        String visible = substitute(TeamFormatting.plain(formattedText).toLowerCase(Locale.ROOT));
        String compact = compact(visible);
        String shortened = shortenRuns(compact);
        String doubled = shortenLongRuns(compact);
        for (String entry : entries) {
            if (entry == null || entry.isBlank()) continue;
            String rule = entry.trim();
            boolean wholeWord = rule.startsWith("=");
            if (wholeWord) rule = rule.substring(1);
            String term = compact(substitute(rule.toLowerCase(Locale.ROOT)));
            if (term.isEmpty()) continue;
            if (wholeWord) {
                String[] letters = term.split("");
                for (int index = 0; index < letters.length; index++) letters[index] += "+";
                String separatedLetters = String.join("[^a-z0-9]*", letters);
                if (Pattern.compile("(?<![a-z0-9])" + separatedLetters + "(?![a-z0-9])").matcher(visible).find()) return true;
            } else {
                boolean repeatedLetterInTerm = Pattern.compile("([a-z0-9])\\1").matcher(term).find();
                if (compact.contains(term) || repeatedLetterInTerm && doubled.contains(term)
                    || !repeatedLetterInTerm && shortened.contains(term)) return true;
            }
        }
        return false;
    }

    private static String substitute(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            result.append(switch (value.charAt(index)) {
                case '0' -> 'o';
                case '1' -> 'i';
                case '2' -> 'z';
                case '3' -> 'e';
                case '4' -> 'a';
                case '5' -> 's';
                case '6', '9' -> 'g';
                case '7' -> 't';
                case '8' -> 'b';
                default -> value.charAt(index);
            });
        }
        return result.toString();
    }

    private static String compact(String value) {
        return value.replaceAll("[^a-z0-9]", "");
    }

    private static String shortenRuns(String value) {
        return value.replaceAll("([a-z0-9])\\1+", "$1");
    }

    private static String shortenLongRuns(String value) {
        return value.replaceAll("([a-z0-9])\\1{2,}", "$1$1");
    }
}
