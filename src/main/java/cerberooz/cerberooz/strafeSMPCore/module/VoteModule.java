package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.VoteEventJournal;
import cerberooz.cerberooz.strafeSMPCore.storage.VoteStreakStore;
import com.bencodez.votingplugin.VotingPluginMain;
import com.bencodez.votingplugin.events.PlayerPostVoteEvent;
import com.bencodez.votingplugin.user.VotingPluginUser;
import com.bencodez.votingplugin.votesites.VoteSite;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.logging.Level;

/** VotingPlugin link menus and a persistent, idempotent vote streak reward track. */
public final class VoteModule implements Listener {
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final int GUI_SIZE = 54;
    private static final int MAX_STAGES = 30;
    private static final int STREAK_BACK_SLOT = 49;
    private static final int SITE_GUI_SIZE = 45;
    // Keep the existing site order, moving the final two candles above the other rows.
    private static final int[] SITE_SLOTS = {10, 12, 14, 16, 20, 22, 24, 28, 30, 32, 34, 2, 6};
    private static final int SITE_PAGE_CAPACITY = SITE_SLOTS.length;
    private static final int SITE_PREVIOUS_SLOT = 38;
    private static final int SITE_INFO_SLOT = 40;
    private static final int SITE_BACK_SLOT = 44;
    private static final int SITE_NEXT_SLOT = 42;
    private static final String LEGACY_SITE_TITLE_PREFIX = "\uEA08\uEB04\uEA09";
    private static final String SITE_TITLE = "<white><bold>ꜱᴛʀᴀꜰᴇ</bold><aqua><bold>ᴍ</bold></aqua><white><bold>ᴄ</bold></white> <dark_gray>»</dark_gray> <aqua>ᴠᴏᴛᴇ</aqua>";
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Set<String> VALID_STAGE_TYPES = Set.of("NORMAL", "MILESTONE");
    private static final Map<String, String> DEFAULT_REWARD_COLORS = Map.of(
        "<gray>$10,000</gray>", "<green>$10,000</green>",
        "<gray>1 Chicken Spawner</gray>", "<#FF8FCB>1 Chicken Spawner</#FF8FCB>",
        "<gray>1 Rare Crate Key</gray>", "<#00C1FB>1 Rare Crate Key</#00C1FB>",
        "<gray>$20,000</gray>", "<green>$20,000</green>",
        "<gray>1 Zombie Spawner</gray>", "<#FF8FCB>1 Zombie Spawner</#FF8FCB>",
        "<gray>1 Epic Crate Key</gray>", "<#00C1FB>1 Epic Crate Key</#00C1FB>"
    );

    private final JavaPlugin plugin;
    private final VoteStreakStore streakStore;
    private final VoteEventJournal eventJournal;
    private final Messages messages;
    private final Set<UUID> claimsInFlight = ConcurrentHashMap.newKeySet();
    private final Set<UUID> rewardsInFlight = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastJournalAlertAt = new AtomicLong();
    private final AtomicLong lastRewardQuarantineAlertAt = new AtomicLong();
    private volatile VotingPluginMain votingPlugin;
    private volatile YamlConfiguration sitesConfig;
    private volatile YamlConfiguration streakConfig;
    private volatile List<StreakStage> stages = List.of();
    private volatile ZoneId streakZone = ZoneId.systemDefault();
    private volatile boolean moduleEnabled;

    public VoteModule(JavaPlugin plugin, Database database, Messages messages) throws Exception {
        this.plugin = plugin;
        this.streakStore = new VoteStreakStore(database);
        String journalConfig = "modules.vote.journal.";
        int maxPendingEvents = boundedConfigInt(journalConfig + "max-pending-events", 100_000, 1, 1_000_000);
        long maxPendingBytes = boundedConfigLong(journalConfig + "max-pending-bytes", 16L * 1024L * 1024L,
            1024L, 1024L * 1024L * 1024L);
        long maxFileBytes = boundedConfigLong(journalConfig + "max-file-bytes", 32L * 1024L * 1024L,
            maxPendingBytes + 40L, 2L * 1024L * 1024L * 1024L);
        long reserveFreeBytes = boundedConfigLong(journalConfig + "reserve-free-space-bytes", 64L * 1024L * 1024L,
            0L, 100L * 1024L * 1024L * 1024L);
        int warningPercent = boundedConfigInt(journalConfig + "warning-percent", 80, 1, 99);
        this.eventJournal = new VoteEventJournal(plugin.getDataFolder().toPath().resolve("Vote/pending-events.queue"),
            maxPendingEvents, maxPendingBytes, maxFileBytes, reserveFreeBytes, warningPercent);
        this.messages = messages;
        reload();
    }

    private int boundedConfigInt(String path, int fallback, int minimum, int maximum) {
        int configured = plugin.getConfig().getInt(path, fallback);
        int bounded = Math.max(minimum, Math.min(maximum, configured));
        if (configured != bounded) plugin.getLogger().warning("Configured " + path + " is outside its supported range; using " + bounded + ".");
        return bounded;
    }

    private long boundedConfigLong(String path, long fallback, long minimum, long maximum) {
        long configured = plugin.getConfig().getLong(path, fallback);
        long bounded = Math.max(minimum, Math.min(maximum, configured));
        if (configured != bounded) plugin.getLogger().warning("Configured " + path + " is outside its supported range; using " + bounded + ".");
        return bounded;
    }

    /** Refreshes VoteSites-derived settings and local streak rewards from editable YAML. */
    public synchronized void reload() throws Exception {
        Plugin installed = Bukkit.getPluginManager().getPlugin("VotingPlugin");
        if (!(installed instanceof VotingPluginMain current) || !installed.isEnabled()) {
            throw new IllegalStateException("VotingPlugin is not enabled or its API is unavailable");
        }
        votingPlugin = current;
        File sitesFile = new File(plugin.getDataFolder(), "Voting/voting_sites.yml");
        File streakFile = new File(plugin.getDataFolder(), "Vote/streaks.yml");
        sitesConfig = loadConfig(sitesFile, "voting/voting_sites.yml");
        streakConfig = loadConfig(streakFile, "voting/streaks.yml");
        if ("ARROW".equalsIgnoreCase(streakConfig.getString("settings.back.material"))) {
            streakConfig.set("settings.back.material", "BARRIER");
            streakConfig.save(streakFile);
        }
        updateDefaultRewardColors(streakFile);
        appendFinalMilestoneIfMissing(streakFile);
        updateMythicRewardLabels(streakFile);
        syncSiteSettings();
        streakZone = parseZone(streakConfig.getString("settings.timezone", "server"));
        stages = parseStages();
        moduleEnabled = plugin.getConfig().getBoolean("modules.vote.enabled", true) && current.isEnabled();
        if (moduleEnabled) replayPendingVotes();
        Bukkit.getScheduler().runTask(plugin, () -> Bukkit.getOnlinePlayers().forEach(player -> dispatchPendingRewards(player.getUniqueId())));
    }

