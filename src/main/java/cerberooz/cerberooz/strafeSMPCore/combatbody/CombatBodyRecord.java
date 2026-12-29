package cerberooz.cerberooz.strafeSMPCore.combatbody;

import java.util.*;

/**
 * Serialized values only. Bukkit entities, inventories and profiles never reach the storage worker.
 */
final class CombatBodyRecord {
    UUID player, generation, world, match, enemy;
    String name, phase = "ACTIVE", originalFingerprint, originalItems, items, gear, texture, signature;
    double x, y, z, health, maxHealth, absorption;
    float yaw, pitch;
    int heldSlot, experience, fireTicks;
    long expiresAt, fullTagMillis, savedAt;
    List<Effect> effects = new ArrayList<>();

    record Effect(
            String key,
            int duration,
            int amplifier,
            boolean ambient,
            boolean particles,
            boolean icon) {}
}
