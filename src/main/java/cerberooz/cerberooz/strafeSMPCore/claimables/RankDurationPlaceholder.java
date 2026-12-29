package cerberooz.cerberooz.strafeSMPCore.claimables;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import java.time.Duration;
import java.time.Instant;
import net.luckperms.api.LuckPermsProvider;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

/** Reads loaded LuckPerms users so menu rendering never waits for storage. */
public final class RankDurationPlaceholder {
    private RankDurationPlaceholder() {}

    public static String resolve(OfflinePlayer player, String group) {
        return resolve(player, group, false);
    }

    public static String resolvePermission(OfflinePlayer player, String permission) {
        return resolve(player, permission, true);
    }

    private static String resolve(OfflinePlayer player, String target, boolean permission) {
        if (player == null || target.isBlank()) return Messages.color("&7Unavailable");
        var plugin = Bukkit.getPluginManager().getPlugin("LuckPerms");
        if (plugin == null || !plugin.isEnabled()) return Messages.color("&7Unavailable");
        try {
            return Access.resolve(player, target, permission);
        } catch (IllegalStateException | LinkageError unavailable) {
            return Messages.color("&7Unavailable");
        }
    }

    private static final class Access {
        static String resolve(OfflinePlayer player, String target, boolean permission) {
            var user = LuckPermsProvider.get().getUserManager().getUser(player.getUniqueId());
            if (user == null) return Messages.color("&7Unavailable");
            Instant now = Instant.now();
            var options = user.getQueryOptions();
            Instant expiry = permission
                    ? RankClaims.permissionExpiry(user, target, options, now, true)
                    : RankClaims.groupExpiry(user, target, options.context(), now, true);
            return render(expiry, now);
        }
    }

    static String render(Instant expiry, Instant now) {
        if (Instant.MAX.equals(expiry)) return Messages.color("&a✔ Owned");
        if (expiry == null || !expiry.isAfter(now)) return Messages.color("&7Not Owned");
        Duration remaining = Duration.between(now, expiry);
        String color;
        if (remaining.compareTo(Duration.ofDays(2)) <= 0) color = "&c";
        else if (remaining.compareTo(Duration.ofDays(3)) <= 0) color = "&6";
        else if (remaining.compareTo(Duration.ofDays(5)) <= 0) color = "&e";
        else color = "&a";
        return Messages.color(color + TrialMessage.format(expiry, now, "0s"));
    }
}
