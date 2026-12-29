package cerberooz.cerberooz.strafeSMPCore.combatbody;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;

/** PvPManager 4.x adapter. Offline Player and CombatPlayer instances are never retained. */
final class CombatTagAccess {
    private final Plugin plugin;
    private final Object manager;
    private final Method get,
            remaining,
            tag,
            enemy,
            uuid,
            globalStatus,
            override,
            enabled,
            newbie,
            respawnProtection,
            inCombat,
            untag;
    private final Object logoutReason;

    CombatTagAccess(Plugin plugin) throws ReflectiveOperationException {
        this.plugin = plugin;
        manager = plugin.getClass().getMethod("getPlayerManager").invoke(plugin);
        Class<?> type = manager.getClass();
        get = type.getMethod("getUnchecked", Player.class);
        globalStatus = type.getMethod("getGlobalStatus");
        Class<?> combatPlayer = get.getReturnType();
        remaining = combatPlayer.getMethod("getTagTimeLeft");
        tag = combatPlayer.getMethod("tag", boolean.class, combatPlayer, long.class);
        enemy = combatPlayer.getMethod("getEnemy");
        uuid = combatPlayer.getMethod("getUUID");
        override = combatPlayer.getMethod("hasOverride");
        enabled = combatPlayer.getMethod("hasPvPEnabled");
        newbie = combatPlayer.getMethod("isNewbie");
        respawnProtection = combatPlayer.getMethod("hasRespawnProtection");
        inCombat = combatPlayer.getMethod("isInCombat");
        Method logout = null;
        Object reason = null;
        for (Method method : combatPlayer.getMethods()) {
            if (!method.getName().equals("untag") || method.getParameterCount() != 1
                    || !method.getParameterTypes()[0].isEnum()) continue;
            for (Object value : method.getParameterTypes()[0].getEnumConstants()) {
                if (((Enum<?>) value).name().equals("LOGOUT")) {
                    logout = method;
                    reason = value;
                    break;
                }
            }
            if (logout != null) break;
        }
        if (logout == null) throw new NoSuchMethodException("PvPManager untag(LOGOUT)");
        untag = logout;
        logoutReason = reason;
    }

    /** Detach only the departing owner; the body already holds the captured combat deadline. */
    boolean finishLogout(Player player) {
        if (!plugin.isEnabled()) return false;
        try {
            Object subject = get.invoke(manager, player);
            if (subject == null) return true;
            if ((boolean) inCombat.invoke(subject)) untag.invoke(subject, logoutReason);
            return true;
        } catch (ReflectiveOperationException error) {
            return false;
        }
    }

    /** A lagging tag task can leave isInCombat true after its deadline has already passed. */
    boolean finishExpiredLogout(Player player) {
        if (!plugin.isEnabled()) return false;
        try {
            Object subject = get.invoke(manager, player);
            if (subject == null || !(boolean) inCombat.invoke(subject)
                    || ((Number) remaining.invoke(subject)).longValue() > 0) return false;
            untag.invoke(subject, logoutReason);
            return true;
        } catch (ReflectiveOperationException error) {
            return false;
        }
    }

    long remaining(Player player) {
        try {
            Object subject = get.invoke(manager, player);
            return subject == null ? 0 : ((Number) remaining.invoke(subject)).longValue();
        } catch (ReflectiveOperationException error) {
            return 0;
        }
    }

    java.util.UUID enemyId(Player player) {
        try {
            Object subject = get.invoke(manager, player);
            Object opponent = subject == null ? null : enemy.invoke(subject);
            return opponent == null ? null : (java.util.UUID) uuid.invoke(opponent);
        } catch (ReflectiveOperationException error) {
            return null;
        }
    }

    long full() {
        return Math.max(
                        1,
                        Math.min(
                                600,
                                ((JavaPlugin) plugin).getConfig().getLong("Combat Tag.Time", 30)))
                * 1000;
    }

    boolean canAttack(Player attacker) {
        if (!plugin.isEnabled()) return false;
        try {
            Object subject = get.invoke(manager, attacker);
            return subject != null
                    && ((boolean) override.invoke(subject)
                            || (boolean) globalStatus.invoke(manager)
                                    && (boolean) enabled.invoke(subject)
                                    && !(boolean) newbie.invoke(subject)
                                    && !(boolean) respawnProtection.invoke(subject));
        } catch (ReflectiveOperationException error) {
            return false;
        }
    }

    void restore(Player player, Player enemy, long duration) {
        if (duration <= 0 || !plugin.isEnabled()) return;
        try {
            Object subject = get.invoke(manager, player);
            if (subject == null) return;
            Object opponent = enemy == null ? null : get.invoke(manager, enemy);
            // PvPManager 4.0.22 dereferences the enemy even when retagging a
            // returning player. Its enemy list ignores a self reference.
            tag.invoke(subject, false, opponent == null ? subject : opponent, duration);
        } catch (ReflectiveOperationException ignored) {
            // The body deadline remains authoritative while the owner is offline.
        }
    }

    boolean attackBody(Player player, java.util.UUID owner, long duration) {
        if (duration <= 0 || !plugin.isEnabled()) return false;
        try {
            Object subject = get.invoke(manager, player);
            if (subject == null) return false;
            // PvPManager may still hold the real last opponent after their session is
            // removed. Reuse it only if it belongs to this body's owner; never cache it.
            Object opponent = enemy.invoke(subject);
            if (opponent != null && !owner.equals(uuid.invoke(opponent))) opponent = null;
            // 4.0.22 requires a non-null opponent. Its addEnemy ignores self references,
            // allowing new attackers to be tagged without retaining an offline Player.
            tag.invoke(subject, true, opponent == null ? subject : opponent, duration);
            return true;
        } catch (ReflectiveOperationException error) {
            return false;
        }
    }
}
