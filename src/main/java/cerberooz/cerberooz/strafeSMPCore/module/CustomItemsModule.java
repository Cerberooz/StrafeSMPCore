package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Registry;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Ageable;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.CustomModelDataComponent;
import org.bukkit.loot.LootContext;
import org.bukkit.loot.LootTable;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Configurable amethyst survival tools, their abilities, and the Oraxen resource-pack bridge. */
public final class CustomItemsModule implements Listener {
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final List<String> ITEM_IDS = List.of("amethyst_pickaxe", "amethyst_sword", "amethyst_hoe", "amethyst_elytra");
    private static final List<String> PREVIOUS_ALTITUDE_ELYTRA_LORE = List.of(
        "<#C58AFF>Brittle</#C58AFF>",
        "<#D8C3E8>› Breaks within {radius} blocks of a rival</#D8C3E8>",
        "<#D8C3E8>› Above Y {minimum_y}, deep rivals do not count</#D8C3E8>",
        "<#D8C3E8>› Repairs after 10s away from players</#D8C3E8>",
        "<#D8C3E8>  and out of combat</#D8C3E8>", "", "<gold>Unbreakable</gold>");
    private static final List<String> SIMPLE_ELYTRA_LORE = List.of(
        "<#C58AFF>Brittle</#C58AFF>",
        "<#D8C3E8>› Disables near enemies ({radius} blocks)</#D8C3E8>",
        "<#D8C3E8>› Repairs after 10s away and out of combat</#D8C3E8>", "", "<gold>Unbreakable</gold>");
    private static final Map<String, List<String>> PREVIOUS_DEFAULT_LORE = Map.of(
        "amethyst_pickaxe", List.of(
            "<#B66DFF>━━━━━━━━━━━━━━━━━━━━</#B66DFF>",
            "<bold><#C58AFF>✦ DRILL [{width}×{height}]</#C58AFF></bold>",
            "<#D8C3E8>↳ Digs a plane where you look.</#D8C3E8>",
            "<#D8C3E8>↳ Fortune applies to mined ores.</#D8C3E8>",
            "<gray>(DISABLED IN COMBAT)</gray>",
            "<#B66DFF>━━━━━━━━━━━━━━━━━━━━</#B66DFF>"),
        "amethyst_sword", List.of(
            "<#B66DFF>━━━━━━━━━━━━━━━━━━━━</#B66DFF>",
            "<bold><#C58AFF>✦ HUNTER</#C58AFF></bold>",
            "<#D8C3E8>↳ +{bonus_percent}% EXTRA MONSTER LOOT ROLLS.</#D8C3E8>",
            "<#B66DFF>━━━━━━━━━━━━━━━━━━━━</#B66DFF>"),
        "amethyst_hoe", List.of(
            "<#B66DFF>━━━━━━━━━━━━━━━━━━━━</#B66DFF>",
            "<bold><#C58AFF>✦ REPLANT</#C58AFF></bold>",
            "<#D8C3E8>↳ Harvested crops grow back.</#D8C3E8>",
            "<gray>(MELONS AND PUMPKINS EXCLUDED)</gray>",
            "<#B66DFF>━━━━━━━━━━━━━━━━━━━━</#B66DFF>"),
        "amethyst_elytra", List.of(
            "<#C58AFF>Brittle</#C58AFF>",
            "<#D8C3E8>› Breaks within 100 blocks of another player</#D8C3E8>",
            "<#D8C3E8>› Repairs after 10s away from players</#D8C3E8>",
            "<#D8C3E8>  and out of combat</#D8C3E8>",
            "",
            "<gold>Unbreakable</gold>")
    );
    private static final Map<String, String> PACK_FILES = Map.ofEntries(
        Map.entry("custom-items/pack/assets/strafesmpcore/items/amethyst_pickaxe.json", "strafesmpcore/items/amethyst_pickaxe.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/items/amethyst_sword.json", "strafesmpcore/items/amethyst_sword.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/items/amethyst_hoe.json", "strafesmpcore/items/amethyst_hoe.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/models/item/amethyst_pickaxe.json", "strafesmpcore/models/item/amethyst_pickaxe.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/models/item/amethyst_sword.json", "strafesmpcore/models/item/amethyst_sword.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/models/item/amethyst_hoe.json", "strafesmpcore/models/item/amethyst_hoe.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/textures/item/amethyst_pickaxe.png", "strafesmpcore/textures/item/amethyst_pickaxe.png"),
        Map.entry("custom-items/pack/assets/strafesmpcore/textures/item/amethyst_sword.png", "strafesmpcore/textures/item/amethyst_sword.png"),
        Map.entry("custom-items/pack/assets/strafesmpcore/textures/item/amethyst_hoe.png", "strafesmpcore/textures/item/amethyst_hoe.png"),
        Map.entry("custom-items/pack/assets/strafesmpcore/items/amethyst_elytra.json", "strafesmpcore/items/amethyst_elytra.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/models/item/amethyst_elytra.json", "strafesmpcore/models/item/amethyst_elytra.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/models/item/amethyst_elytra_broken.json", "strafesmpcore/models/item/amethyst_elytra_broken.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/textures/item/amethyst_glider_inventory.png", "strafesmpcore/textures/item/amethyst_glider_inventory.png"),
        Map.entry("custom-items/pack/assets/strafesmpcore/textures/item/amethyst_elytra_broken.png", "strafesmpcore/textures/item/amethyst_elytra_broken.png"),
        Map.entry("custom-items/pack/assets/strafesmpcore/equipment/amethyst_elytra.json", "strafesmpcore/equipment/amethyst_elytra.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/equipment/amethyst_elytra_broken.json", "strafesmpcore/equipment/amethyst_elytra_broken.json"),
        Map.entry("custom-items/pack/assets/strafesmpcore/textures/entity/equipment/wings/amethyst_glider_wings.png", "strafesmpcore/textures/entity/equipment/wings/amethyst_glider_wings.png"),
        Map.entry("custom-items/pack/assets/strafesmpcore/textures/entity/equipment/wings/amethyst_elytra_broken.png", "strafesmpcore/textures/entity/equipment/wings/amethyst_elytra_broken.png")
    );
    private static final Pattern LEGACY_CODE = Pattern.compile("(?i)[&§](#[0-9a-f]{6}|[0-9a-fk-or])");
    private static final Map<Character, String> LEGACY_TAGS = Map.ofEntries(
        Map.entry('0', "black"), Map.entry('1', "dark_blue"), Map.entry('2', "dark_green"), Map.entry('3', "dark_aqua"),
        Map.entry('4', "dark_red"), Map.entry('5', "dark_purple"), Map.entry('6', "gold"), Map.entry('7', "gray"),
        Map.entry('8', "dark_gray"), Map.entry('9', "blue"), Map.entry('a', "green"), Map.entry('b', "aqua"),
        Map.entry('c', "red"), Map.entry('d', "light_purple"), Map.entry('e', "yellow"), Map.entry('f', "white"),
        Map.entry('k', "obfuscated"), Map.entry('l', "bold"), Map.entry('m', "strikethrough"),
        Map.entry('n', "underlined"), Map.entry('o', "italic"), Map.entry('r', "reset")
    );
    private static final Set<Material> REPLANT_CROPS = Set.of(
        Material.WHEAT, Material.CARROTS, Material.POTATOES, Material.BEETROOTS, Material.NETHER_WART
    );

