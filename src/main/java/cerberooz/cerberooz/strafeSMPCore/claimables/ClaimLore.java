package cerberooz.cerberooz.strafeSMPCore.claimables;

import java.util.List;

/** The previous stock lore can be upgraded without replacing server-specific descriptions. */
final class ClaimLore {
    private static final String OLD_REDEEM = "<gray>Right Click To Redeem!";
    private static final List<String> OLD_CASH = List.of(OLD_REDEEM);
    private static final List<String> OLD_KIT = List.of(OLD_REDEEM, "<red>! Inventory Must Have Space");
    private static final List<String> OLD_RANK = List.of(OLD_REDEEM,
        "<aqua>! If you already have the rank, a kit voucher will be given instead");
    private static final List<String> CASH = List.of("<dark_gray>CASH NOTE", "",
        "<gray>Redeem for <green>${amount}<gray>.", "", "<green>Right-click to redeem.");
    private static final List<String> KIT = List.of("<dark_gray>KIT VOUCHER", "",
        "<gray>Claim the items in this kit.", "", "<red>Right-click to redeem.",
        "<gray>Requires free inventory space.");
    private static final List<String> RANK = List.of("<dark_gray>RANK VOUCHER", "",
        "<gray>Unlock this rank for <aqua>{duration}<gray>.", "", "<aqua>Right-click to redeem.",
        "<gray>Permanent holders get a kit voucher.");

    private ClaimLore() {}

    static List<String> legacy(ClaimToken.Kind kind) {
        return switch (kind) {
            case CASH -> OLD_CASH;
            case KIT -> OLD_KIT;
            case RANK -> OLD_RANK;
        };
    }

    static List<String> current(ClaimToken.Kind kind) {
        return switch (kind) {
            case CASH -> CASH;
            case KIT -> KIT;
            case RANK -> RANK;
        };
    }
}