    private YamlConfiguration loadConfig(File file, String resourcePath) throws Exception {
        String relativePath = plugin.getDataFolder().toPath().toAbsolutePath().normalize()
                .relativize(file.toPath().toAbsolutePath().normalize()).toString();
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin, resourcePath, relativePath);
        YamlConfiguration loaded = new YamlConfiguration();
        loaded.load(file);
        return loaded;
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

    private void syncSiteSettings() throws Exception {
        if (sitesConfig.getConfigurationSection("sites") == null) sitesConfig.createSection("sites");
        boolean changed = false;
        String title = sitesConfig.getString("menu.title", SITE_TITLE);
        if ("<dark_gray>Vote Sites".equals(title)) {
            sitesConfig.set("menu.title", SITE_TITLE);
            changed = true;
        } else if (title.startsWith(LEGACY_SITE_TITLE_PREFIX)) {
            String withoutGlyphs = title.substring(LEGACY_SITE_TITLE_PREFIX.length());
            sitesConfig.set("menu.title", withoutGlyphs.isBlank() ? SITE_TITLE : withoutGlyphs);
            changed = true;
        }
        if ("BLACK_STAINED_GLASS_PANE".equalsIgnoreCase(sitesConfig.getString("menu.filler-material", ""))) {
            sitesConfig.set("menu.filler-material", "GRAY_STAINED_GLASS_PANE");
            changed = true;
        }
        if ("GREEN_CANDLE".equalsIgnoreCase(sitesConfig.getString("site-defaults.available-material", ""))) {
            sitesConfig.set("site-defaults.available-material", "LIME_CANDLE");
            changed = true;
        }
        changed |= migrateSiteDefault("site-defaults.available-status", "<green>Available to vote</green>", "<gray>Status: <green>Ready to vote!</green></gray>");
        List<String> defaultRewards = sitesConfig.getStringList("site-defaults.rewards-description");
        if (!defaultRewards.isEmpty() && "<dark_gray>Rewards</dark_gray>".equals(defaultRewards.get(0))) {
            defaultRewards.set(0, "<#00C1FB>ʀᴇᴡᴀʀᴅꜱ ᴘᴇʀ ᴠᴏᴛᴇ</#00C1FB>");
            sitesConfig.set("site-defaults.rewards-description", defaultRewards);
            changed = true;
        }
        for (VoteSite site : votingPlugin.getVoteSiteManager().getVoteSitesEnabled()) {
            if (site == null || !site.isEnabled() || site.isHidden()) continue;
            String key = safeSiteKey(site.getKey());
            if (key.isBlank()) continue;
            String path = "sites." + key;
            ConfigurationSection settings = sitesConfig.getConfigurationSection(path);
            if (settings == null) settings = sitesConfig.createSection(path);
            if ("<white><bold><site_name></bold></white>".equals(settings.getString("name"))) {
                settings.set("name", null);
                changed = true;
            }
            if ("<gray><underlined><vote_url></underlined></gray>".equals(settings.getString("url-description"))) {
                settings.set("url-description", null);
                changed = true;
            }
        }
        if (changed) sitesConfig.save(new File(plugin.getDataFolder(), "Voting/voting_sites.yml"));
    }

    private boolean migrateSiteDefault(String path, String oldValue, String newValue) {
        if (!oldValue.equals(sitesConfig.getString(path))) return false;
        sitesConfig.set(path, newValue);
        return true;
    }

    private void createDefaultStages() throws Exception {
        List<Map<String, Object>> generated = new ArrayList<>(MAX_STAGES);
        for (int number = 1; number <= MAX_STAGES; number++) {
            boolean milestone = number % 10 == 0;
            int votesRequired = number * 10;
            String amount = milestone ? "20000" : "10000";
            String mob = milestone ? "zombie" : "chicken";
            String crate = milestone ? "epic" : "rare";
            Map<String, Object> stage = new LinkedHashMap<>();
            stage.put("votes-required", votesRequired);
            stage.put("type", milestone ? "MILESTONE" : "NORMAL");
            stage.put("display-name", "<white>Stage " + number + "</white>");
            stage.put("description", "<gray>Vote " + votesRequired + " times in your current streak.</gray>");
            stage.put("rewards-description", List.of(
                "<green>$" + (milestone ? "20,000" : "10,000") + "</green>",
                "<#FF8FCB>1 " + (milestone ? "Zombie" : "Chicken") + " Spawner</#FF8FCB>",
                "<#00C1FB>1 " + (milestone ? "Mythic" : "Rare") + " Crate Key</#00C1FB>"
            ));
            stage.put("commands", List.of(
                "eco give %player% " + amount,
                "spawner give spawner %player% " + mob + " 1",
                "crates key give %player% " + crate + " 1"
            ));
            stage.put("message", List.of(
                "<green>You received <gold>$" + (milestone ? "20,000" : "10,000") + "</gold>!</green>",
                "<green>You received <gold>1 " + (milestone ? "Zombie" : "Chicken") + " Spawner</gold>!</green>",
                "<green>You received <gold>1 " + (milestone ? "Mythic" : "Rare") + " Crate Key</gold>!</green>"
            ));
            generated.add(stage);
        }
        streakConfig.set("stages", generated);
        streakConfig.save(new File(plugin.getDataFolder(), "Vote/streaks.yml"));
    }

    /** Renames the displayed prize only; crate commands retain their existing IDs. */
    private void updateMythicRewardLabels(File streakFile) throws Exception {
        List<Map<?, ?>> configured = streakConfig.getMapList("stages");
        List<Map<String, Object>> updated = new ArrayList<>(configured.size());
        boolean changed = false;
        for (Map<?, ?> values : configured) {
            Map<String, Object> stage = new LinkedHashMap<>();
            values.forEach((key, value) -> stage.put(String.valueOf(key), value));
            for (String key : List.of("rewards-description", "message")) {
                if (!(stage.get(key) instanceof List<?> lines)) continue;
                List<Object> renamed = new ArrayList<>(lines.size());
                for (Object value : lines) {
                    Object replacement = value instanceof String line ? line.replace("Epic Crate Key", "Mythic Crate Key") : value;
                    changed |= !java.util.Objects.equals(value, replacement);
                    renamed.add(replacement);
                }
                stage.put(key, renamed);
            }
            updated.add(stage);
        }
        if (changed) {
            streakConfig.set("stages", updated);
            streakConfig.save(streakFile);
        }
    }

    private static List<String> defaultStageMessages(int stage) {
        return switch (stage) {
            case 1 -> List.of("<green>Thanks for voting, <player>! Your streak has begun.</green>");
            case 10 -> List.of("<gold>Stage <stage> claimed! Thanks for supporting StrafeMC.</gold>");
            case 30 -> List.of("<light_purple>You completed all 30 vote stages! Thanks for your support.</light_purple>");
            default -> List.of();
        };
    }