    private final JavaPlugin plugin;
    private final Messages messages;
    private final TeamService teams;
    private final NamespacedKey itemIdKey;
    private final AmethystElytraController elytra;
    private final Set<UUID> drillInProgress = new HashSet<>();
    private final Set<String> warnedLootTables = new HashSet<>();
    private final Map<UUID, Long> recentCombat = new HashMap<>();
    private volatile YamlConfiguration itemsConfig;
    private record ElytraIdentity(Material material, int modelData, boolean enabled) {}
    private volatile ElytraIdentity elytraIdentity = new ElytraIdentity(null, 0, false);
    private volatile boolean pvpManagerApiFailed;
    private boolean pvpFailureLogged;
    private Plugin pvpManagerDependency;
    private Method pvpManagerGetter, pvpPlayerGetter, pvpCombatCheck;
    private Class<?> pvpPlayerManagerClass, pvpCombatClass;

    public CustomItemsModule(JavaPlugin plugin, Messages messages, TeamService teams) throws Exception {
        this.plugin = plugin;
        this.messages = messages;
        this.teams = teams;
        this.itemIdKey = new NamespacedKey(plugin, "custom_item_id");
        File file = new File(plugin.getDataFolder(), "custom_items.yml");
        if (!file.exists()) plugin.saveResource("custom_items.yml", false);
        reload();
        elytra = new AmethystElytraController(plugin, messages,
            this::amethystElytraMeta, this::inCombat, this::elytraOpponentFilter,
            () -> itemEnabled("amethyst_elytra"), () -> itemsConfig);
    }

