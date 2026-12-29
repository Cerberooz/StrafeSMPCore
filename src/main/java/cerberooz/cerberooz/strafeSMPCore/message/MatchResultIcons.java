package cerberooz.cerberooz.strafeSMPCore.message;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;

/** Standard Unicode symbols drawn with Minecraft's existing text fonts. */
public final class MatchResultIcons {
    private MatchResultIcons() {}

    public static Component render(Component line) {
        return line.replaceText(replacement -> replacement.match("(?:🏆|💀|☠)[\uFE0E\uFE0F]?")
            .replacement((match, icon) -> {
                boolean winner = match.group().startsWith("🏆");
                return icon.content(winner ? "🏆" : "☠")
                    .font(Key.key(winner ? "minecraft:include/unifont" : "minecraft:include/default"))
                    .decoration(TextDecoration.BOLD, false).decoration(TextDecoration.ITALIC, false);
            }));
    }
}
