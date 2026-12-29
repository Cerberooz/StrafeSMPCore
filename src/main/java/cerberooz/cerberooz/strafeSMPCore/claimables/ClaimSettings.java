package cerberooz.cerberooz.strafeSMPCore.claimables;

import cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

record ClaimSettings(
        boolean enabled,
        String economyProvider,
        String vaultProvider,
        long maximumCents,
        long maximumSeconds,
        Appearance cash,
        Map<String, Kit> kits,
        Map<String, Rank> ranks,
        int maximumPending,
        int grantsPerTick,
        long budgetNanos,
        long attemptMillis) {
    record Appearance(Material material, int customModelData, String name, List<String> lore) {}

    record Kit(String id, String kit, Appearance appearance) {}

    enum GrantType { RANK, PERMISSION }

    record Rank(String id, GrantType grantType, String target, String rankName, String fallback, Appearance appearance, NamespacedKey claimSound, String redeemMessage) {}

    private static final List<String> DEFAULT_IDS =
            List.of("strafeplus", "strafe", "supreme", "stride");

    static ClaimSettings load(JavaPlugin plugin) throws Exception {
        ConfigDefaults.update(plugin, "claimables.yml");
        installVoucherDefaults(plugin);
        YamlConfiguration main = read(plugin.getDataFolder().toPath().resolve("claimables.yml"));
        Map<String, Kit> kits = new LinkedHashMap<>();
        for (Path file : files(plugin, "kits")) {
            YamlConfiguration yaml = read(file);
            if (!yaml.getBoolean("enabled", true)) continue;
            String id = id(file);
            if (migrateKitName(id, yaml)) yaml.save(file.toFile());
            if (kits.containsKey(id))
                throw new IllegalArgumentException("Duplicate kit voucher ID: " + id);
            kits.put(id, new Kit(id, required(yaml, "kit"), appearance(yaml, ClaimToken.Kind.KIT)));
        }
        Map<String, Rank> ranks = new LinkedHashMap<>();
        for (Path file : files(plugin, "ranktrials")) {
            YamlConfiguration yaml = read(file);
            if (!yaml.getBoolean("enabled", true)) continue;
            String id = id(file), fallback = yaml.getString("permanent-rank-kit-voucher", "").trim();
            if (migrateEnderchest(id, yaml)) yaml.save(file.toFile());
            GrantType type = grantType(yaml);
            String target = required(yaml, type == GrantType.PERMISSION ? "permission" : "group").trim();
            if (type == GrantType.PERMISSION) {
                target = target.toLowerCase(Locale.ROOT);
                if (target.length() > 256 || !target.matches("[a-z0-9_.:*-]+"))
                    throw new IllegalArgumentException("Invalid trial permission: " + target);
            }
            if (ranks.containsKey(id))
                throw new IllegalArgumentException("Duplicate rank trial ID: " + id);
            if (!fallback.isEmpty() && !kits.containsKey(fallback))
                throw new IllegalArgumentException(
                        file.getFileName() + " references an unavailable kit voucher");
            ranks.put(
                    id,
                    new Rank(
                            id,
                            type,
                            target,
                            required(yaml, "rank-name"),
                            fallback,
                            appearance(yaml, ClaimToken.Kind.RANK),
                            claimSound(plugin, yaml, id),
                            yaml.getString("redeem-message", TrialMessage.DEFAULT)));
        }
        long cents = ClaimToken.cents(main.getString("cashnote.maximum-amount", "1000000000"));
        long days = main.getLong("maximum-trial-days", 3650);
        if (days < 1 || days > 36500)
            throw new IllegalArgumentException("maximum-trial-days must be 1–36500");
        return new ClaimSettings(
                plugin.getConfig().getBoolean("modules.claimables.enabled", true),
                main.getString("economy.provider", "vault"),
                main.getString("economy.vault-provider", ""),
                cents,
                Math.multiplyExact(days, 86400),
                appearance(main.getConfigurationSection("cashnote"), ClaimToken.Kind.CASH),
                Map.copyOf(kits),
                Map.copyOf(ranks),
                Math.clamp(main.getInt("limits.maximum-pending", 64), 1, 96),
                Math.clamp(main.getInt("limits.grants-per-tick", 2), 1, 10),
                (long) (Math.clamp(main.getDouble("limits.tick-budget-ms", 2), .25, 5) * 1_000_000),
                Math.clamp(main.getLong("limits.attempt-cooldown-ms", 500), 250, 5000));
    }

    private static NamespacedKey claimSound(JavaPlugin plugin, ConfigurationSection yaml, String id) {
        String defaultSound = switch (id) {
            case "enderchest" -> "minecraft:block.ender_chest.open";
            case "anvil" -> "minecraft:block.anvil.use";
            case "stride" -> "minecraft:entity.experience_orb.pickup";
            case "strafe" -> "minecraft:entity.player.levelup";
            case "strafeplus" -> "minecraft:ui.toast.in";
            case "supreme" -> "minecraft:ui.toast.challenge_complete";
            default -> "";
        };
        String configured = yaml.getString("claim-sound", defaultSound).trim();
        if (configured.isEmpty()) return null;
        NamespacedKey sound = NamespacedKey.fromString(configured);
        if (sound == null) plugin.getLogger().warning("Invalid claim-sound for trial " + id + ": " + configured);
        return sound;
    }

    static void installVoucherDefaults(JavaPlugin plugin) throws Exception {
        Path folder = plugin.getDataFolder().toPath();
        for (String category : List.of("kits", "ranktrials")) {
            var defaults = new ArrayList<>(DEFAULT_IDS);
            if (category.equals("ranktrials")) defaults.addAll(List.of("enderchest", "anvil"));
            var existing = new HashSet<String>();
            if (Files.isDirectory(folder.resolve("vouchers/" + category))) {
                for (Path file : files(plugin, category)) {
                    existing.add(file.getFileName().toString().toLowerCase(Locale.ROOT));
                }
            }
            for (String id : defaults) {
                if (existing.contains(id + ".yml")) continue;
                String file = "vouchers/" + category + "/" + id + ".yml";
                if (Files.notExists(folder.resolve(file))) plugin.saveResource(file, false);
            }
        }
    }

    private static List<Path> files(JavaPlugin plugin, String category) throws Exception {
        try (var stream =
                Files.list(plugin.getDataFolder().toPath().resolve("vouchers/" + category))) {
            return stream.filter(
                            path ->
                                    Files.isRegularFile(path)
                                            && path.getFileName().toString().endsWith(".yml"))
                    .sorted()
                    .toList();
        }
    }

    private static YamlConfiguration read(Path file) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file.toFile());
        return yaml;
    }

    private static String id(Path file) {
        String id =
                file.getFileName().toString().replaceFirst("\\.yml$", "").toLowerCase(Locale.ROOT);
        if (!ClaimToken.ID.matcher(id).matches())
            throw new IllegalArgumentException("Invalid voucher ID in " + file.getFileName());
        return id;
    }

    static String legacyKitName(String id) {
        String name = switch (id) {
            case "strafeplus" -> "Strafe+";
            case "strafe" -> "Strafe";
            case "supreme" -> "Supreme";
            case "stride" -> "Stride";
            default -> null;
        };
        return name == null ? null : "<red><bold>" + name + " Voucher</bold>";
    }

    static boolean migrateKitName(String id, ConfigurationSection yaml) {
        String legacy = legacyKitName(id);
        if (legacy == null || !legacy.equals(yaml.getString("name"))) return false;
        String theme = switch (id) {
            case "strafeplus" -> "#E5DA3C:#FFB223>STRAFE+";
            case "strafe" -> "#2089C6:#00EAFF>STRAFE";
            case "supreme" -> "#DB284C:#96070D>SUPREME";
            default -> "#57AB2C:#35FF6C>STRIDE";
        };
        yaml.set("name", "<bold><gradient:" + theme + " Voucher</gradient></bold>");
        return true;
    }

    private static String required(ConfigurationSection yaml, String path) {
        String value = yaml.getString(path);
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("Missing voucher setting " + path);
        return value;
    }

    private static Appearance appearance(ConfigurationSection yaml, ClaimToken.Kind kind) {
        if (yaml == null) throw new IllegalArgumentException("Missing cashnote settings");
        Material material = Material.matchMaterial(required(yaml, "material"));
        if (material == null || !material.isItem() || material.isAir())
            throw new IllegalArgumentException("Invalid voucher material");
        List<String> lore = List.copyOf(yaml.getStringList("lore"));
        if (lore.equals(ClaimLore.legacy(kind))) lore = ClaimLore.current(kind);
        return new Appearance(material, modelData(yaml), required(yaml, "name"), lore);
    }

    static int modelData(ConfigurationSection yaml) {
        int value;
        try {
            value = Integer.parseInt(yaml.getString("custom-model-data", "0").trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("custom-model-data must be a whole number from 0 to 16777215.");
        }
        // Modern Minecraft stores numeric model data as floats: keep every accepted ID exact.
        if (value < 0 || value > 16777215)
            throw new IllegalArgumentException("custom-model-data must be a whole number from 0 to 16777215.");
        return value;
    }

    static GrantType grantType(ConfigurationSection yaml) {
        try {
            return GrantType.valueOf(yaml.getString("grant-type", "rank").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("grant-type must be rank or permission.");
        }
    }

    static boolean migrateEnderchest(String id, ConfigurationSection yaml) {
        if (!id.equals("enderchest") || yaml.contains("grant-type") || yaml.contains("permission")
                || !yaml.getString("group", "").equalsIgnoreCase("enderchest")) return false;
        yaml.set("grant-type", "permission");
        yaml.set("permission", "essentials.enderchest");
        yaml.set("group", null);
        return true;
    }
}
