package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodies;
import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordsConfig;
import cerberooz.cerberooz.strafeSMPCore.team.TeamBlacklist;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextReplacementConfig;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Configurable death messages with safe Adventure placeholders and moderated item tooltips. */
public final class DeathMessageModule implements Listener {
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Pattern LEGACY_CODE = Pattern.compile("(?i)[&§](?:[0-9a-fk-or]|#[0-9a-f]{6})");
    private static final String OLD_WORLD_BORDER_MESSAGE = "<red>%player% <gray>stayed outside the lines";
    private static final String WORLD_BORDER_MESSAGE = "<red>%player% <gray>was claimed by the battle border";
    private final JavaPlugin plugin;
    private final BlacklistWordsConfig blacklist;
    private volatile YamlConfiguration messages;
    private volatile boolean enabled;

    public DeathMessageModule(JavaPlugin plugin, BlacklistWordsConfig blacklist) throws Exception {
        this.plugin = plugin;
        this.blacklist = blacklist;
        File file = new File(plugin.getDataFolder(), "death_messages.yml");
        if (!file.exists()) plugin.saveResource("death_messages.yml", false);
        reload();
    }

    public void reload() throws Exception {
        YamlConfiguration loaded = new YamlConfiguration();
        File file = new File(plugin.getDataFolder(), "death_messages.yml");
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin, "death_messages.yml");
        migrateDefaultWorldBorderMessage(file);
        loaded.load(file);
        try (InputStream stream = plugin.getResource("death_messages.yml")) {
            if (stream == null) throw new IllegalStateException("Bundled death_messages.yml is missing");
            loaded.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8)));
        }
        messages = loaded;
        enabled = plugin.getConfig().getBoolean("modules.chat-functions.enabled", true)
            && plugin.getConfig().getBoolean("modules.chat-functions.death-messages.enabled",
                plugin.getConfig().getBoolean("modules.death-message.enabled", true));
    }

    private void migrateDefaultWorldBorderMessage(File file) throws IOException {
        if (!OLD_WORLD_BORDER_MESSAGE.equals(YamlConfiguration.loadConfiguration(file).getString("causes.world-border"))) return;
        String original = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        String oldLine = "  world-border: \"" + OLD_WORLD_BORDER_MESSAGE + "\"";
        String updated = original.replace(oldLine, "  world-border: \"" + WORLD_BORDER_MESSAGE + "\"");
        if (updated.equals(original)) return;

        Path root = plugin.getDataFolder().toPath();
        Path backup = root.resolve("config-backups").resolve(UUID.randomUUID().toString()).resolve("death_messages.yml");
        Files.createDirectories(backup.getParent());
        Files.copy(file.toPath(), backup, StandardCopyOption.COPY_ATTRIBUTES);
        Path temporary = Files.createTempFile(file.toPath().getParent(), "death_messages", ".upgrade.tmp");
        try {
            Files.writeString(temporary, updated, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        plugin.getLogger().info("Updated the default world-border death message; previous file backed up to " + backup);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        CombatBodies bodies = combatBodies();
        if (bodies != null && bodies.isApplyingDeath(victim.getUniqueId())) {
            event.deathMessage(null);
            return;
        }
        if (!enabled) return;
        try {
            event.deathMessage(formatDeath(victim.getName(), victim.getUniqueId(), event));
        } catch (RuntimeException error) {
            plugin.getLogger().warning("Could not render death message: " + error.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBodyDeath(EntityDeathEvent event) {
        CombatBodies bodies = combatBodies();
        if (bodies == null) return;
        LivingEntity victim = event.getEntity();
        String owner = bodies.dyingBodyOwner(victim);
        if (owner == null || !Boolean.TRUE.equals(victim.getWorld().getGameRuleValue(GameRules.SHOW_DEATH_MESSAGES))) return;
        try {
            Component message = enabled ? formatDeath(owner, null, event) : fallbackBodyDeath(owner, event);
            if (message != null) Bukkit.broadcast(message);
        } catch (RuntimeException error) {
            plugin.getLogger().warning("Could not render combat body death message: " + error.getMessage());
        }
    }

    private CombatBodies combatBodies() {
        return plugin instanceof StrafeSMPCore core ? core.getCombatBodies() : null;
    }

    private Component formatDeath(String playerName, UUID playerId, EntityDeathEvent event) {
        LivingEntity victim = event.getEntity();
        Entity attacker = attacker(event);
        DamageCause cause = victim.getLastDamageCause() == null ? DamageCause.CUSTOM : victim.getLastDamageCause().getCause();
        Component item = Component.empty();
        String key;
        if (attacker instanceof Player killer && !killer.getUniqueId().equals(playerId)) {
            ItemStack held = killer.getInventory().getItemInMainHand();
            key = held.isEmpty() ? "pvp-unarmed" : "pvp-item";
            if (!held.isEmpty()) item = itemComponent(held);
        } else if (attacker != null && isEntityAttack(cause)) {
            key = "mob";
        } else {
            key = "causes." + cause.name().toLowerCase(Locale.ROOT).replace('_', '-');
            if (!messages.contains(key)) key = "unknown";
        }
        String template = messages.getString(key, messages.getString("unknown", "%player% died"));
        if (template == null || template.isEmpty()) return null;
        Map<String, Component> values = Map.of(
            "player", Component.text(playerName),
            "killer", attacker == null ? Component.empty() : Component.text(attacker.getName()),
            "item", item,
            "world", Component.text(victim.getWorld().getName()),
            "cause", Component.text(cause.name().toLowerCase(Locale.ROOT).replace('_', ' ')));
        // Apply the replacement to existing server templates as well as new defaults.
        template = template.replace("<gold>☠ </gold>", "<red>[x]</red> ")
            .replace("☠️", "[x]").replace("☠", "[x]");
        if (key.equals("pvp-item") || key.equals("pvp-unarmed"))
            template = template.replace("%player% slain by", "%player% was slain by");
        return render(template, values);
    }

    private static Component fallbackBodyDeath(String owner, EntityDeathEvent event) {
        Entity attacker = attacker(event);
        Component victim = Component.text(owner);
        return attacker instanceof Player
            ? Component.translatable("death.attack.player", victim, Component.text(attacker.getName()))
            : Component.translatable("death.attack.generic", victim);
    }

    private static Entity attacker(EntityDeathEvent event) {
        Entity causing = event.getDamageSource().getCausingEntity();
        return causing != null ? causing : event.getDamageSource().getDirectEntity();
    }

    private static boolean isEntityAttack(DamageCause cause) {
        return cause == DamageCause.ENTITY_ATTACK || cause == DamageCause.ENTITY_SWEEP_ATTACK
            || cause == DamageCause.PROJECTILE || cause == DamageCause.ENTITY_EXPLOSION
            || cause == DamageCause.SONIC_BOOM;
    }

    private Component itemComponent(ItemStack held) {
        ItemStack safe = held.clone();
        ItemMeta meta = safe.getItemMeta();
        // itemName() returns Component.empty() when absent, so a null check is not a presence check.
        boolean hasExplicitName = meta != null && (meta.hasCustomName() || meta.hasItemName());
        if (meta != null) {
            if (meta.hasCustomName()) meta.customName(redact(meta.customName()));
            if (meta.hasItemName()) meta.itemName(redact(meta.itemName()));
            if (meta.lore() != null) meta.lore(meta.lore().stream().map(this::redact).toList());
            safe.setItemMeta(meta);
        }
        Component name = safe.effectiveName();
        boolean blankName = PLAIN.serialize(name).isBlank();
        if (blankName) {
            String fallback = Arrays.stream(safe.getType().name().toLowerCase(Locale.ROOT).split("_"))
                .map(word -> Character.toUpperCase(word.charAt(0)) + word.substring(1))
                .collect(Collectors.joining(" "));
            name = Component.translatable(safe.translationKey()).fallback(fallback);
        }
        name = redact(name);
        // Give the hover clone a visible title even for unnamed or blank-named items.
        // The weapon in the player's inventory is never renamed.
        if ((!hasExplicitName || blankName) && meta != null) {
            meta.customName(name.decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE));
            safe.setItemMeta(meta);
        }
        return name.colorIfAbsent(NamedTextColor.AQUA)
            .decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE)
            .hoverEvent(safe.asHoverEvent());
    }

    private Component redact(Component input) {
        List<String> rules = blacklist.names();
        if (rules.isEmpty() || !TeamBlacklist.blocks(PLAIN.serialize(input), rules)) return input;
        Component result = input;
        for (String rule : rules) {
            Pattern pattern = patternFor(rule);
            if (pattern == null) continue;
            result = result.replaceText(TextReplacementConfig.builder().match(pattern)
                .replacement((match, builder) -> Component.text("█".repeat(Math.max(1, match.group().length()))).decorate(TextDecoration.OBFUSCATED))
                .build());
        }
        // The team blacklist also recognizes words split across styling or punctuation.
        // In that case redact the entire line so the original cannot leak in a hover tooltip.
        if (TeamBlacklist.blocks(PLAIN.serialize(result), rules)) {
            return Component.text("█".repeat(Math.max(1, Math.min(PLAIN.serialize(input).length(), 64)))).decorate(TextDecoration.OBFUSCATED);
        }
        return result;
    }

    private static Pattern patternFor(String entry) {
        if (entry == null || entry.isBlank()) return null;
        String rule = entry.trim().toLowerCase(Locale.ROOT);
        boolean wholeWord = rule.startsWith("=");
        if (wholeWord) rule = rule.substring(1);
        rule = rule.replaceAll("[^a-z0-9]", "");
        if (rule.isEmpty()) return null;
        List<String> letters = new ArrayList<>();
        for (char letter : rule.toCharArray()) {
            letters.add((switch (letter) {
                case 'a', '4' -> "[a4@]";
                case 'b', '8' -> "[b8]";
                case 'e', '3' -> "[e3]";
                case 'g', '6', '9' -> "[g69]";
                case 'i', '1' -> "[i1!]";
                case 'o', '0' -> "[o0]";
                case 's', '5' -> "[s5$]";
                case 't', '7' -> "[t7]";
                case 'z', '2' -> "[z2]";
                default -> Pattern.quote(String.valueOf(letter));
            }) + "+");
        }
        String expression = String.join("[^a-z0-9]*", letters);
        if (wholeWord) expression = "(?<![a-z0-9])" + expression + "(?![a-z0-9])";
        return Pattern.compile(expression, Pattern.CASE_INSENSITIVE);
    }

    private static Component render(String template, Map<String, Component> values) {
        if (LEGACY_CODE.matcher(template).find()) {
            Component result = LEGACY.deserialize(template.replace('§', '&'));
            for (Map.Entry<String, Component> entry : values.entrySet()) {
                result = result.replaceText(TextReplacementConfig.builder()
                    .matchLiteral("%" + entry.getKey() + "%").replacement(entry.getValue()).build());
            }
            return result;
        }
        TagResolver.Builder tags = TagResolver.builder();
        String resolved = template;
        int index = 0;
        for (Map.Entry<String, Component> entry : values.entrySet()) {
            String tag = "strafe_death_" + index++;
            resolved = resolved.replace("%" + entry.getKey() + "%", "<" + tag + ">");
            tags.resolver(Placeholder.component(tag, entry.getValue()));
        }
        return MINI_MESSAGE.deserialize(resolved, tags.build());
    }
}
