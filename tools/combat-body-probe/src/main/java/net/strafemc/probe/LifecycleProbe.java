package net.strafemc.probe;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.server.BroadcastMessageEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.*;

import java.util.*;
import java.util.function.BooleanSupplier;

/** Runs against a localhost Leaf server with Core and PvPManager installed. */
final class LifecycleProbe implements Listener {
    private final CombatBodyProbe probe;
    private final Object bodies;
    private final Object pvp;
    private final NamespacedKey ownerKey;
    private Player attacker;
    private Player beforeQuit;
    private Mannequin body;
    private Location fight;
    private UUID owner;
    private double expectedHealth;
    private int phase;
    private int bodyDeathMessages;
    private boolean recoveryDeathSilent;
    private long deadline;

    LifecycleProbe(CombatBodyProbe probe, Plugin core, Plugin pvp) {
        this.probe = probe;
        this.pvp = call(pvp, "getPlayerManager");
        bodies = call(core, "getCombatBodies");
        ownerKey = new NamespacedKey(core, "combat_body_owner");
    }

    void start() {
        Bukkit.getPluginManager().registerEvents(this, probe);
        await(
                () ->
                        Bukkit.getPlayerExact("CombatAttacker") != null
                                && Bukkit.getPlayerExact("CombatVictim") != null,
                () -> {
                    attacker = Bukkit.getPlayerExact("CombatAttacker");
                    probe.stage(() -> prepare(Bukkit.getPlayerExact("CombatVictim")), 20);
                });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broadcast(BroadcastMessageEvent event) {
        String message = PlainTextComponentSerializer.plainText().serialize(event.message());
        if (message.equals("[x] CombatVictim was slain by CombatAttacker")) bodyDeathMessages++;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void playerDeath(PlayerDeathEvent event) {
        if (phase == 1 && event.getEntity().getUniqueId().equals(owner)) {
            recoveryDeathSilent = event.deathMessage() == null;
        }
    }

    private void prepare(Player victim) {
        beforeQuit = victim;
        owner = victim.getUniqueId();
        World world = victim.getWorld();
        fight = world.getSpawnLocation().add(6, 4, 6);
        for (int x = -2; x <= 2; x++)
            for (int z = -2; z <= 2; z++) {
                fight.clone().add(x, -1, z).getBlock().setType(Material.STONE, false);
                for (int y = 0; y < 4; y++)
                    fight.clone().add(x, y, z).getBlock().setType(Material.AIR, false);
            }
        fight.getWorld().setPVP(true);
        fight.getWorld().setGameRule(GameRules.SHOW_DEATH_MESSAGES, true);
        fight.getWorld().setGameRule(GameRule.NATURAL_REGENERATION, false);
        fight.getWorld().getNearbyEntities(fight, 6, 6, 6).stream()
                .filter(entity -> entity instanceof Item || entity instanceof ExperienceOrb)
                .forEach(Entity::remove);
        victim.teleport(fight);
        attacker.teleport(fight.clone().add(0, 0, 4));
        setUpAttacker(attacker);
        setUpAttacker(victim);
        victim.getInventory().clear();
        victim.getInventory().setHeldItemSlot(2);
        victim.getInventory().setItem(2, new ItemStack(Material.IRON_SWORD));
        victim.getInventory().setChestplate(new ItemStack(Material.DIAMOND_CHESTPLATE));
        victim.getInventory().setItemInOffHand(new ItemStack(Material.TORCH, 5));
        victim.getInventory().setItem(8, new ItemStack(Material.EMERALD, 7));
        ItemStack customPickaxe = new ItemStack(Material.DIAMOND_PICKAXE);
        customPickaxe.editMeta(
                meta ->
                        meta.getPersistentDataContainer()
                                .set(
                                        new NamespacedKey("strafesmpcore", "custom_item_id"),
                                        org.bukkit.persistence.PersistentDataType.STRING,
                                        "amethyst_pickaxe"));
        victim.getInventory().setItem(9, customPickaxe);
        victim.setLevel(5);
        victim.setHealth(12);
        victim.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 600, 0));
        tag(victim, attacker, phase == 2 ? 2500L : 9500L);
        probe.check(tagLeft(victim) > 1000, "real PvPManager combat tag before logout");
        signal("QUIT", phase);
        await(
                () ->
                        !beforeQuit.isOnline()
                                && (body = findBody()) != null
                                && !body.isInvulnerable()
                                && body.isTicking(),
                this::verifySpawn);
    }

