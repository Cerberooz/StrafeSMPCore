package net.strafemc.probe;

import com.destroystokyo.paper.profile.ProfileProperty;

import io.papermc.paper.datacomponent.item.ResolvableProfile;

import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.inventory.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.*;

import java.util.*;

public final class CombatBodyProbe extends JavaPlugin implements Listener {
    int checks, resurrections, failures;
    Mannequin body;
    Zombie attacker;

    void check(boolean value, String label) {
        if (!value) {
            failures++;
            getLogger().severe("FAIL " + label);
        } else {
            checks++;
            getLogger().info("PASS " + label);
        }
    }

    void stage(Runnable action, long delay) {
        Bukkit.getScheduler()
                .runTaskLater(
                        this,
                        () -> {
                            try {
                                action.run();
                            } catch (Throwable error) {
                                getLogger()
                                        .log(java.util.logging.Level.SEVERE, "PROBE FAILED", error);
                                Bukkit.shutdown();
                            }
                        },
                        delay);
    }

    public void onEnable() {
        if (Boolean.getBoolean("strafe.probe.inventory")) {
            stage(this::inventoryRoundTrips, 1);
            return;
        }
        var core = Bukkit.getPluginManager().getPlugin("StrafeSMPCore");
        var pvp = Bukkit.getPluginManager().getPlugin("PvPManager");
        if (core != null && pvp != null)
            stage(() -> new LifecycleProbe(this, core, pvp).start(), 20);
        else {
            Bukkit.getPluginManager().registerEvents(this, this);
            stage(this::start, 20);
        }
    }

    void inventoryRoundTrips() {
        List<ItemStack> samples = new ArrayList<>();
        samples.add(new ItemStack(Material.DIAMOND_SWORD));
        ItemStack sword = new ItemStack(Material.NETHERITE_SWORD);
        sword.editMeta(meta -> {
            meta.displayName(net.kyori.adventure.text.Component.text("Combat sword"));
            meta.lore(List.of(net.kyori.adventure.text.Component.text("Custom item")));
            meta.addEnchant(org.bukkit.enchantments.Enchantment.SHARPNESS, 5, true);
            meta.addEnchant(org.bukkit.enchantments.Enchantment.UNBREAKING, 3, true);
            meta.addEnchant(org.bukkit.enchantments.Enchantment.MENDING, 1, true);
            meta.setUnbreakable(true);
            meta.getPersistentDataContainer().set(new NamespacedKey(this, "identity"),
                org.bukkit.persistence.PersistentDataType.STRING, UUID.randomUUID().toString());
        });
        samples.add(sword);
        for (PotionType type : new PotionType[]{PotionType.STRONG_STRENGTH, PotionType.LONG_SWIFTNESS, PotionType.HEALING}) {
            ItemStack potion = new ItemStack(Material.SPLASH_POTION);
            potion.editMeta(org.bukkit.inventory.meta.PotionMeta.class, meta -> meta.setBasePotionType(type));
            samples.add(potion);
        }
        int unstable = 0;
        for (ItemStack item : samples) {
            ItemStack[] contents = new ItemStack[41];
            contents[0] = item;
            byte[] original = ItemStack.serializeItemsAsBytes(contents);
            ItemStack[] loaded = ItemStack.deserializeItemsFromBytes(original);
            check(loaded[0].equals(item), "roundtrip preserves " + item.getType());
            check(inventoryMatches(contents, loaded), "reconnect comparison accepts " + item.getType());
            ItemStack[] changed = loaded.clone();
            changed[0] = loaded[0].asQuantity(loaded[0].getAmount() + 1);
            check(!inventoryMatches(contents, changed), "reconnect comparison rejects changed quantity");
            changed[0] = null;
            changed[1] = loaded[0];
            check(!inventoryMatches(contents, changed), "reconnect comparison rejects moved slots");
            changed = loaded.clone();
            changed[0] = loaded[0].clone();
            changed[0].editMeta(meta -> meta.displayName(net.kyori.adventure.text.Component.text("Changed")));
            check(!inventoryMatches(contents, changed), "reconnect comparison rejects changed metadata");
            if (!Arrays.equals(original, ItemStack.serializeItemsAsBytes(loaded))) {
                unstable++;
                getLogger().info("BYTE MISMATCH for equal " + item.getType());
            }
        }
        getLogger().info("INVENTORY ROUNDTRIP RESULT: " + checks + " passed, " + failures
            + " failed, " + unstable + " byte mismatches for equal items");
        Bukkit.shutdown();
    }

    private boolean inventoryMatches(ItemStack[] current, ItemStack[] saved) {
        try (var loader = new java.net.URLClassLoader(
                new java.net.URL[]{java.nio.file.Path.of(System.getProperty("strafe.probe.core")).toUri().toURL()},
                getClassLoader())) {
            Class<?> bodies = Class.forName("cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodies", false, loader);
            var method = bodies.getDeclaredMethod("sameItems", ItemStack[].class, ItemStack[].class);
            method.setAccessible(true);
            return (boolean) method.invoke(null, current, saved);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not verify production inventory comparator", failure);
        }
    }

