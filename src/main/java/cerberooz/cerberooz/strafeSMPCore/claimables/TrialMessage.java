package cerberooz.cerberooz.strafeSMPCore.claimables;

import java.time.Instant;
import java.time.Duration;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

final class TrialMessage {
    static final String DEFAULT = "<rank> <accent><trial_type></accent> <white>redeemed!</white>"
            + "<newline><gray>Expires:</gray> <accent><expiry_change></accent>";
    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private TrialMessage() {}

    static Component converted(ClaimSettings.Rank rank, Component voucher) {
        return Component.empty().append(MINI.deserialize(rank.rankName()))
                .append(Component.text(" Rank Trial has been converted to ", net.kyori.adventure.text.format.NamedTextColor.WHITE))
                .append(voucher);
    }

    static Component render(ClaimSettings.Rank rank, RankClaims.Grant grant) {
        return render(rank, grant, Instant.now());
    }

    static Component render(ClaimSettings.Rank rank, RankClaims.Grant grant, Instant now) {
        if (rank.redeemMessage().isBlank()) return null;
        Component name = MINI.deserialize(rank.rankName());
        String trialType = rank.grantType() == ClaimSettings.GrantType.PERMISSION ? "Trial" : "Rank Trial";
        String previous = format(grant.previousExpiry(), now, "None");
        String expiry = format(grant.expiry(), now, "Unavailable");
        String change = grant.previousExpiry() == null ? expiry : previous + " \u2192 " + expiry;
        TagResolver placeholders = TagResolver.resolver(
                Placeholder.component("rank", name),
                Placeholder.unparsed("trial_type", trialType),
                Placeholder.unparsed("previous_expiry", previous),
                Placeholder.unparsed("expiry", expiry),
                Placeholder.unparsed("expiry_change", change),
                TagResolver.resolver("accent", Tag.styling(accent(rank.id()))));
        try {
            return MINI.deserialize(rank.redeemMessage(), placeholders);
        } catch (IllegalArgumentException invalidTemplate) {
            return MINI.deserialize(DEFAULT, placeholders);
        }
    }

    static String format(Instant instant, Instant now, String fallback) {
        if (instant == null) return fallback;
        if (!instant.isAfter(now)) return "0s";
        Duration remaining = Duration.between(now, instant);
        // Round partial seconds up so an immediate one-week grant still displays 1w.
        long seconds = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        long[] units = {604800, 86400, 3600, 60, 1};
        String[] singular = {"w", "d", "hr", "min", "s"};
        String[] plural = {"w", "d", "hrs", "mins", "s"};
        StringBuilder result = new StringBuilder();
        int parts = 0;
        for (int i = 0; i < units.length && parts < 3; i++) {
            long value = seconds / units[i];
            seconds %= units[i];
            if (value == 0) continue;
            if (parts++ > 0) result.append(' ');
            result.append(value).append(value == 1 ? singular[i] : plural[i]);
        }
        return result.toString();
    }

    private static TextColor accent(String id) {
        return TextColor.color(switch (id) {
            case "stride" -> 0x57DC58;
            case "strafe" -> 0x00CCF5;
            case "strafeplus" -> 0xFFBC30;
            case "supreme" -> 0xF34460;
            default -> 0x55FFFF;
        });
    }
}