    private void verifySpawn() {
        probe.check(beforeQuit.getHealth() > 0, "PvPManager logout kill intercepted");
        probe.check(body.getHealth() == beforeQuit.getHealth(), "body inherits current health");
        probe.check(
                body.getEquipment().getChestplate().getType() == Material.DIAMOND_CHESTPLATE,
                "body wears player armor");
        probe.check(
                body.getEquipment().getItemInMainHand().getType() == Material.IRON_SWORD,
                "body holds selected hotbar item");
        probe.check(
                body.getEquipment().getItemInOffHand().getAmount() == 5,
                "body holds player offhand");
        if (phase == 2) {
            body.setHealth(9);
            await(() -> findBody() == null, () -> reconnect(9));
            return;
        }
        long remaining = remaining();
        body.setNoDamageTicks(0);
        if (phase == 0) {
            String flag = "rg flag -w " + body.getWorld().getName() + " __global__ pvp";
            double before = body.getHealth();
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), flag + " deny");
            body.damage(4, attacker);
            probe.check(body.getHealth() == before, "WorldGuard PvP deny protects a combat body");
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), flag);
            body.setNoDamageTicks(0);
        }
        body.damage(4, attacker);
        probe.check(body.getHealth() < 12, "online player can hit body");
        probe.check(remaining() > remaining + 2000, "hit refreshes offline combat timer");
        if (phase == 0) {
            double damagedHealth = body.getHealth();
            throwPotion(PotionType.HEALING);
            probe.stage(
                    () -> {
                        probe.check(
                                body.getHealth() > damagedHealth,
                                "player-thrown splash potion heals body");
                        throwPotion(PotionType.TURTLE_MASTER);
                        probe.stage(
                                () -> {
                                    probe.check(
                                            body.hasPotionEffect(PotionEffectType.RESISTANCE)
                                                    && body.hasPotionEffect(
                                                            PotionEffectType.SLOWNESS),
                                            "player-thrown Turtle Master affects body");
                                    reconnect(body.getHealth());
                                },
                                20);
                    },
                    20);
        } else {
            body.setNoDamageTicks(0);
            attacker.getInventory().setItemInMainHand(null);
            body.damage(1000, attacker);
            probe.check(bodyDeathMessages == 1, "body death announces owner and killer immediately");
            await(
                    () ->
                            findBody() == null
                                    && !(boolean)
                                            call(
                                                    bodies,
                                                    "ownsDisconnect",
                                                    new Class<?>[] {UUID.class},
                                                    owner),
                    () -> {
                        probe.check(emeralds() == 7, "body dropped one copy of inventory");
                        probe.check(xp() == 35, "body dropped player XP");
                        reconnect(0);
                    });
        }
    }

    private void throwPotion(PotionType type) {
        body.getWorld()
                .spawn(
                        body.getLocation().add(0, 2, 0),
                        SplashPotion.class,
                        potion -> {
                            ItemStack item = new ItemStack(Material.SPLASH_POTION);
                            item.editMeta(
                                    org.bukkit.inventory.meta.PotionMeta.class,
                                    meta -> meta.setBasePotionType(type));
                            potion.setItem(item);
                            potion.setShooter(attacker);
                            potion.setVelocity(new org.bukkit.util.Vector(0, -.2, 0));
                        });
    }

    private void reconnect(double health) {
        expectedHealth = health;
        signal("JOIN", phase);
        await(
                () -> {
                    Player player = Bukkit.getPlayerExact("CombatVictim");
                    return player != null
                            && player != beforeQuit
                            && !(boolean)
                                    call(
                                            bodies,
                                            "restorePending",
                                            new Class<?>[] {UUID.class},
                                            owner);
                },
                this::verifyReconnect);
    }

    private void verifyReconnect() {
        Player player = Bukkit.getPlayerExact("CombatVictim");
        probe.check(findBody() == null, "body removed after reconnect");
        if (phase == 1) {
            probe.check(recoveryDeathSilent, "reconnect death message remains suppressed after custom formatter");
            probe.check(bodyDeathMessages == 1, "reconnect does not repeat the body death broadcast");
            probe.check(player.isDead(), "body death reconnects player dead");
            probe.check(player.getInventory().isEmpty(), "no inventory retained after body death");
            probe.check(emeralds() == 7 && xp() == 35, "player death creates no second loot or XP");
            player.spigot().respawn();
        } else {
            probe.check(
                    Math.abs(player.getHealth() - expectedHealth) < 0.01,
                    "final body health restored");
            probe.check(
                    player.getInventory().getItem(8).getAmount() == 7,
                    "untouched inventory preserved");
            probe.check(player.getInventory().getHeldItemSlot() == 2, "selected slot restored");
            probe.check(
                    player.getInventory()
                            .getItem(9)
                            .getItemMeta()
                            .getCustomModelDataComponent()
                            .getStrings()
                            .contains("strafesmpcore:custom_item/amethyst_pickaxe"),
                    "custom-item refresh runs after inventory recovery");
            probe.check(
                    player.hasPotionEffect(PotionEffectType.SPEED),
                    "initial potion effect carried over");
            if (phase == 0) {
                probe.check(
                        player.hasPotionEffect(PotionEffectType.RESISTANCE)
                                && player.hasPotionEffect(PotionEffectType.SLOWNESS),
                        "body potion effects carried over");
                probe.check(tagLeft(player) > 1000, "remaining PvPManager combat tag restored");
            } else probe.check(tagLeft(player) == 0, "expired body does not retag player");
        }
        if (++phase == 3) {
            probe.getLogger()
                    .info(
                            "COMBAT BODY LIFECYCLE RESULT: "
                                    + probe.checks
                                    + " passed, "
                                    + probe.failures
                                    + " failed");
            Bukkit.shutdown();
        } else {
            probe.stage(
                    () -> {
                        Object subject = get(player);
                        try {
                            Class<?> reason =
                                    Class.forName(
                                            "me.chancesd.pvpmanager.player.UntagReason",
                                            true,
                                            subject.getClass().getClassLoader());
                            Object value = reason.getEnumConstants()[0];
                            call(subject, "untag", new Class<?>[] {reason}, value);
                        } catch (ClassNotFoundException e) {
                            throw new IllegalStateException(e);
                        }
                        prepare(player);
                    },
                    20);
        }
    }

    private void setUpAttacker(Player player) {
        Object subject = get(player);
        call(subject, "setPvP", new Class<?>[] {boolean.class}, true);
        call(subject, "setNewbie", new Class<?>[] {boolean.class}, false);
        call(subject, "setRespawnTime", new Class<?>[] {long.class}, 0L);
    }

    private long tagLeft(Player player) {
        return ((Number) call(get(player), "getTagTimeLeft")).longValue();
    }

    private long remaining() {
        return ((Number) call(bodies, "remainingMillis", new Class<?>[] {UUID.class}, owner))
                .longValue();
    }

    private Object get(Player player) {
        return call(pvp, "get", new Class<?>[] {Player.class}, player);
    }

    private void tag(Player player, Player enemy, long millis) {
        Object subject = get(player);
        call(
                subject,
                "tag",
                new Class<?>[] {boolean.class, subject.getClass(), long.class},
                true,
                get(enemy),
                millis);
    }

    private Mannequin findBody() {
        for (Entity entity : fight.getWorld().getNearbyEntities(fight, 6, 6, 6))
            if (entity instanceof Mannequin mannequin
                    && !mannequin.isDead()
                    && owner.toString()
                            .equals(
                                    mannequin
                                            .getPersistentDataContainer()
                                            .get(
                                                    ownerKey,
                                                    org.bukkit.persistence.PersistentDataType
                                                            .STRING))) return mannequin;
        return null;
    }

    private int emeralds() {
        return fight.getWorld().getNearbyEntities(fight, 4, 4, 4).stream()
                .filter(Item.class::isInstance)
                .map(Item.class::cast)
                .filter(item -> item.getItemStack().getType() == Material.EMERALD)
                .mapToInt(item -> item.getItemStack().getAmount())
                .sum();
    }

    private int xp() {
        return fight.getWorld().getNearbyEntities(fight, 4, 4, 4).stream()
                .filter(ExperienceOrb.class::isInstance)
                .map(ExperienceOrb.class::cast)
                .mapToInt(ExperienceOrb::getExperience)
                .sum();
    }

    private void signal(String name, int number) {
        probe.getLogger().info("COMBAT PROBE " + name + " " + number);
    }

    private void await(BooleanSupplier condition, Runnable action) {
        deadline = System.currentTimeMillis() + 20000;
        poll(condition, action);
    }

    private void poll(BooleanSupplier condition, Runnable action) {
        if (condition.getAsBoolean()) action.run();
        else if (System.currentTimeMillis() >= deadline)
            throw new AssertionError("Lifecycle stage timed out, phase=" + phase);
        else probe.stage(() -> poll(condition, action), 1);
    }

    private static Object call(Object target, String name) {
        return call(target, name, new Class<?>[0]);
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args) {
        try {
            return target.getClass().getMethod(name, types).invoke(target, args);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(name, error);
        }
    }
}