    /** Updates the bundled gray reward labels in existing configs while preserving custom descriptions. */
    private void updateDefaultRewardColors(File streakFile) throws Exception {
        List<Map<?, ?>> configured = streakConfig.getMapList("stages");
        List<Map<String, Object>> updated = new ArrayList<>(configured.size());
        boolean changed = false;
        for (Map<?, ?> values : configured) {
            Map<String, Object> stage = new LinkedHashMap<>();
            values.forEach((key, value) -> stage.put(String.valueOf(key), value));
            String type = String.valueOf(stage.getOrDefault("type", "")).toUpperCase(Locale.ROOT);
            String oldKey = "MILESTONE".equals(type) ? "Legendary" : "Epic";
            String newKey = "MILESTONE".equals(type) ? "Epic" : "Rare";
            Object configuredRewards = stage.get("rewards-description");
            if (configuredRewards instanceof List<?> rewards) {
                List<Object> colored = new ArrayList<>(rewards.size());
                for (Object value : rewards) {
                    if (value instanceof String line) {
                        String replacement = DEFAULT_REWARD_COLORS.get(line);
                        if (replacement != null) {
                            value = replacement;
                            changed = true;
                        }
                        if (line.equals("<#00C1FB>1 " + oldKey + " Crate Key</#00C1FB>")) {
                            value = "<#00C1FB>1 " + newKey + " Crate Key</#00C1FB>";
                            changed = true;
                        } else if (line.equals("<gray>1 " + oldKey + " Crate Key</gray>")) {
                            value = "<#00C1FB>1 " + newKey + " Crate Key</#00C1FB>";
                            changed = true;
                        }
                    }
                    colored.add(value);
                }
                if (!colored.equals(rewards)) stage.put("rewards-description", colored);
            }
            for (String key : List.of("commands", "message")) {
                Object configuredLines = stage.get(key);
                if (!(configuredLines instanceof List<?> lines)) continue;
                List<Object> migrated = new ArrayList<>(lines.size());
                for (Object value : lines) {
                    if (value instanceof String line) {
                        String replacement = line
                            .replace("crates key give %player% " + ("MILESTONE".equals(type) ? "legendary" : "epic") + " 1",
                                "crates key give %player% " + ("MILESTONE".equals(type) ? "epic" : "rare") + " 1")
                            .replace("You received <gold>1 " + oldKey + " Crate Key</gold>!",
                                "You received <gold>1 " + newKey + " Crate Key</gold>!");
                        if (!replacement.equals(line)) changed = true;
                        value = replacement;
                    }
                    migrated.add(value);
                }
                if (!migrated.equals(lines)) stage.put(key, migrated);
            }
            updated.add(stage);
        }
        if (changed) {
            streakConfig.set("stages", updated);
            streakConfig.save(streakFile);
        }
    }

    /** Adds the new final milestone to existing default-length streak files without replacing custom rewards. */
    private void appendFinalMilestoneIfMissing(File streakFile) throws Exception {
        List<Map<?, ?>> configured = streakConfig.getMapList("stages");
        if (configured.size() != MAX_STAGES - 1 || configured.isEmpty()) return;
        Map<?, ?> previous = configured.get(configured.size() - 1);
        if (integer(previous.get("votes-required"), -1) != 290) return;

        Map<String, Object> milestone = new LinkedHashMap<>();
        milestone.put("votes-required", 300);
        milestone.put("type", "MILESTONE");
        milestone.put("display-name", "<white>Stage 30</white>");
        milestone.put("description", "<gray>Vote 300 times in your current streak.</gray>");
        milestone.put("rewards-description", List.of(
            "<green>$20,000</green>",
            "<#FF8FCB>1 Zombie Spawner</#FF8FCB>",
            "<#00C1FB>1 Mythic Crate Key</#00C1FB>"
        ));
        milestone.put("message", List.of(
            "<green>You received <gold>$20,000</gold>!</green>",
            "<green>You received <gold>1 Zombie Spawner</gold>!</green>",
            "<green>You received <gold>1 Mythic Crate Key</gold>!</green>"
        ));
        milestone.put("commands", List.of(
            "eco give %player% 20000",
            "spawner give spawner %player% zombie 1",
            "crates key give %player% epic 1"
        ));

        List<Map<String, Object>> updated = new ArrayList<>(configured.size() + 1);
        for (Map<?, ?> stage : configured) {
            Map<String, Object> copied = new LinkedHashMap<>();
            stage.forEach((key, value) -> copied.put(String.valueOf(key), value));
            updated.add(copied);
        }
        updated.add(milestone);
        streakConfig.set("stages", updated);
        streakConfig.save(streakFile);
        plugin.getLogger().info("Added the Stage 30 vote streak milestone to Vote/streaks.yml.");
    }

    private void addMissingStageMessages() throws Exception {
        List<Map<?, ?>> configured = streakConfig.getMapList("stages");
        List<Map<String, Object>> updated = new ArrayList<>(configured.size());
        boolean changed = false;
        for (Map<?, ?> values : configured) {
            Map<String, Object> stage = new LinkedHashMap<>();
            values.forEach((key, value) -> stage.put(String.valueOf(key), value));
            if (!stage.containsKey("message")) {
                stage.put("message", defaultStageMessages(updated.size() + 1));
                changed = true;
            }
            updated.add(stage);
        }
        if (changed) {
            streakConfig.set("stages", updated);
            streakConfig.save(new File(plugin.getDataFolder(), "Vote/streaks.yml"));
        }
    }

    private List<StreakStage> parseStages() {
        List<Map<?, ?>> source = streakConfig.getMapList("stages");
        List<StreakStage> parsed = new ArrayList<>(Math.min(source.size(), MAX_STAGES));
        int previousRequirement = 0;
        for (Map<?, ?> values : source) {
            if (parsed.size() >= MAX_STAGES) {
                plugin.getLogger().warning("Vote streaks support at most " + MAX_STAGES + " stages; remaining entries are ignored.");
                break;
            }
            int requirement = integer(values.get("votes-required"), -1);
            if (requirement <= previousRequirement) {
                plugin.getLogger().warning("Skipped vote streak stage with a missing or non-increasing votes-required value.");
                continue;
            }
            String type = string(values.get("type"), "NORMAL").toUpperCase(Locale.ROOT);
            if (!VALID_STAGE_TYPES.contains(type)) {
                plugin.getLogger().warning("Unknown vote streak stage type '" + type + "'; using NORMAL.");
                type = "NORMAL";
            }
            // Apply the milestone cadence to older stage lists without rewriting configured rewards.
            if ((parsed.size() + 1) % 10 == 0) type = "MILESTONE";
            parsed.add(new StreakStage(
                requirement,
                StageType.valueOf(type),
                string(values.get("display-name"), "<white>Stage " + (parsed.size() + 1) + "</white>"),
                string(values.get("description"), ""),
                stringList(values.get("rewards-description")),
                stringList(values.get("commands")),
                stringList(values.get("message"))
            ));
            previousRequirement = requirement;
        }
        if (parsed.isEmpty()) plugin.getLogger().warning("Vote streak configuration contains no valid stages.");
        return List.copyOf(parsed);
    }