    void start() {
        World world = Bukkit.getWorlds().getFirst();
        Location at = world.getSpawnLocation().add(0, 3, 0);
        at.getBlock().setType(Material.AIR);
        at.clone().add(0, 1, 0).getBlock().setType(Material.AIR);
        body =
                world.spawn(
                        at,
                        Mannequin.class,
                        b -> {
                            b.setGravity(false);
                            b.setPersistent(false);
                            b.setImmovable(false);
                            b.getAttribute(Attribute.MAX_HEALTH).setBaseValue(40);
                            b.setHealth(10);
                        });
        body.getChunk().addPluginChunkTicket(this);
        check(body.getHealth() == 10, "native mannequin health");
        String texture =
                Base64.getEncoder()
                        .encodeToString(
                                "{\"textures\":{\"SKIN\":{\"url\":\"https://textures.minecraft.net/texture/0000000000000000000000000000000000000000000000000000000000000000\"}}}"
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        body.setProfile(
                ResolvableProfile.resolvableProfile()
                        .addProperty(new ProfileProperty("textures", texture))
                        .build());
        check(!body.getProfile().dynamic(), "static texture profile without lookup");
        stage(() -> healing(), 40);
    }

    void healing() {
        check(body.isTicking(), "mannequin chunk is ticking");
        body.setHealth(10);
        body.getWorld()
                .spawn(
                        body.getLocation().add(0, 2, 0),
                        SplashPotion.class,
                        potion -> {
                            ItemStack item = new ItemStack(Material.SPLASH_POTION);
                            var meta = (org.bukkit.inventory.meta.PotionMeta) item.getItemMeta();
                            meta.setBasePotionType(PotionType.HEALING);
                            item.setItemMeta(meta);
                            potion.setItem(item);
                            potion.setVelocity(new org.bukkit.util.Vector(0, -.2, 0));
                        });
        stage(
                () -> {
                    getLogger()
                            .info(
                                    "DIAG ticks="
                                            + body.getTicksLived()
                                            + " ticking="
                                            + body.isTicking()
                                            + " health="
                                            + body.getHealth());
                    check(body.getHealth() > 10, "instant health heals mannequin");
                    body.clearActivePotionEffects();
                    body.setHealth(10);
                    body.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 100, 1));
                    stage(this::armor, 30);
                },
                20);
    }

    void armor() {
        check(body.getHealth() > 10, "regeneration affects mannequin");
        body.clearActivePotionEffects();
        body.setHealth(40);
        attacker =
                body.getWorld()
                        .spawn(
                                body.getLocation().add(2, 0, 0),
                                Zombie.class,
                                z -> {
                                    z.setAI(false);
                                    z.setGravity(false);
                                    z.setSilent(true);
                                });
        body.getEquipment()
                .setArmorContents(
                        new ItemStack[] {
                            new ItemStack(Material.DIAMOND_BOOTS),
                            new ItemStack(Material.DIAMOND_LEGGINGS),
                            new ItemStack(Material.DIAMOND_CHESTPLATE),
                            new ItemStack(Material.DIAMOND_HELMET)
                        });
        body.getEquipment().setItemInMainHand(new ItemStack(Material.DIAMOND_SWORD));
        for (var slot : EquipmentSlot.values())
            try {
                body.getEquipment().setDropChance(slot, 0);
            } catch (IllegalArgumentException ignored) {
            }
        stage(
                () -> {
                    body.setNoDamageTicks(0);
                    body.damage(10, attacker);
                    check(
                            body.getHealth() > 30 && body.getHealth() < 40,
                            "native armor mitigates attacks");
                    body.setHealth(40);
                    body.setNoDamageTicks(0);
                    body.addPotionEffect(new PotionEffect(PotionEffectType.RESISTANCE, 100, 3));
                    body.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 100, 3));
                    stage(
                            () -> {
                                body.damage(10, attacker);
                                check(
                                        body.getHealth() > 38,
                                        "turtle master resistance protects mannequin");
                                check(
                                        body.hasPotionEffect(PotionEffectType.SLOWNESS),
                                        "slowness retained");
                                totem();
                            },
                            2);
                },
                2);
    }

    void totem() {
        body.clearActivePotionEffects();
        body.getEquipment().setItemInOffHand(new ItemStack(Material.TOTEM_OF_UNDYING));
        body.setNoDamageTicks(0);
        body.damage(1000, attacker);
        check(!body.isDead() && body.getHealth() > 0, "native totem saves body");
        check(body.getEquipment().getItemInOffHand().isEmpty(), "totem consumed");
        check(resurrections == 1, "one resurrection event");
        body.getEquipment().setItemInOffHand(new ItemStack(Material.SHIELD));
        check(
                body.getEquipment().getItemInMainHand().getType() == Material.DIAMOND_SWORD,
                "main hand retained");
        check(
                body.getEquipment().getItemInOffHand().getType() == Material.SHIELD,
                "offhand retained");
        stage(
                () -> {
                    body.clearActivePotionEffects();
                    body.setNoDamageTicks(0);
                    body.damage(1000, attacker);
                    check(body.isDead(), "lethal attack kills body after totem");
                    attacker.remove();
                    getLogger()
                            .info(
                                    "COMBAT BODY NATIVE PROBE RESULT: "
                                            + checks
                                            + " passed, "
                                            + failures
                                            + " failed");
                    Bukkit.shutdown();
                },
                2);
    }

    @EventHandler
    public void splash(PotionSplashEvent event) {
        getLogger()
                .info(
                        "SPLASH intensity="
                                + event.getIntensity(body)
                                + " effects="
                                + event.getPotion().getEffects());
    }

    @EventHandler
    public void resurrect(EntityResurrectEvent event) {
        if (event.getEntity() == body) resurrections++;
    }
}
