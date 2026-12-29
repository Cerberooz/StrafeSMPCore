package cerberooz.cerberooz.strafeSMPCore.module;

import org.bukkit.entity.LivingEntity;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.HashSet;
import java.util.Set;

/** Main-thread, short-lived cast effects. Never replaces another source's effects. */
final class MoleCastEffects implements AutoCloseable {
    private static final int DURATION = 60;
    private final LivingEntity target;
    private final Set<PotionEffectType> owned = new HashSet<>();
    private boolean mutating, closed;

    MoleCastEffects(LivingEntity target) { this.target = target; }

    void refresh() {
        if (closed || target.isDead()) return;
        for (PotionEffectType type : new PotionEffectType[]{PotionEffectType.DARKNESS, PotionEffectType.SLOWNESS}) {
            PotionEffect current = target.getPotionEffect(type);
            if (owned.contains(type) && !matches(current)) owned.remove(type);
            if (current != null && !owned.contains(type)) continue;
            mutating = true;
            try {
                if (target.addPotionEffect(new PotionEffect(type, DURATION, 0, false, false, true))) owned.add(type);
            } finally { mutating = false; }
        }
    }

    /** An external removal, replacement or refresh transfers ownership back to that source. */
    void changed(EntityPotionEffectEvent event) {
        if (!mutating && !event.isCancelled()) owned.remove(event.getModifiedType());
    }

    private static boolean matches(PotionEffect effect) {
        return effect != null && effect.getAmplifier() == 0 && effect.getDuration() > 0
            && effect.getDuration() <= DURATION && !effect.isAmbient() && !effect.hasParticles() && effect.hasIcon();
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        mutating = true;
        try {
            for (PotionEffectType type : owned) if (matches(target.getPotionEffect(type))) target.removePotionEffect(type);
        } finally { mutating = false; owned.clear(); }
    }
}