    private static int integer(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static String string(Object value, String fallback) {
        return value instanceof String text ? text : fallback;
    }

    private static List<String> stringList(Object value) {
        if (value instanceof List<?> lines) return lines.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        if (value instanceof String line && !line.isBlank()) return List.of(line);
        return List.of();
    }

    private static String safeSiteKey(String key) {
        return key == null ? "" : key.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private ZoneId parseZone(String configured) {
        if (configured == null || configured.isBlank() || configured.equalsIgnoreCase("server")) return ZoneId.systemDefault();
        try { return ZoneId.of(configured); }
        catch (RuntimeException error) {
            plugin.getLogger().warning("Invalid vote streak timezone '" + configured + "'; using the server timezone.");
            return ZoneId.systemDefault();
        }
    }

    private boolean enabled() {
        return moduleEnabled
            && votingPlugin != null && votingPlugin.isEnabled();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onVoteCommand(PlayerCommandPreprocessEvent event) {
        if (!enabled()) return;
        String[] input = event.getMessage().trim().split("\\s+", 2);
        if (input.length == 0) return;
        String root = input[0].toLowerCase(Locale.ROOT);
        if (!root.equals("/vote") && !root.equals("/votingplugin:vote")) return;
        event.setCancelled(true);
        if (input.length > 1 && input[1].equalsIgnoreCase("streak")) openStreakMenu(event.getPlayer());
        else if (input.length > 1 && (input[1].equalsIgnoreCase("sites") || input[1].equalsIgnoreCase("pages"))) openSitesMenu(event.getPlayer());
        else openMainMenu(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAcceptedVote(PlayerPostVoteEvent event) {
        // VotingPlugin fires this event asynchronously. Use the volatile config snapshot
        // created on the server thread and only hand immutable event values to the store.
        if (!moduleEnabled || event.isCancelled() || !event.isRealVote()) return;
        UUID playerId = event.getUuid();
        if (playerId == null) return;
        UUID voteId = event.getVoteUUID();
        if (voteId == null) {
            String identity = playerId + ":" + event.getService() + ":" + event.getVoteTime();
            voteId = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        }
        UUID acceptedVoteId = voteId;
        LocalDate date = LocalDate.now(streakZone);
        VoteEventJournal.VoteEvent accepted = new VoteEventJournal.VoteEvent(acceptedVoteId, playerId, date);
        eventJournal.append(accepted).whenComplete((ignored, journalError) -> {
            if (journalError != null) {
                reportVoteNotJournaled(playerId, acceptedVoteId, journalError);
                return;
            }
            recordVoteWithRetry(playerId, acceptedVoteId, date, 0);
        });
    }

    private void reportVoteNotJournaled(UUID playerId, UUID voteId, Throwable error) {
        long now = System.currentTimeMillis();
        long previous = lastJournalAlertAt.get();
        if (now - previous < 60_000L || !lastJournalAlertAt.compareAndSet(previous, now)) return;
        plugin.getLogger().log(Level.SEVERE, "Vote streak event " + voteId + " for " + playerId
            + " was not accepted: the durable vote journal rejected it or could not write it. Reconcile from authoritative VotingPlugin data after recovering journal capacity.", error);
        notifyOnlineAdmins("Vote streak tracking rejected at least one new event because the durable journal is at capacity or unavailable. Reconcile from VotingPlugin data; unjournaled events are not counted.");
    }

    private void notifyOnlineAdmins(String message) {
        Runnable notification = () -> Bukkit.getOnlinePlayers().stream()
            .filter(player -> player.hasPermission("strafesmpcore.admin"))
            .forEach(player -> player.sendMessage(Component.text("[StrafeSMPCore] " + message)));
        if (Bukkit.isPrimaryThread()) {
            notification.run();
            return;
        }
        try {
            if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, notification);
        } catch (IllegalStateException ignored) {
            // Shutdown may race an asynchronous VotingPlugin event.
        }
    }

    private void replayPendingVotes() {
        eventJournal.readAll().whenComplete((events, error) -> {
            if (error != null) {
                plugin.getLogger().log(Level.SEVERE, "Could not read pending vote recovery events", error);
                return;
            }
            if (!plugin.isEnabled()) return;
            for (VoteEventJournal.VoteEvent event : events) {
                recordVoteWithRetry(event.playerId(), event.voteId(), event.voteDate(), 0);
            }
        });
    }

    private void recordVoteWithRetry(UUID playerId, UUID voteId, LocalDate date, int attempt) {
        if (!plugin.isEnabled()) return;
        streakStore.recordVote(playerId, voteId, date).whenComplete((progress, error) -> {
            if (error == null) {
                if (plugin.isEnabled()) {
                    eventJournal.remove(voteId).whenComplete((ignored, removeError) -> {
                        if (removeError != null) plugin.getLogger().log(Level.WARNING,
                            "Vote was recorded but could not be removed from the recovery journal: " + voteId, removeError);
                    });
                }
                if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> refreshOpenStreak(playerId, progress));
                return;
            }
            if (plugin.isEnabled()) {
                long delayTicks = attempt < 4 ? 20L << attempt : 6000L;
                if (attempt == 4) {
                    plugin.getLogger().log(Level.WARNING, "Vote streak event remains in the local recovery journal for " + playerId
                        + "; retrying every five minutes until the database accepts it.", error);
                }
                Bukkit.getScheduler().runTaskLaterAsynchronously(plugin,
                    () -> recordVoteWithRetry(playerId, voteId, date, attempt + 1), delayTicks);
            } else {
                plugin.getLogger().log(Level.WARNING, "Vote streak event remains in the local recovery journal for " + playerId
                    + " and will be retried on the next startup.", error);
            }
        });
    }

    public void close() {
        eventJournal.close();
    }

    private void openMainMenu(Player player) {
        if (!enabled()) return;
        MainMenuHolder holder = new MainMenuHolder();
        Component title = MiniMessage.miniMessage().deserialize(sitesConfig.getString("menu.main-title", "<dark_gray>Vote"));
        Inventory inventory = Bukkit.createInventory(holder, 27, title);
        holder.inventory = inventory;
        fill(inventory, material(sitesConfig.getString("menu.filler-material"), Material.GRAY_STAINED_GLASS_PANE));
        addConfiguredItem(inventory, sitesConfig.getConfigurationSection("menu.vote-for-us"), "menu.vote-for-us", 11);
        addConfiguredItem(inventory, sitesConfig.getConfigurationSection("menu.vote-streak"), "menu.vote-streak", 15);
        player.openInventory(inventory);
    }

    private void addConfiguredItem(Inventory inventory, ConfigurationSection config, String path, int fallbackSlot) {
        if (config == null) return;
        int slot = sitesConfig.getInt(path + ".slot", fallbackSlot);
        if (slot < 0 || slot >= inventory.getSize()) return;
        inventory.setItem(slot, item(
            material(sitesConfig.getString(path + ".material"), Material.PAPER),
            parse(sitesConfig.getString(path + ".name", "<white>" + path + "</white>"), Map.of()),
            parseLines(sitesConfig.getStringList(path + ".lore"), Map.of())
        ));
    }

    private void openSitesMenu(Player player) {
        openSitesMenu(player, 0);
    }

    private void openSitesMenu(Player player, int requestedPage) {
        if (!enabled()) return;
        List<SiteEntry> entries = new ArrayList<>();
        VotingPluginUser user;
        try { user = votingPlugin.getUser(player.getUniqueId()); }
        catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING, "VotingPlugin could not load vote state for " + player.getUniqueId(), error);
            messages.send(player, "vote.load-failed");
            return;
        }
        for (VoteSite site : votingPlugin.getVoteSiteManager().getVoteSitesEnabled()) {
            if (site == null || !site.isEnabled() || site.isHidden()) continue;
            String permission = site.getPermissionToView();
            if (permission != null && !permission.isBlank() && !player.hasPermission(permission)) continue;
            String url = voteUrl(site);
            if (url == null) continue;
            VoteAvailability availability;
            try { availability = user.canVoteSite(site) ? VoteAvailability.AVAILABLE : VoteAvailability.COOLDOWN; }
            catch (RuntimeException | LinkageError error) {
                plugin.getLogger().log(Level.WARNING, "VotingPlugin cooldown lookup failed for " + player.getUniqueId() + " at " + site.getKey(), error);
                availability = VoteAvailability.UNKNOWN;
            }
            entries.add(new SiteEntry(site, url, availability));
        }
        if (entries.isEmpty()) {
            messages.send(player, "vote.no-sites");
            return;
        }
        entries.sort(Comparator.comparingInt((SiteEntry entry) -> entry.site().getPriority()).reversed()
            .thenComparing(entry -> entry.site().getKey(), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(entry -> entry.site().getKey()));

        SiteMenuHolder holder = new SiteMenuHolder();
        int pageCount = Math.max(1, (entries.size() + SITE_PAGE_CAPACITY - 1) / SITE_PAGE_CAPACITY);
        int page = Math.max(0, Math.min(requestedPage, pageCount - 1));
        holder.page = page;
        holder.pageCount = pageCount;
        Component title = parse(sitesConfig.getString("menu.title", SITE_TITLE), Map.of());
        Inventory inventory = Bukkit.createInventory(holder, SITE_GUI_SIZE, title);
        holder.inventory = inventory;
        fill(inventory, material(sitesConfig.getString("menu.filler-material"), Material.GRAY_STAINED_GLASS_PANE));
        int firstEntry = page * SITE_PAGE_CAPACITY;
        int pageSize = Math.min(SITE_PAGE_CAPACITY, entries.size() - firstEntry);
        for (int index = 0; index < pageSize; index++) {
            SiteEntry entry = entries.get(firstEntry + index);
            int slot = SITE_SLOTS[index];
            SiteConfig config = siteConfig(entry.site(), entry.availability());
            String statusKey = switch (entry.availability()) {
                case AVAILABLE -> "site-defaults.available-status";
                case COOLDOWN -> "site-defaults.cooldown-status";
                case UNKNOWN -> "site-defaults.unknown-status";
            };
            String displayName = entry.site().getDisplayName() == null ? entry.site().getKey() : entry.site().getDisplayName();
            Component siteName = LegacyComponentSerializer.legacyAmpersand().deserialize(displayName)
                .decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE);
            Component urlComponent = Component.text(entry.url()).clickEvent(ClickEvent.openUrl(entry.url()));
            Map<String, Component> replacements = Map.of("site_name", siteName, "vote_url", urlComponent);
            List<Component> lore = new ArrayList<>();
            lore.add(Component.empty());
            lore.add(parse(sitesConfig.getString(statusKey, "<green>Ready to vote!</green>"), replacements));
            if (!config.urlLore().isEmpty()) {
                lore.add(Component.empty());
                for (String line : config.urlLore()) lore.add(parse(line, replacements));
            }
            lore.add(Component.empty());
            lore.addAll(siteRewardsLore(config, replacements));
            lore.add(Component.empty());
            String actionPath = switch (entry.availability()) {
                case AVAILABLE -> "site-defaults.available-action";
                case COOLDOWN -> "site-defaults.cooldown-action";
                case UNKNOWN -> "site-defaults.unknown-action";
            };
            String fallbackAction = entry.availability() == VoteAvailability.AVAILABLE
                ? "<green>▶ ᴄʟɪᴄᴋ ᴛᴏ ɢᴇᴛ ᴛʜᴇ ʟɪɴᴋ"
                : "<gray>Red candle = already voted.";
            lore.add(parse(sitesConfig.getString(actionPath, fallbackAction), replacements));
            Material statusMaterial = switch (entry.availability()) {
                case AVAILABLE -> material(sitesConfig.getString("site-defaults.available-material"), Material.LIME_CANDLE);
                case COOLDOWN -> material(sitesConfig.getString("site-defaults.cooldown-material"), Material.RED_CANDLE);
                case UNKNOWN -> material(sitesConfig.getString("site-defaults.unknown-material"), Material.GRAY_CONCRETE);
            };
            inventory.setItem(slot, item(statusMaterial, parse(config.name(), replacements), lore));
            holder.sites.put(slot, entry);
        }
        inventory.setItem(SITE_INFO_SLOT, howItWorksItem());
        inventory.setItem(SITE_BACK_SLOT, item(
            material(sitesConfig.getString("menu.back.material"), Material.BARRIER),
            parse(sitesConfig.getString("menu.back.name", "<red>ʙᴀᴄᴋ</red>"), Map.of()),
            parseLines(sitesConfig.getStringList("menu.back.lore"), Map.of())));
        if (pageCount > 1) {
            inventory.setItem(SITE_PREVIOUS_SLOT, item(Material.ARROW,
                parse(sitesConfig.getString("menu.previous-page-name", "<white>Previous page</white>"), Map.of()),
                page > 0 ? List.of() : List.of(parse(sitesConfig.getString("menu.first-page-lore",
                    "<dark_gray>You are on the first page.</dark_gray>"), Map.of()))));
            inventory.setItem(SITE_NEXT_SLOT, item(Material.ARROW,
                parse(sitesConfig.getString("menu.next-page-name", "<white>Next page</white>"), Map.of()),
                page + 1 < pageCount ? List.of() : List.of(parse(sitesConfig.getString("menu.last-page-lore",
                    "<dark_gray>You are on the last page.</dark_gray>"), Map.of()))));
        }
        player.openInventory(inventory);
    }

    private ItemStack howItWorksItem() {
        String base = "menu.how-it-works.";
        List<Component> lore = new ArrayList<>();
        for (String line : sitesConfig.getStringList(base + "lore")) {
            if ("%rewards%".equals(line)) {
                lore.addAll(siteRewardsLore(new SiteConfig("", List.of(), sitesConfig.getStringList("site-defaults.rewards-description")), Map.of()));
            } else {
                lore.add(parse(line, Map.of()));
            }
        }
        return item(material(sitesConfig.getString(base + "material"), Material.BOOK),
            parse(sitesConfig.getString(base + "name", "<yellow><bold>ʜᴏᴡ ɪᴛ ᴡᴏʀᴋꜱ</bold></yellow>"), Map.of()), lore);
    }

    private SiteConfig siteConfig(VoteSite site, VoteAvailability availability) {
        String section = "sites." + safeSiteKey(site.getKey()) + ".";
        List<String> siteRewards = sitesConfig.getStringList(section + "rewards-description");
        boolean customRewards = !siteRewards.isEmpty() && !isDefaultSiteRewards(siteRewards);
        String name = sitesConfig.getString(section + "name");
        if (name == null || name.isBlank()) {
            String nameKey = switch (availability) {
                case AVAILABLE -> "site-defaults.available-name";
                case COOLDOWN -> "site-defaults.cooldown-name";
                case UNKNOWN -> "site-defaults.unknown-name";
            };
            name = sitesConfig.getString(nameKey, "<white><bold><site_name></bold></white>");
        }
        List<String> urlLore = sitesConfig.getStringList(section + "url-description");
        return new SiteConfig(
            name,
            urlLore,
            customRewards ? siteRewards : sitesConfig.getStringList("site-defaults.rewards-description")
        );
    }

    private List<Component> siteRewardsLore(SiteConfig config, Map<String, Component> replacements) {
        return config.rewardsLore().stream().map(line -> parse(line, replacements)).toList();
    }

    private static boolean isDefaultSiteRewards(List<String> rewards) {
        return rewards.stream().anyMatch(line -> line != null
            && line.contains("Configured in VotingPlugin's VoteSites.yml."));
    }

    private String voteUrl(VoteSite site) {
        String url;
        try { url = site.getVoteURLJsonStrip(); }
        catch (RuntimeException | LinkageError error) { return null; }
        if (url == null || url.isBlank()) return null;
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getUserInfo() != null) return null;
            return uri.toASCIIString();
        } catch (IllegalArgumentException error) {
            plugin.getLogger().warning("Skipped voting site with an invalid HTTP(S) VoteURL: " + site.getKey());
            return null;
        }
    }

    private void openStreakMenu(Player player) {
        if (!enabled()) return;
        dispatchPendingRewards(player.getUniqueId());
        StreakMenuHolder holder = new StreakMenuHolder();
        Inventory inventory = Bukkit.createInventory(holder, GUI_SIZE,
            parse(streakConfig.getString("settings.title", "<dark_gray>Vote Streak"), Map.of()));
        holder.inventory = inventory;
        fill(inventory, material(streakConfig.getString("settings.background-material"), Material.GRAY_STAINED_GLASS_PANE));
        inventory.setItem(STREAK_BACK_SLOT, item(
            material(streakConfig.getString("settings.back.material"), Material.BARRIER),
            parse(streakConfig.getString("settings.back.name", "<#7DF9FF>Back to Vote</#7DF9FF>"), Map.of()),
            List.of(parse(streakConfig.getString("settings.back.description", "<gray>Return to the vote menu</gray>"), Map.of()))));
        player.openInventory(inventory);
        LocalDate today = LocalDate.now(streakZone);
        streakStore.progress(player.getUniqueId(), today).whenComplete((progress, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (error != null) {
                    plugin.getLogger().log(Level.WARNING, "Could not load vote streak for " + player.getUniqueId(), error);
                    if (player.isOnline() && isOpen(player, holder)) messages.send(player, "vote.streak.load-failed");
                    return;
                }
                if (player.isOnline() && isOpen(player, holder)) renderStages(inventory, holder, progress);
            });
        });
    }

    private void renderStages(Inventory inventory, StreakMenuHolder holder, VoteStreakStore.Progress progress) {
        holder.stages.clear();
        int nextStage = firstUnclaimed(progress.claimedStages(), stages.size());
        for (int index = 0; index < stages.size(); index++) {
            StreakStage stage = stages.get(index);
            StageStatus status = progress.claimedStages().contains(index + 1) ? StageStatus.CLAIMED
                : index != nextStage ? StageStatus.LOCKED
                : progress.votes() >= stage.votesRequired() ? StageStatus.CLAIMABLE : StageStatus.PROGRESS;
            boolean milestone = stage.type() == StageType.MILESTONE;
            int slot = pathSlot(index);
            String nameTemplate = switch (status) {
                case CLAIMED -> streakConfig.getString("settings.names.claimed", "<red><bold>Rewards Claimed</bold></red>");
                case CLAIMABLE -> streakConfig.getString("settings.names.claimable", "<green><bold>Rewards Available</bold></green>");
                case PROGRESS -> streakConfig.getString("settings.names.progress", "<gold><bold><votes>/<required> Votes Required</bold></gold>");
                case LOCKED -> streakConfig.getString("settings.names.locked", "<red><bold>Complete Previous to unlock</bold></red>");
            };
            Map<String, Component> replacements = Map.of(
                "votes", Component.text(Integer.toString(progress.votes())),
                "required", Component.text(Integer.toString(stage.votesRequired())),
                "stage", Component.text(Integer.toString(index + 1))
            );
            List<Component> lore = new ArrayList<>();
            if (!stage.displayName().isBlank()) lore.add(parse(stage.displayName(), replacements));
            if (!stage.description().isBlank()) lore.add(parse(stage.description(), replacements));
            if (milestone) {
                lore.add(parse(nameTemplate, replacements));
                if (status == StageStatus.LOCKED) lore.add(parse(
                    streakConfig.getString("settings.names.progress", "<gold><bold><votes>/<required> Votes Required</bold></gold>"), replacements));
            }
            switch (status) {
                case CLAIMED -> lore.add(parse(streakConfig.getString("settings.lore.previous-claimed", "<gray>This reward has already been claimed."), replacements));
                case CLAIMABLE -> lore.add(parse(streakConfig.getString("settings.lore.click-to-claim", "<green>Click to claim:</green>"), replacements));
                case PROGRESS, LOCKED -> lore.add(parse(
                    streakConfig.getString("settings.lore.complete-to-claim", "<green>Complete to claim:"), replacements));
            }
            for (String line : stage.rewardsDescription()) lore.add(parse(line, replacements));
            String materialPath = switch (status) {
                case CLAIMED -> "claimed";
                case CLAIMABLE -> "claimable";
                case PROGRESS -> "progress";
                case LOCKED -> "locked";
            };
            Material fallback = switch (status) {
                case CLAIMED -> Material.BARRIER;
                case CLAIMABLE -> Material.LIME_STAINED_GLASS_PANE;
                case PROGRESS -> Material.ORANGE_STAINED_GLASS_PANE;
                case LOCKED -> Material.RED_STAINED_GLASS_PANE;
            };
            if (milestone && status != StageStatus.CLAIMED) {
                materialPath = "milestone";
                fallback = Material.YELLOW_STAINED_GLASS_PANE;
            }
            Material stageMaterial = material(streakConfig.getString("settings.status-materials." + materialPath), fallback);
            String title = milestone ? streakConfig.getString("settings.names.milestone",
                "<yellow><bold>Milestone Rewards</bold></yellow>") : nameTemplate;
            inventory.setItem(slot, item(stageMaterial, parse(title, replacements), lore));
            holder.stages.put(slot, index);
        }
    }

    private static int pathSlot(int stageIndex) {
        if (stageIndex == MAX_STAGES - 1) return GUI_SIZE - 1;
        if (stageIndex < 9) return stageIndex;
        if (stageIndex == 9) return 17;
        if (stageIndex < 19) return 26 - (stageIndex - 10);
        if (stageIndex == 19) return 27;
        return 36 + (stageIndex - 20);
    }

    private static int firstUnclaimed(Set<Integer> claimed, int count) {
        for (int stage = 1; stage <= count; stage++) if (!claimed.contains(stage)) return stage - 1;
        return count;
    }

    private void refreshOpenStreak(UUID playerId, VoteStreakStore.Progress progress) {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !(player.getOpenInventory().getTopInventory().getHolder() instanceof StreakMenuHolder holder)) return;
        renderStages(holder.inventory, holder, progress);
    }

    private void handleClaim(Player player, StreakMenuHolder holder, int stageIndex) {
        if (stageIndex < 0 || stageIndex >= stages.size()) return;
        if (!claimsInFlight.add(player.getUniqueId())) return;
        StreakStage stage = stages.get(stageIndex);
        List<String> commands = prepareRewardCommands(player, stage, stageIndex + 1);
        if (commands == null) {
            claimsInFlight.remove(player.getUniqueId());
            messages.send(player, "vote.streak.claim-failed");
            return;
        }
        LocalDate today = LocalDate.now(streakZone);
        streakStore.claimStage(player.getUniqueId(), today, stageIndex, stage.votesRequired(), stages.size(), player.getName(), commands)
            .whenComplete((result, error) -> {
                if (!plugin.isEnabled()) {
                    claimsInFlight.remove(player.getUniqueId());
                    return;
                }
                Bukkit.getScheduler().runTask(plugin, () -> {
                    claimsInFlight.remove(player.getUniqueId());
                    if (error != null) {
                        plugin.getLogger().log(Level.WARNING, "Could not claim vote streak stage for " + player.getUniqueId(), error);
                        if (player.isOnline()) messages.send(player, "vote.streak.claim-failed");
                        return;
                    }
                    if (result.status() == VoteStreakStore.ClaimStatus.CLAIMED) {
                        dispatchPendingRewards(player.getUniqueId());
                        if (player.isOnline()) {
                            if (result.cycleCompleted() || stage.message().isEmpty())
                                messages.send(player, result.cycleCompleted() ? "vote.streak.cycle-complete" : "vote.streak.claimed");
                            Map<String, Component> placeholders = Map.of(
                                "player", Component.text(player.getName()),
                                "uuid", Component.text(player.getUniqueId().toString()),
                                "stage", Component.text(Integer.toString(stageIndex + 1)),
                                "required", Component.text(Integer.toString(stage.votesRequired()))
                            );
                            for (String line : stage.message()) {
                                player.sendMessage(parse(line, placeholders));
                            }
                            if (isOpen(player, holder)) renderStages(holder.inventory, holder, result.progress());
                        }
                    } else {
                        if (!player.isOnline()) return;
                        String messageKey = switch (result.status()) {
                            case ALREADY_CLAIMED -> "vote.streak.already-claimed";
                            case LOCKED -> "vote.streak.locked";
                            case NOT_READY -> "vote.streak.not-ready";
                            case CLAIMED -> "vote.streak.claimed";
                        };
                        messages.send(player, messageKey);
                        if (isOpen(player, holder)) renderStages(holder.inventory, holder, result.progress());
                    }
                });
            });
    }

    private List<String> prepareRewardCommands(Player player, StreakStage stage, int stageNumber) {
        String name = player.getName();
        if (!PLAYER_NAME.matcher(name).matches()) {
            plugin.getLogger().warning("Could not prepare vote streak commands for " + player.getUniqueId() + ": invalid Minecraft player name.");
            return null;
        }
        List<String> commands = new ArrayList<>();
        for (String configured : stage.commands()) {
            if (configured == null || configured.isBlank()) continue;
            String command = configured.trim();
            while (command.startsWith("/")) command = command.substring(1);
            command = command.replace("%player%", name)
                .replace("%uuid%", player.getUniqueId().toString())
                .replace("%stage%", Integer.toString(stageNumber));
            if (command.isBlank()) continue;
            if (command.length() > 2048 || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0 || command.indexOf('\0') >= 0) {
                plugin.getLogger().warning("Could not prepare vote streak commands for " + player.getUniqueId()
                    + ": a configured reward command is too long or contains a line break.");
                return null;
            }
            commands.add(command);
        }
        return List.copyOf(commands);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        dispatchPendingRewards(event.getPlayer().getUniqueId());
    }

    private void dispatchPendingRewards(UUID playerId) {
        if (!enabled() || !rewardsInFlight.add(playerId)) return;
        dispatchNextReward(playerId, true);
    }

    private void dispatchNextReward(UUID playerId, boolean retryExpiredLease) {
        streakStore.claimNextReward(playerId).whenComplete((claim, loadError) -> {
            if (!plugin.isEnabled()) {
                rewardsInFlight.remove(playerId);
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (loadError != null) {
                    plugin.getLogger().log(Level.WARNING, "Could not load pending vote rewards for " + playerId, loadError);
                    rewardsInFlight.remove(playerId);
                    return;
                }
                if (claim.status() == VoteStreakStore.RewardClaimStatus.QUARANTINED) {
                    reportQuarantinedReward(playerId, claim.claimId(), claim.commandIndex(), "uncertain command outcome; operator resolution required");
                    rewardsInFlight.remove(playerId);
                    return;
                }
                if (claim.status() == VoteStreakStore.RewardClaimStatus.WAITING
                    || claim.status() == VoteStreakStore.RewardClaimStatus.EMPTY) {
                    rewardsInFlight.remove(playerId);
                    if (claim.status() == VoteStreakStore.RewardClaimStatus.WAITING
                        && retryExpiredLease) {
                        Bukkit.getScheduler().runTaskLater(plugin, () -> dispatchPendingRewards(playerId), 2400L);
                    }
                    return;
                }
                VoteStreakStore.RewardTask task = claim.task();
                if (task == null) {
                    plugin.getLogger().severe("Vote reward claim returned an invalid claimed state for " + playerId);
                    rewardsInFlight.remove(playerId);
                    return;
                }
                boolean delivered = false;
                String failure = null;
                try {
                    delivered = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), task.command());
                    if (!delivered) failure = "Command was not handled";
                } catch (RuntimeException error) {
                    failure = "Command execution threw " + error.getClass().getSimpleName();
                    plugin.getLogger().log(Level.WARNING, "Vote reward command execution failed for " + playerId, error);
                }
                boolean finalDelivered = delivered;
                String finalFailure = failure;
                streakStore.finishReward(task, delivered, failure).whenComplete((ignored, saveError) -> {
                    if (!plugin.isEnabled()) {
                        rewardsInFlight.remove(playerId);
                        return;
                    }
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (saveError != null) {
                            plugin.getLogger().log(Level.SEVERE, "Could not save vote reward delivery status for " + playerId, saveError);
                            reportQuarantinedReward(playerId, task.claimId(), task.commandIndex(),
                                "dispatch outcome is uncertain; it will not be redispatched and the running lease will be quarantined after expiry");
                            rewardsInFlight.remove(playerId);
                            Bukkit.getScheduler().runTaskLater(plugin,
                                () -> dispatchPendingRewards(playerId), 2400L);
                        } else if (finalDelivered) {
                            dispatchNextReward(playerId, false);
                        } else {
                            reportQuarantinedReward(playerId, task.claimId(), task.commandIndex(), finalFailure);
                            rewardsInFlight.remove(playerId);
                        }
                    });
                });
            });
        });
    }

    private void reportQuarantinedReward(UUID playerId, String claimId, int commandIndex, String reason) {
        long now = System.currentTimeMillis();
        long previous = lastRewardQuarantineAlertAt.get();
        if (now - previous < 60_000L || !lastRewardQuarantineAlertAt.compareAndSet(previous, now)) return;
        plugin.getLogger().severe("Vote reward requires manual review (player=" + playerId + ", claim="
            + claimId + ", commandIndex=" + commandIndex + "): " + reason
            + ". Inspect vote_streak_rewards and vote_streak_reward_resolutions; see VOTING_OPERATIONS.md.");
        notifyOnlineAdmins("A vote reward command has an uncertain outcome. Review its status in vote_streak_rewards before choosing acknowledge or retry.");
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onGuiClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        InventoryHolder holder = top.getHolder();
        if (!(holder instanceof MainMenuHolder) && !(holder instanceof SiteMenuHolder) && !(holder instanceof StreakMenuHolder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !event.isLeftClick()) return;
        if (!enabled()) {
            player.closeInventory();
            messages.send(player, "module-disabled");
            return;
        }
        int rawSlot = event.getRawSlot();
        if (rawSlot < 0 || rawSlot >= top.getSize()) return;
        if (holder instanceof MainMenuHolder) {
            if (rawSlot == sitesConfig.getInt("menu.vote-for-us.slot", 11)) openSitesMenu(player);
            else if (rawSlot == sitesConfig.getInt("menu.vote-streak.slot", 15)) openStreakMenu(player);
        } else if (holder instanceof SiteMenuHolder siteMenu) {
            if (rawSlot == SITE_BACK_SLOT) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (isOpen(player, siteMenu)) openMainMenu(player);
                });
                return;
            }
            if (rawSlot == SITE_PREVIOUS_SLOT) {
                if (siteMenu.page > 0) Bukkit.getScheduler().runTask(plugin, () -> {
                    if (isOpen(player, siteMenu)) openSitesMenu(player, siteMenu.page - 1);
                });
                return;
            }
            if (rawSlot == SITE_NEXT_SLOT) {
                if (siteMenu.page + 1 < siteMenu.pageCount) Bukkit.getScheduler().runTask(plugin, () -> {
                    if (isOpen(player, siteMenu)) openSitesMenu(player, siteMenu.page + 1);
                });
                return;
            }
            SiteEntry entry = siteMenu.sites.get(rawSlot);
            if (entry == null) return;
            if (entry.availability() == VoteAvailability.AVAILABLE) {
                messages.send(player, "vote.link", Map.of(
                    "link", Component.text(entry.url()).clickEvent(ClickEvent.openUrl(entry.url()))
                ));
            } else if (entry.availability() == VoteAvailability.COOLDOWN) {
                messages.send(player, "vote.site-already-voted");
            } else {
                messages.send(player, "vote.site-status-unavailable");
            }
        } else if (holder instanceof StreakMenuHolder streakMenu) {
            if (rawSlot == STREAK_BACK_SLOT) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (isOpen(player, streakMenu)) openSitesMenu(player);
                });
                return;
            }
            Integer stageIndex = streakMenu.stages.get(rawSlot);
            if (stageIndex != null) handleClaim(player, streakMenu, stageIndex);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onGuiDrag(InventoryDragEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if ((holder instanceof MainMenuHolder || holder instanceof SiteMenuHolder || holder instanceof StreakMenuHolder)
            && event.getRawSlots().stream().anyMatch(slot -> slot < event.getView().getTopInventory().getSize())) {
            event.setCancelled(true);
        }
    }

    private static void fill(Inventory inventory, Material material) {
        ItemStack filler = item(material, Component.empty(), List.of());
        for (int slot = 0; slot < inventory.getSize(); slot++) inventory.setItem(slot, filler);
    }

    private static ItemStack item(Material material, Component name, List<Component> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(name.decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE));
        if (!lore.isEmpty()) meta.lore(lore.stream().map(line -> line.decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE)).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    private static Material material(String configured, Material fallback) {
        Material matched = configured == null ? null : Material.matchMaterial(configured.trim());
        return matched != null && matched.isItem() ? matched : fallback;
    }

    private static Component parse(String template, Map<String, Component> values) {
        TagResolver.Builder tags = TagResolver.builder();
        values.forEach((key, value) -> tags.resolver(Placeholder.component(key, value)));
        return MINI_MESSAGE.deserialize(template == null ? "" : template, tags.build())
            .decoration(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    private static List<Component> parseLines(List<String> templates, Map<String, Component> values) {
        return templates.stream().map(line -> parse(line, values)).toList();
    }

    private static boolean isOpen(Player player, InventoryHolder holder) {
        return player.getOpenInventory().getTopInventory().getHolder() == holder;
    }

    private enum StageType { NORMAL, MILESTONE }
    private enum StageStatus { CLAIMED, CLAIMABLE, PROGRESS, LOCKED }
    private enum VoteAvailability { AVAILABLE, COOLDOWN, UNKNOWN }

    private record StreakStage(int votesRequired, StageType type, String displayName, String description,
                               List<String> rewardsDescription, List<String> commands, List<String> message) { }
    private record SiteEntry(VoteSite site, String url, VoteAvailability availability) { }
    private record SiteConfig(String name, List<String> urlLore, List<String> rewardsLore) { }

    private static final class MainMenuHolder implements InventoryHolder {
        private Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class SiteMenuHolder implements InventoryHolder {
        private Inventory inventory;
        private final Map<Integer, SiteEntry> sites = new HashMap<>();
        private int page;
        private int pageCount;
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class StreakMenuHolder implements InventoryHolder {
        private Inventory inventory;
        private final Map<Integer, Integer> stages = new HashMap<>();
        @Override public Inventory getInventory() { return inventory; }
    }
}