    private java.util.function.Predicate<Player> elytraOpponentFilter(Player wearer) {
        Team wearerTeam = teams.byPlayer(wearer.getUniqueId());
        return other -> {
            GameMode mode = other.getGameMode();
            if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) return false;
            Team otherTeam = teams.byPlayer(other.getUniqueId());
            return wearerTeam == null || otherTeam == null
                || !wearerTeam.id().equals(otherTeam.id()) && !teams.alliances().areAllied(wearerTeam, otherTeam);
        };
    }

    public void reload() throws Exception {
        File file = new File(plugin.getDataFolder(), "custom_items.yml");
        YamlConfiguration loaded = new YamlConfiguration();
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin, "custom_items.yml");
        loaded.load(file);
        migrateDefaultItemNames(file, loaded);
        migrateDefaultPickaxeLore(file, loaded);
        // Upgrade known old defaults in memory; keep customized lore and the administrator's YAML intact.
        List<String> elytraLore = loaded.getStringList("items.amethyst_elytra.lore");
        if (elytraLore.equals(PREVIOUS_ALTITUDE_ELYTRA_LORE) || elytraLore.equals(PREVIOUS_DEFAULT_LORE.get("amethyst_elytra")))
            loaded.set("items.amethyst_elytra.lore", SIMPLE_ELYTRA_LORE);
        itemsConfig = loaded;
        elytraIdentity = new ElytraIdentity(Material.matchMaterial(loaded.getString("items.amethyst_elytra.material", "")),
            loaded.getInt("items.amethyst_elytra.custom-model-data", 0),
            loaded.getBoolean("items.amethyst_elytra.enabled", false));
        Bukkit.getOnlinePlayers().forEach(this::refreshPackAwareModels);
        importOraxenAssets();
    }

    private static String normalItemName(String id) {
        return switch (id) {
            case "amethyst_pickaxe" -> "Amethyst Pickaxe";
            case "amethyst_sword" -> "Amethyst Sword";
            case "amethyst_hoe" -> "Amethyst Hoe";
            case "amethyst_elytra" -> "Amethyst Elytra";
            default -> id;
        };
    }

    private static void migrateDefaultItemNames(File file, YamlConfiguration config) throws Exception {
        String original = Files.readString(file.toPath());
        String updated = original;
        for (String id : ITEM_IDS) {
            String name = normalItemName(id);
            String key = "items." + id + ".display-name";
            String previous = config.getString(key);
            if (!("<#B66DFF>" + name.toUpperCase(Locale.ROOT) + "</#B66DFF>").equals(previous)
                && !("<#B66DFF>" + name + "</#B66DFF>").equals(previous)) continue;
            String replacement = "<bold><gradient:#D8A6FF:#8B3DDB>" + name + "</gradient></bold>";
            // Replace only the default scalar, leaving comments and all custom settings intact.
            String next = updated.replace(previous, replacement);
            if (!next.equals(updated)) { config.set(key, replacement); updated = next; }
        }
        if (!updated.equals(original)) {
            Path backup = file.toPath().resolveSibling("custom_items.yml.before-gradient-names.bak");
            if (!Files.exists(backup)) Files.copy(file.toPath(), backup);
            Path temporary = Files.createTempFile(file.toPath().getParent(), "custom-item-names-", ".tmp");
            try {
                Files.writeString(temporary, updated);
                Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary); }
        }
    }

    private static void migrateDefaultPickaxeLore(File file, YamlConfiguration config) throws Exception {
        Map<String, String> replacements = Map.of(
            "<#C58AFF>› Mines a {width}x{height} area</#C58AFF>",
            "<#C58AFF>› Mines a {width}x{height}x{depth} area</#C58AFF>",
            "<#C58AFF>› Breaks all blocks in a {width}x{height}x{depth} area</#C58AFF>",
            "<#C58AFF>› Mines a {width}x{height}x{depth} area</#C58AFF>"
        );
        String path = "items.amethyst_pickaxe.lore";
        List<String> lore = new ArrayList<>(config.getStringList(path));
        boolean hasDefaultToMigrate = lore.stream().anyMatch(replacements::containsKey);
        if (!hasDefaultToMigrate) return;
        String original = Files.readString(file.toPath());
        String updated = original;
        for (var replacement : replacements.entrySet()) updated = updated.replace(replacement.getKey(), replacement.getValue());
        if (updated.equals(original)) return;
        lore.replaceAll(line -> replacements.getOrDefault(line, line));
        config.set(path, lore);
        Path backup = file.toPath().resolveSibling("custom_items.yml.before-simple-pickaxe-lore.bak");
        if (!Files.exists(backup)) Files.copy(file.toPath(), backup);
        Path temporary = Files.createTempFile(file.toPath().getParent(), "custom-item-pickaxe-cube-", ".tmp");
        try {
            Files.writeString(temporary, updated);
            Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static boolean mergeMissingDefaults(ConfigurationSection target, ConfigurationSection defaults) {
        boolean changed = false;
        for (String key : defaults.getKeys(false)) {
            ConfigurationSection defaultSection = defaults.getConfigurationSection(key);
            ConfigurationSection targetSection = target.getConfigurationSection(key);
            if (defaultSection != null) {
                if (targetSection == null && target.contains(key)) continue;
                if (targetSection == null) targetSection = target.createSection(key);
                changed |= mergeMissingDefaults(targetSection, defaultSection);
            } else if (!target.contains(key)) {
                target.set(key, defaults.get(key));
                changed = true;
            }
        }
        return changed;
    }

    public boolean enabled() {
        return plugin.getConfig().getBoolean("modules.custom-items.enabled", true);
    }

    public List<String> itemIds() {
        return ITEM_IDS.stream().filter(this::itemEnabled).toList();
    }

    public String resolveItemId(String text) {
        if (text == null) return null;
        String normalized = text.toLowerCase(Locale.ROOT).replace('-', '_');
        if (normalized.equals("pickaxe")) normalized = "amethyst_pickaxe";
        if (normalized.equals("sword")) normalized = "amethyst_sword";
        if (normalized.equals("hoe")) normalized = "amethyst_hoe";
        if (normalized.equals("elytra")) normalized = "amethyst_elytra";
        return itemEnabled(normalized) ? normalized : null;
    }

    public void openMenu(Player player) {
        if (!enabled()) { messages.send(player, "module-disabled"); return; }
        List<String> enabledItems = itemIds();
        if (enabledItems.isEmpty()) { messages.send(player, "custom-items.menu-disabled"); return; }

        String title = itemsConfig.getString("menu.title", "<bold><#B26CFF>Amethyst Armory</#B26CFF></bold>");
        CustomItemsMenu holder = new CustomItemsMenu();
        Inventory inventory = Bukkit.createInventory(holder, 27, parse(title));
        holder.inventory = inventory;
        Set<Integer> usedSlots = new HashSet<>();
        int[] fallbackSlots = {10, 12, 14, 16};
        for (int index = 0; index < enabledItems.size(); index++) {
            String id = enabledItems.get(index);
            int slot = itemsConfig.getInt("menu.slots." + id, fallbackSlots[index]);
            if (slot < 0 || slot >= inventory.getSize() || !usedSlots.add(slot)) {
                slot = fallbackSlots[index];
                while (!usedSlots.add(slot) && slot < inventory.getSize() - 1) slot++;
            }
            ItemStack stack = createItem(id, true);
            if (stack != null) {
                inventory.setItem(slot, stack);
                holder.itemSlots.put(slot, id);
            }
        }
        player.openInventory(inventory);
    }

    public boolean give(Player recipient, String id) {
        if (!enabled() || !itemEnabled(id)) return false;
        ItemStack item = createItem(id, false);
        if (item == null) return false;
        Map<Integer, ItemStack> overflow = recipient.getInventory().addItem(item);
        if (!overflow.isEmpty()) {
            overflow.values().forEach(stack -> recipient.getWorld().dropItemNaturally(recipient.getLocation(), stack));
            messages.send(recipient, "custom-items.inventory-full", Map.of("item", itemName(id)));
        } else messages.send(recipient, "custom-items.received", Map.of("item", itemName(id)));
        return true;
    }

    public Component itemName(String id) {
        return parse(itemsConfig.getString("items." + id + ".display-name", id))
            .decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        refreshPackAwareModels(event.getPlayer());
    }

    private void refreshPackAwareModels(Player player) {
        for (ItemStack item : player.getInventory().getContents()) refreshPackAwareModel(item);
        for (ItemStack item : player.getEnderChest().getContents()) refreshPackAwareModel(item);
    }

    private void refreshPackAwareModel(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return;
        ItemMeta meta = item.getItemMeta();
        String id = meta.getPersistentDataContainer().get(itemIdKey, PersistentDataType.STRING);
        // Most inventory items do not have this plugin's custom-item tag. List.of(...)
        // rejects null in contains(), so handle the normal untagged case explicitly.
        if (id == null || !ITEM_IDS.contains(id)) return;
        ConfigurationSection itemConfig = itemsConfig.getConfigurationSection("items." + id);
        Material material = itemConfig == null ? null : Material.matchMaterial(itemConfig.getString("material", ""));
        NamespacedKey modelKey = itemConfig == null ? null : NamespacedKey.fromString(itemConfig.getString("item-model", ""));
        if (material == null || modelKey == null || item.getType() != material) return;
        applyPackAwareModel(meta, id, material);
        if (id.equals("amethyst_elytra")) AmethystElytraController.appearance(meta,
            meta.getPersistentDataContainer().getOrDefault(new NamespacedKey(plugin, "elytra_broken"), PersistentDataType.BYTE, (byte) 0) == 1);
        refreshPreviousDefaultLore(meta, id, itemConfig);
        if (id.equals("amethyst_pickaxe")) {
            List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
            appendCombatWarning(lore, itemConfig);
            meta.lore(lore);
        }
        if (meta.hasDisplayName() && isDefaultItemName(meta.displayName(), id)) meta.displayName(itemName(id));
        if (meta.hasItemName() && isDefaultItemName(meta.itemName(), id)) meta.itemName(itemName(id));
        if (meta.lore() != null) meta.lore(meta.lore().stream().map(CustomItemsModule::withoutBold).toList());
        item.setItemMeta(meta);
    }

    private static boolean isDefaultItemName(Component name, String id) {
        return name != null && PlainTextComponentSerializer.plainText().serialize(name)
            .equalsIgnoreCase(normalItemName(id));
    }

    private static void refreshPreviousDefaultLore(ItemMeta meta, String id, ConfigurationSection config) {
        List<Component> existing = meta.lore();
        if (existing == null) return;
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        List<List<String>> candidates = new ArrayList<>();
        candidates.add(PREVIOUS_DEFAULT_LORE.getOrDefault(id, List.of()));
        if (id.equals("amethyst_elytra")) candidates.add(PREVIOUS_ALTITUDE_ELYTRA_LORE);
        if (id.equals("amethyst_pickaxe")) {
            candidates.add(List.of("<#C58AFF>Drill</#C58AFF>", "<#C58AFF>› Mines a {width}x{height} area</#C58AFF>"));
            candidates.add(List.of("<#C58AFF>Drill</#C58AFF>", "<#C58AFF>› Mines a {width}x{height}x{depth} area</#C58AFF>"));
            candidates.add(List.of("<#C58AFF>Drill</#C58AFF>", "<#C58AFF>› Breaks all blocks in a {width}x{height}x{depth} area</#C58AFF>"));
        }
        candidates.add(config.getStringList("lore"));
        for (List<String> candidate : candidates) {
            List<Component> previous = abilityLore(config, candidate);
            if (previous.isEmpty() || existing.size() < previous.size()) continue;
            boolean matches = true;
            for (int index = 0; index < previous.size(); index++) {
                if (!plain.serialize(existing.get(index)).equals(plain.serialize(previous.get(index)))) {
                    matches = false;
                    break;
                }
            }
            if (!matches) continue;
            List<Component> updated = new ArrayList<>(abilityLore(config, config.getStringList("lore")));
            updated.addAll(existing.subList(previous.size(), existing.size()));
            meta.lore(updated);
            return;
        }
    }

    private static List<Component> abilityLore(ConfigurationSection config, List<String> lines) {
        List<Component> lore = new ArrayList<>(lines.size());
        for (String line : lines) {
            lore.add(itemText(line.replace("{width}", Integer.toString(oddSize(config.getInt("drill.width", 3))))
                .replace("{height}", Integer.toString(oddSize(config.getInt("drill.height", 3))))
                .replace("{depth}", Integer.toString(oddSize(config.getInt("drill.depth", 3))))
                .replace("{bonus_percent}", Integer.toString(config.getInt("hunter.bonus-drop-percent", 100)))
                .replace("{radius}", Integer.toString(config.getInt("brittle.player-radius", 200)))
                .replace("{minimum_y}", Integer.toString(config.getInt("brittle.minimum-opponent-y", 60)))));
        }
        return lore;
    }

    private static void appendCombatWarning(List<Component> lore, ConfigurationSection config) {
        String text = config.getString("combat-warning", "");
        if (text.isBlank()) return;
        Component warning = itemText(text);
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        String warningText = plain.serialize(warning);
        // Refreshes must not duplicate the footer on existing items.
        lore.removeIf(line -> plain.serialize(line).equals(warningText));
        while (!lore.isEmpty() && plain.serialize(lore.getLast()).isBlank()) lore.removeLast();
        if (!lore.isEmpty()) lore.add(Component.empty());
        lore.add(warning);
    }

    private static void applyPackAwareModel(ItemMeta meta, String id, Material material) {
        String vanillaModel = material.name().toLowerCase(Locale.ROOT);
        meta.setItemModel(NamespacedKey.minecraft(vanillaModel));
        CustomModelDataComponent modelData = meta.getCustomModelDataComponent();
        modelData.setStrings(List.of("strafesmpcore:custom_item/" + id));
        meta.setCustomModelDataComponent(modelData);
    }

    private static Component itemText(String text) {
        return withoutBold(parse(text)).decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    private static Component withoutBold(Component component) {
        return component.decoration(TextDecoration.BOLD, TextDecoration.State.FALSE)
            .children(component.children().stream().map(CustomItemsModule::withoutBold).toList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrillBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        if (!enabled() || player.getGameMode() != GameMode.SURVIVAL || drillInProgress.contains(playerId)) return;
        ItemStack tool = player.getInventory().getItemInMainHand();
        if (!isCustomItem(tool, "amethyst_pickaxe") || inCombat(player)) return;
        int width = oddSize(itemsConfig.getInt("items.amethyst_pickaxe.drill.width", 3));
        int height = oddSize(itemsConfig.getInt("items.amethyst_pickaxe.drill.height", 3));
        int depth = oddSize(itemsConfig.getInt("items.amethyst_pickaxe.drill.depth", 3));
        Block center = event.getBlock();
        if (!drillBreakable(center)) return;
        World world = center.getWorld();
        UUID worldId = world.getUID();

        Bukkit.getScheduler().runTask(plugin, () -> {
            // Recheck the original event after all protection listeners have finished.
            if (event.isCancelled() || !plugin.isEnabled() || !player.isOnline() || !enabled() || player.getGameMode() != GameMode.SURVIVAL
                || !player.getWorld().getUID().equals(worldId)
                || !isCustomItem(player.getInventory().getItemInMainHand(), "amethyst_pickaxe") || inCombat(player)) return;

            int halfWidth = width / 2;
            int halfHeight = height / 2;
            int halfDepth = depth / 2;
            drillInProgress.add(playerId);
            try {
                for (int dx = -halfWidth; dx <= halfWidth; dx++) {
                    for (int dy = -halfHeight; dy <= halfHeight; dy++) {
                        for (int dz = -halfDepth; dz <= halfDepth; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) continue;
                            if (!player.isOnline() || player.getGameMode() != GameMode.SURVIVAL
                                || !player.getWorld().getUID().equals(worldId)
                                || !isCustomItem(player.getInventory().getItemInMainHand(), "amethyst_pickaxe")) return;
                            int x = center.getX() + dx, y = center.getY() + dy, z = center.getZ() + dz;
                            if (y < world.getMinHeight() || y >= world.getMaxHeight() || !world.isChunkLoaded(x >> 4, z >> 4)) continue;
                            Block target = world.getBlockAt(x, y, z);
                            if (!drillBreakable(target)) continue;
                            // Every target gets its own cancellable BlockBreakEvent. Never bypass
                            // region/claim checks with breakNaturally(), direct drops or setType(AIR).
                            player.breakBlock(target);
                        }
                    }
                }
            } finally {
                drillInProgress.remove(playerId);
            }
        });
    }

    private static boolean drillBreakable(Block block) {
        Material material = block.getType();
        // Forced player breaks do not enforce vanilla hardness. Negative hardness
        // means unbreakable (bedrock, barriers, portal blocks, etc.). Liquids are not mineable.
        return !material.isAir() && !block.isLiquid() && material.getHardness() >= 0;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCropBreak(BlockBreakEvent event) {
        if (!enabled() || event.getPlayer().getGameMode() != GameMode.SURVIVAL
            || !isCustomItem(event.getPlayer().getInventory().getItemInMainHand(), "amethyst_hoe")) return;
        Block cropBlock = event.getBlock();
        Material crop = cropBlock.getType();
        BlockState state = cropBlock.getState();
        if (!REPLANT_CROPS.contains(crop) || !(state.getBlockData() instanceof Ageable ageable)
            || ageable.getAge() != ageable.getMaximumAge()) return;
        Player player = event.getPlayer();

        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!plugin.isEnabled() || !enabled() || !player.isOnline() || cropBlock.getType() != Material.AIR) return;
            Material soil = cropBlock.getRelative(0, -1, 0).getType();
            if (crop == Material.NETHER_WART ? soil != Material.SOUL_SAND : soil != Material.FARMLAND) return;
            if (itemsConfig.getBoolean("items.amethyst_hoe.replant.consume-seed", false) && !consumeSeed(player, crop)) return;
            cropBlock.setType(crop);
            if (cropBlock.getBlockData() instanceof Ageable replanted) {
                replanted.setAge(0);
                cropBlock.setBlockData(replanted, false);
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHunterDrops(EntityDeathEvent event) {
        if (!enabled() || !(event.getEntity() instanceof Monster monster)) return;
        Player killer = event.getEntity().getKiller();
        if (killer == null || !isCustomItem(killer.getInventory().getItemInMainHand(), "amethyst_sword")) return;
        int percent = Math.max(0, Math.min(1000, itemsConfig.getInt("items.amethyst_sword.hunter.bonus-drop-percent", 100)));
        if (percent == 0) return;
        LootTable lootTable = monster.getLootTable();
        if (lootTable == null) return;

        int rolls = percent / 100;
        if (percent % 100 > 0 && ThreadLocalRandom.current().nextInt(100) < percent % 100) rolls++;
        if (rolls == 0) return;
        try {
            var luckAttribute = killer.getAttribute(Registry.ATTRIBUTE.get(NamespacedKey.minecraft("luck")));
            float luck = luckAttribute == null ? 0.0f : (float) luckAttribute.getValue();
            LootContext context = new LootContext.Builder(event.getEntity().getLocation())
                .lootedEntity(event.getEntity())
                .killer(killer)
                .luck(luck)
                .build();
            for (int roll = 0; roll < rolls; roll++) {
                for (ItemStack bonusDrop : lootTable.populateLoot(ThreadLocalRandom.current(), context)) {
                    if (bonusDrop != null && !bonusDrop.getType().isAir() && bonusDrop.getAmount() > 0) {
                        event.getDrops().add(bonusDrop.clone());
                    }
                }
            }
        } catch (RuntimeException error) {
            if (warnedLootTables.add(lootTable.getKey().toString())) {
                plugin.getLogger().log(Level.WARNING, "Could not reroll mob loot table " + lootTable.getKey()
                    + " for the Amethyst Sword; this loot table will use the monster's normal drops only.", error);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAmethystSwordKill(EntityDeathEvent event) {
        if (!enabled() || !itemsConfig.getBoolean("items.amethyst_sword.kill-effect.enabled", true)) return;
        Player killer = event.getEntity().getKiller();
        if (killer == null || !isCustomItem(killer.getInventory().getItemInMainHand(), "amethyst_sword")) return;
        if (!(event.getEntity().getLastDamageCause() instanceof EntityDamageByEntityEvent damage)
            || !killer.equals(damage.getDamager())
            || (damage.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                && damage.getCause() != EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK)) return;

        Location base = event.getEntity().getLocation().clone();
        World world = base.getWorld();
        if (world == null) return;
        double height = Math.min(1.8, Math.max(0.6, event.getEntity().getBoundingBox().getHeight()));
        Particle.DustOptions violet = new Particle.DustOptions(Color.fromRGB(166, 87, 235), 1.1f);
        Particle.DustOptions lavender = new Particle.DustOptions(Color.fromRGB(216, 166, 255), 1.1f);

        new BukkitRunnable() {
            private int tick;

            @Override
            public void run() {
                if (!plugin.isEnabled() || !enabled() || tick >= 12) {
                    cancel();
                    return;
                }
                double angle = tick * Math.PI / 3.0;
                double y = 0.15 + (tick / 12.0) * height;
                double radius = 0.45 * (1.0 - tick / 16.0);
                for (int strand = 0; strand < 2; strand++) {
                    double phase = angle + strand * Math.PI;
                    world.spawnParticle(Particle.DUST,
                        base.getX() + Math.cos(phase) * radius,
                        base.getY() + y,
                        base.getZ() + Math.sin(phase) * radius,
                        1, 0, 0, 0, 0, strand == 0 ? violet : lavender);
                }
                tick++;
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCombat(EntityDamageByEntityEvent event) {
        Player victim = event.getEntity() instanceof Player player ? player : null;
        Player attacker = event.getDamager() instanceof Player player ? player : null;
        if (event.getDamager() instanceof Projectile projectile && projectile.getShooter() instanceof Player player) attacker = player;
        if (victim == null || attacker == null || victim.equals(attacker)) return;
        long until = System.currentTimeMillis() + fallbackCombatMillis();
        recentCombat.put(victim.getUniqueId(), until);
        recentCombat.put(attacker.getUniqueId(), until);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMenuClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof CustomItemsMenu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !event.isLeftClick()
            || event.getRawSlot() < 0 || event.getRawSlot() >= event.getView().getTopInventory().getSize()) return;
        if (!player.hasPermission("strafesmpcore.admin")) {
            messages.send(player, "no-permission");
            player.closeInventory();
            return;
        }
        String id = menu.itemSlots.get(event.getRawSlot());
        if (id != null) give(player, id);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMenuDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof CustomItemsMenu)) return;
        if (event.getRawSlots().stream().anyMatch(slot -> slot < event.getView().getTopInventory().getSize())) event.setCancelled(true);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        recentCombat.remove(event.getPlayer().getUniqueId());
    }

    private ItemStack createItem(String id, boolean menuItem) {
        if (!itemEnabled(id)) return null;
        ConfigurationSection itemConfig = itemsConfig.getConfigurationSection("items." + id);
        if (itemConfig == null || !itemConfig.getBoolean("enabled", false)) return null;
        Material material = Material.matchMaterial(itemConfig.getString("material", ""));
        if (material == null || !material.isItem()) return null;
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(itemName(id));
        if (id.equals("amethyst_elytra")) AmethystElytraController.appearance(meta, false);
        List<Component> lore = abilityLore(itemConfig, itemConfig.getStringList("lore"));
        int customModelData = itemConfig.getInt("custom-model-data", 0);
        if (customModelData > 0) meta.setCustomModelData(customModelData);
        String model = itemConfig.getString("item-model", "");
        NamespacedKey modelKey = NamespacedKey.fromString(model);
        if (modelKey != null) applyPackAwareModel(meta, id, material);
        meta.getPersistentDataContainer().set(itemIdKey, PersistentDataType.STRING, id);
        ConfigurationSection enchants = itemConfig.getConfigurationSection("enchants");
        List<Component> enchantLore = new ArrayList<>();
        if (enchants != null) {
            for (String rawName : enchants.getKeys(false)) {
                NamespacedKey enchantmentKey = NamespacedKey.fromString("minecraft:" + rawName.toLowerCase(Locale.ROOT).replace('-', '_'));
                Enchantment enchantment = enchantmentKey == null ? null : Registry.ENCHANTMENT.get(enchantmentKey);
                if (enchantment == null) {
                    plugin.getLogger().warning("Unknown enchantment '" + rawName + "' in custom_items.yml for " + id);
                    continue;
                }
                int level = enchants.getInt(rawName, 1);
                if (level > 0) {
                    int appliedLevel = Math.min(255, level);
                    meta.addEnchant(enchantment, appliedLevel, true);
                    Component enchantLine = Component.translatable(enchantment).color(NamedTextColor.GOLD);
                    if (appliedLevel > 1) enchantLine = enchantLine.append(Component.text(" " + toRoman(appliedLevel), NamedTextColor.GOLD));
                    enchantLore.add(enchantLine.decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE));
                }
            }
        }
        if (!enchantLore.isEmpty()) {
            meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            lore.add(Component.empty());
            lore.add(itemText("<gray>Enchantments:</gray>"));
            lore.addAll(enchantLore);
        }
        if (menuItem) {
            lore.add(Component.empty());
            lore.add(itemText("<green>LEFT CLICK TO OBTAIN</green>"));
        }
        if (id.equals("amethyst_pickaxe")) appendCombatWarning(lore, itemConfig);
        meta.lore(lore);
        item.setItemMeta(meta);
        return item;
    }

    private static String toRoman(int number) {
        if (number > 3999) return Integer.toString(number);
        int[] values = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
        String[] numerals = {"M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I"};
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < values.length; index++) {
            while (number >= values[index]) {
                result.append(numerals[index]);
                number -= values[index];
            }
        }
        return result.toString();
    }

    private boolean isCustomItem(ItemStack stack, String expectedId) {
        if (expectedId.equals("amethyst_elytra")) return amethystElytraMeta(stack) != null;
        if (!enabled() || !itemEnabled(expectedId) || stack == null || stack.getType().isAir()) return false;
        ConfigurationSection config = itemsConfig.getConfigurationSection("items." + expectedId);
        Material configuredMaterial = config == null ? null : Material.matchMaterial(config.getString("material", ""));
        if (configuredMaterial == null || stack.getType() != configuredMaterial) return false;
        int requiredModelData = config.getInt("custom-model-data", 0);
        if (!stack.hasItemMeta()) return false;
        ItemMeta meta = stack.getItemMeta();
        if (requiredModelData > 0 && (!meta.hasCustomModelData()
            || meta.getCustomModelData() != requiredModelData)) return false;
        String marker = meta.getPersistentDataContainer().get(itemIdKey, PersistentDataType.STRING);
        return marker != null ? marker.equals(expectedId) : requiredModelData > 0;
    }

    private ItemMeta amethystElytraMeta(ItemStack stack) {
        ElytraIdentity identity = elytraIdentity;
        if (stack == null || stack.getType().isAir() || stack.getType() != identity.material()
            || !identity.enabled() || !enabled() || !stack.hasItemMeta()) return null;
        ItemMeta meta = stack.getItemMeta();
        if (identity.modelData() > 0 && (!meta.hasCustomModelData()
            || meta.getCustomModelData() != identity.modelData())) return null;
        return "amethyst_elytra".equals(meta.getPersistentDataContainer().get(itemIdKey, PersistentDataType.STRING)) ? meta : null;
    }

    private boolean itemEnabled(String id) {
        return ITEM_IDS.contains(id) && enabled() && itemsConfig.getBoolean("items." + id + ".enabled", false);
    }

    private boolean inCombat(Player player) {
        Boolean managerState = pvpManagerCombat(player);
        if (managerState != null) return managerState;
        Long until = recentCombat.get(player.getUniqueId());
        if (until == null) return false;
        if (until <= System.currentTimeMillis()) {
            recentCombat.remove(player.getUniqueId());
            return false;
        }
        return true;
    }

    /** Reads PvPManager's public API reflectively, so the plugin remains loadable without that soft dependency. */
    private Boolean pvpManagerCombat(Player player) {
        Plugin pvpManager = Bukkit.getPluginManager().getPlugin("PvPManager");
        if (pvpManager == null || !pvpManager.isEnabled()) {
            if (pvpManagerDependency != null) resetPvpManagerCache(null);
            return null;
        }
        if (pvpManager != pvpManagerDependency) resetPvpManagerCache(pvpManager);
        if (pvpManagerApiFailed) return null;
        try {
            if (pvpManagerGetter == null) pvpManagerGetter = pvpManager.getClass().getMethod("getPlayerManager");
            Object manager = pvpManagerGetter.invoke(pvpManager);
            if (pvpPlayerGetter == null || pvpPlayerManagerClass != manager.getClass()) {
                pvpPlayerGetter = null;
                for (Method method : manager.getClass().getMethods()) {
                    if (!method.getName().equals("get") || method.getParameterCount() != 1) continue;
                    if (method.getParameterTypes()[0].isAssignableFrom(Player.class)) { pvpPlayerGetter = method; break; }
                }
                if (pvpPlayerGetter == null) throw new NoSuchMethodException("PlayerManager#get(Player)");
                pvpPlayerManagerClass = manager.getClass();
            }
            Object combatPlayer = pvpPlayerGetter.invoke(manager, player);
            if (combatPlayer == null) return false;
            if (pvpCombatCheck == null || pvpCombatClass != combatPlayer.getClass()) {
                pvpCombatCheck = combatPlayer.getClass().getMethod("isInCombat");
                pvpCombatClass = combatPlayer.getClass();
            }
            return (Boolean) pvpCombatCheck.invoke(combatPlayer);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            pvpManagerApiFailed = true;
            if (!pvpFailureLogged) {
                pvpFailureLogged = true;
                plugin.getLogger().log(Level.WARNING, "Could not read PvPManager's combat state; using the configured recent-damage fallback.", error);
            }
            return null;
        }
    }

    private void resetPvpManagerCache(Plugin dependency) {
        pvpManagerDependency = dependency;
        pvpManagerGetter = pvpPlayerGetter = pvpCombatCheck = null;
        pvpPlayerManagerClass = pvpCombatClass = null;
        pvpManagerApiFailed = false;
        pvpFailureLogged = false;
    }

    @EventHandler
    public void dependencyDisabled(PluginDisableEvent event) {
        if (event.getPlugin() == pvpManagerDependency) resetPvpManagerCache(null);
    }

    private long fallbackCombatMillis() {
        return Math.max(1, itemsConfig.getLong("pvpmanager.fallback-combat-seconds", 15)) * 1000L;
    }

    private void importOraxenAssets() {
        if (!enabled()) return;
        Plugin oraxen = Bukkit.getPluginManager().getPlugin("Oraxen");
        if (oraxen == null || !oraxen.isEnabled()) {
            plugin.getLogger().fine("Oraxen is not installed; amethyst item models must be provided by the server resource pack.");
            return;
        }
        Path assets = oraxen.getDataFolder().toPath().resolve("pack").resolve("assets");
        int copied = 0;
        try {
            for (Map.Entry<String, String> asset : PACK_FILES.entrySet()) {
                Path destination = assets.resolve(asset.getValue());
                Files.createDirectories(destination.getParent());
                try (InputStream stream = plugin.getResource(asset.getKey())) {
                    if (stream == null) throw new IllegalStateException("Missing packaged custom item asset " + asset.getKey());
                    Files.copy(stream, destination, StandardCopyOption.REPLACE_EXISTING);
                    copied++;
                }
            }
            copied += installVanillaItemModelDefinitions(assets);
        } catch (Exception error) {
            plugin.getLogger().log(Level.WARNING, "Could not install custom item assets into Oraxen's pack folder.", error);
            return;
        }
        if (copied > 0) {
            int installedCount = copied;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!plugin.isEnabled() || !oraxen.isEnabled()) return;
                boolean success = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "oraxen reload pack");
                if (!success) {
                    plugin.getLogger().warning("Oraxen did not accept 'oraxen reload pack'; regenerate its pack once with /oraxen reload pack.");
                    return;
                }
                plugin.getLogger().info("Installed and regenerated " + installedCount + " amethyst custom item assets in Oraxen.");
                // Regenerating the pack does not update clients already connected to the server.
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (!plugin.isEnabled() || !oraxen.isEnabled()) return;
                    boolean sent = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "oraxen pack send @a");
                    if (!sent) plugin.getLogger().warning("Could not send the updated Oraxen pack automatically; run /oraxen pack send @a.");
                }, 20L);
            }, 20L);
        }
    }

    private int installVanillaItemModelDefinitions(Path assets) throws Exception {
        Map<String, List<JsonObject>> casesByMaterial = new LinkedHashMap<>();
        Map<String, String> fallbackByMaterial = new HashMap<>();
        for (String id : ITEM_IDS) {
            if (!itemEnabled(id)) continue;
            ConfigurationSection itemConfig = itemsConfig.getConfigurationSection("items." + id);
            Material material = Material.matchMaterial(itemConfig.getString("material", ""));
            NamespacedKey modelKey = NamespacedKey.fromString(itemConfig.getString("item-model", ""));
            if (material == null || modelKey == null) continue;

            String materialKey = material.name().toLowerCase(Locale.ROOT);
            String modelId = "strafesmpcore:custom_item/" + id;
            JsonObject model = new JsonObject();
            model.addProperty("type", "minecraft:model");
            model.addProperty("model", modelKey.getNamespace() + ":item/" + modelKey.getKey());
            if (id.equals("amethyst_elytra")) model = elytraModel(modelKey.getNamespace() + ":item/" + modelKey.getKey(),
                "strafesmpcore:item/amethyst_elytra_broken");
            JsonObject entry = new JsonObject();
            entry.addProperty("when", modelId);
            entry.add("model", model);
            casesByMaterial.computeIfAbsent(materialKey, ignored -> new ArrayList<>()).add(entry);
            fallbackByMaterial.put(materialKey, "minecraft:item/" + materialKey);
        }

        int written = 0;
        for (Map.Entry<String, List<JsonObject>> group : casesByMaterial.entrySet()) {
            Path definition = assets.resolve("minecraft/items/" + group.getKey() + ".json");
            Files.createDirectories(definition.getParent());
            JsonObject existing = Files.exists(definition)
                ? JsonParser.parseString(Files.readString(definition)).getAsJsonObject()
                : null;
            JsonObject merged = mergeItemModelCases(existing, group.getValue(), fallbackByMaterial.get(group.getKey()));
            if (existing == null && group.getKey().equals("elytra"))
                merged.getAsJsonObject("model").add("fallback", elytraModel("minecraft:item/elytra", "minecraft:item/elytra_broken"));
            Files.writeString(definition, new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(merged));
            written++;
        }
        return written;
    }

    private static JsonObject elytraModel(String normal, String broken) {
        JsonObject condition = new JsonObject();
        condition.addProperty("type", "minecraft:condition");
        condition.addProperty("property", "minecraft:broken");
        for (String branch : List.of("on_true", "on_false")) {
            JsonObject model = new JsonObject();
            model.addProperty("type", "minecraft:model");
            model.addProperty("model", branch.equals("on_true") ? broken : normal);
            condition.add(branch, model);
        }
        return condition;
    }

    public void close() { elytra.close(); resetPvpManagerCache(null); }

    private static JsonObject mergeItemModelCases(JsonObject existing, List<JsonObject> newCases, String vanillaFallback) {
        JsonObject definition = new JsonObject();
        JsonObject existingModel = null;
        boolean wrappedDefinition = existing != null && existing.has("model") && existing.get("model").isJsonObject();
        boolean legacyRootModel = existing != null && !wrappedDefinition;
        if (wrappedDefinition) {
            existingModel = existing.getAsJsonObject("model");
            for (Map.Entry<String, JsonElement> entry : existing.entrySet()) {
                if (!entry.getKey().equals("model")) definition.add(entry.getKey(), entry.getValue().deepCopy());
            }
        } else if (existing != null) {
            // Recover item definitions written by the previous injector, which placed the
            // item-model tree at the document root instead of under the required "model" key.
            existingModel = existing;
        }

        JsonObject modelDefinition;
        JsonArray cases;
        boolean canMerge = existingModel != null
            && "minecraft:select".equals(existingModel.has("type") ? existingModel.get("type").getAsString() : "")
            && "minecraft:custom_model_data".equals(existingModel.has("property") ? existingModel.get("property").getAsString() : "");

        if (canMerge) {
            modelDefinition = existingModel.deepCopy();
            if (legacyRootModel && modelDefinition.has("fallback") && modelDefinition.get("fallback").isJsonObject()) {
                JsonObject legacyFallback = modelDefinition.getAsJsonObject("fallback");
                if (!legacyFallback.has("type") && legacyFallback.has("model") && legacyFallback.get("model").isJsonObject()) {
                    modelDefinition.add("fallback", legacyFallback.get("model").deepCopy());
                }
            }
            cases = modelDefinition.has("cases") && modelDefinition.get("cases").isJsonArray()
                ? modelDefinition.getAsJsonArray("cases")
                : new JsonArray();
            JsonArray preserved = new JsonArray();
            for (JsonElement element : cases) {
                if (!isStrafeModelCase(element)) preserved.add(element);
            }
            cases = preserved;
        } else {
            modelDefinition = new JsonObject();
            modelDefinition.addProperty("type", "minecraft:select");
            modelDefinition.addProperty("property", "minecraft:custom_model_data");
            modelDefinition.addProperty("index", 0);
            cases = new JsonArray();
            JsonElement fallback = existingModel == null ? null : existingModel.deepCopy();
            modelDefinition.add("fallback", fallback == null ? vanillaModel(vanillaFallback) : fallback);
        }

        for (JsonObject newCase : newCases) cases.add(newCase);
        modelDefinition.add("cases", cases);
        if (!modelDefinition.has("fallback")) modelDefinition.add("fallback", vanillaModel(vanillaFallback));
        definition.add("model", modelDefinition);
        return definition;
    }

    private static boolean isStrafeModelCase(JsonElement element) {
        if (!element.isJsonObject()) return false;
        JsonElement when = element.getAsJsonObject().get("when");
        if (when == null) return false;
        if (when.isJsonPrimitive()) return when.getAsString().startsWith("strafesmpcore:custom_item/");
        if (when.isJsonArray()) {
            for (JsonElement value : when.getAsJsonArray()) {
                if (value.isJsonPrimitive() && value.getAsString().startsWith("strafesmpcore:custom_item/")) return true;
            }
        }
        return false;
    }

    private static JsonObject vanillaModel(String modelId) {
        JsonObject model = new JsonObject();
        model.addProperty("type", "minecraft:model");
        model.addProperty("model", modelId);
        return model;
    }

    private static boolean consumeSeed(Player player, Material crop) {
        Material seed = switch (crop) {
            case WHEAT -> Material.WHEAT_SEEDS;
            case CARROTS -> Material.CARROT;
            case POTATOES -> Material.POTATO;
            case BEETROOTS -> Material.BEETROOT_SEEDS;
            case NETHER_WART -> Material.NETHER_WART;
            default -> null;
        };
        if (seed == null) return false;
        ItemStack[] contents = player.getInventory().getStorageContents();
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack stack = contents[slot];
            if (stack == null || stack.getType() != seed) continue;
            if (stack.getAmount() <= 1) player.getInventory().setItem(slot, null);
            else {
                stack.setAmount(stack.getAmount() - 1);
                player.getInventory().setItem(slot, stack);
            }
            return true;
        }
        return false;
    }

    private static int oddSize(int value) {
        int bounded = Math.max(1, Math.min(5, value));
        return bounded % 2 == 0 ? Math.max(1, bounded - 1) : bounded;
    }

    private static Component parse(String input) {
        Matcher matcher = LEGACY_CODE.matcher(input);
        StringBuffer mini = new StringBuffer();
        while (matcher.find()) {
            String code = matcher.group(1).toLowerCase(Locale.ROOT);
            String tag = code.charAt(0) == '#' ? "<" + code + ">" : "<" + LEGACY_TAGS.getOrDefault(code.charAt(0), "reset") + ">";
            matcher.appendReplacement(mini, Matcher.quoteReplacement(tag));
        }
        matcher.appendTail(mini);
        return MINI_MESSAGE.deserialize(mini.toString());
    }

    private static final class CustomItemsMenu implements InventoryHolder {
        private Inventory inventory;
        private final Map<Integer, String> itemSlots = new LinkedHashMap<>();
        @Override public Inventory getInventory() { return inventory; }
    }
}
