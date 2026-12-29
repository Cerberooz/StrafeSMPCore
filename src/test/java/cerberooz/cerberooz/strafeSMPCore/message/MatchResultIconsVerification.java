package cerberooz.cerberooz.strafeSMPCore.message;

import java.util.List;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.*;
import net.kyori.adventure.text.format.*;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

public final class MatchResultIconsVerification {
    private static int checks;

    public static void main(String[] args) {
        var plain = PlainTextComponentSerializer.plainText();
        for (String old : List.of("🏆", "🏆\uFE0E", "🏆\uFE0F", "💀", "☠", "☠\uFE0E", "☠\uFE0F")) {
            boolean winner = old.startsWith("🏆");
            String symbol = winner ? "🏆" : "☠";
            Component line = Component.text(old + " Player [1000]", NamedTextColor.GREEN).decorate(TextDecoration.BOLD);
            Component rendered = MatchResultIcons.render(line);
            check(plain.serialize(rendered).equals(symbol + " Player [1000]"), "Standard Unicode symbol retained, selectors removed, name and score unchanged");
            int icons = 0;
            for (Component node : rendered.iterable(ComponentIteratorType.DEPTH_FIRST)) {
                if (!(node instanceof TextComponent text)) continue;
                if (text.content().equals(symbol)) {
                    icons++;
                    check(Key.key(winner ? "minecraft:include/unifont" : "minecraft:include/default").equals(text.font()), "Built-in Minecraft font, no custom font");
                    check(text.decoration(TextDecoration.BOLD) == TextDecoration.State.FALSE, "Icon explicitly not bold");
                    check(text.decoration(TextDecoration.ITALIC) == TextDecoration.State.FALSE, "Icon explicitly not italic");
                } else if (text.content().contains("Player")) {
                    check(text.font() == null, "Player text keeps its font");
                }
            }
            check(icons == 1, "Exactly one icon replaced");
            check(rendered.color().equals(NamedTextColor.GREEN), "Chat color retained");
            check(MatchResultIcons.render(rendered).equals(rendered), "Rendering twice is stable");
        }
        Component other = Component.text("Draw: Player [1000]");
        check(MatchResultIcons.render(other).equals(other), "Messages without icons remain unchanged");
        System.out.println("Match result icons verified: " + checks + " checks");
    }

    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
