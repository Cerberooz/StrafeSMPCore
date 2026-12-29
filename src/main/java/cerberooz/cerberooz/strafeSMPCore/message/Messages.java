package cerberooz.cerberooz.strafeSMPCore.message;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.ChatColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public final class Messages {
    private static final String OLD_DEFAULT_PREFIX = "<dark_gray>[<#22d3ee>Strafe<white>SMP<dark_gray>] <reset>";
    private static final String PREVIOUS_DEFAULT_PREFIX = "<dark_gray>[<white>Strafe<gradient:#5555ff:#0000aa>SMP</gradient><dark_gray>] <reset>";
    private static final String NEW_DEFAULT_PREFIX = "<bold><#FFFFFF>ꜱᴛʀᴀꜰᴇ</#FFFFFF><gradient:#7DF9FF:#00C2E8>ᴍᴄ</gradient></bold> <dark_gray>»</dark_gray>";
    private static final String LEGACY_TEAM_HELP_DEFAULT = "&b/team create <name> &7| &b/team name <name> &7| &b/team prefix <prefix> &7| &b/team invite <player> &7| &b/team accept &7| &b/team leave &7| &b/team info [player|team name|prefix] &7| &b/team battle [team|history]";
    private static final String OLD_TEAM_HELP_DEFAULT = "<reset><aqua>/team create \\<name> <reset><gray>| <reset><aqua>/team name \\<name> <reset><gray>| <reset><aqua>/team prefix \\<prefix> <reset><gray>| <reset><aqua>/team invite \\<player> <reset><gray>| <reset><aqua>/team accept <reset><gray>| <reset><aqua>/team join \\<team name|player name> (admin) <reset><gray>| <reset><aqua>/team leave <reset><gray>| <reset><aqua>/team kick \\<player> <reset><gray>| <reset><aqua>/team info [player|team name|prefix] <reset><gray>| <reset><aqua>/team battle [team|history]";
    private static final Map<String, String> LEGACY_TEAM_INFO_DEFAULTS = Map.ofEntries(
        Map.entry("info-title", "&8======== &b%team% &8========"),
        Map.entry("info-prefix", "&7Prefix: &f[%prefix%]"),
        Map.entry("info-owner", "&7Owner: &f%owner%"),
        Map.entry("info-ranking", "&7Ranking: %rank%"),
        Map.entry("info-points", "&7Points: %points%"),
        Map.entry("info-members", "&7Members:"),
        Map.entry("info-member", "  %status%%player% &8(%role%)"),
        Map.entry("info-footer", "&8================================"),
        Map.entry("info-rank-value", "&f#%rank%"),
        Map.entry("info-points-value", "&b%points%"));
    private static final String PREVIOUS_QUEUE_ANNOUNCEMENT = "<dark_gray>━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━<newline><gradient:#B66DFF:#22D3EE><bold>TEAM BATTLE</bold></gradient><newline><gray>A team is looking for a ranked battle.<newline><yellow>/team battle <gray>to queue your team and join the search.<newline><dark_gray>━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━";
    private static final Map<String, String> OLD_TEAM_INFO_DEFAULTS = Map.ofEntries(
        Map.entry("info-title", "<reset><dark_gray>======== <reset><aqua>%team% <reset><dark_gray>========"),
        Map.entry("info-prefix", "<reset><gray>Prefix: <reset><white>[%prefix%]"),
        Map.entry("info-owner", "<reset><gray>Owner: <reset><white>%owner%"),
        Map.entry("info-ranking", "<reset><gray>Ranking: %rank%"),
        Map.entry("info-points", "<reset><gray>Points: %points%"),
        Map.entry("info-members", "<reset><gray>Members:"),
        Map.entry("info-member", "  %status%%player% <reset><dark_gray>(%role%)"),
        Map.entry("info-footer", "<reset><dark_gray>================================"),
        Map.entry("info-rank-value", "<reset><white>#%rank%"),
        Map.entry("info-points-value", "<reset><aqua>%points%"));
    private static final Map<String, String> PREVIOUS_TEAM_INFO_DEFAULTS = Map.ofEntries(
        Map.entry("info-title", "<reset><gold><bold>Team Info <dark_blue>✦ <white>%team%"),
        Map.entry("info-prefix", "<reset><dark_blue>┃ <gold>Prefix <dark_gray>› <blue>[%prefix%<blue>]"),
        Map.entry("info-owner", "<reset><dark_blue>┃ <gold>Owner <dark_gray>› <white>%owner%"),
        Map.entry("info-ranking", "<reset><dark_blue>┃ <gold>Rank <dark_gray>› %rank%"),
        Map.entry("info-points", "<reset><dark_blue>┃ <gold>Points <dark_gray>› %points%"),
        Map.entry("info-members", "<reset><dark_blue>┃ <gold><bold>Members</bold>"),
        Map.entry("info-member", "<reset><dark_blue>┃   <blue>• %status%%player% <dark_gray>(%role%)"),
        Map.entry("info-footer", "<reset><dark_blue>━━━━━━━━━━━━━━━━━━━━━━━━━━━━"),
        Map.entry("info-rank-value", "<reset><gold>#%rank%"),
        Map.entry("info-points-value", "<reset><aqua>%points%"));
    private static final Map<String, String> CURRENT_TEAM_INFO_DEFAULTS = Map.ofEntries(
        Map.entry("info-title", "<reset><gold><bold>TEAM INFO</bold>"),
        Map.entry("info-name", "<reset><dark_blue>┃ <aqua>✦ <white><bold>%team%</bold>"),
        Map.entry("info-prefix", "<reset><dark_blue>┃ <gold>Prefix <dark_gray>» <white>[<blue>%prefix%</blue><white>]"),
        Map.entry("info-owner", "<reset><dark_blue>┃ <gold>Owner <dark_gray>» <white>%owner%"),
        Map.entry("info-ranking", "<reset><dark_blue>┃ <gold>Rank <dark_gray>» %rank%"),
        Map.entry("info-points", "<reset><dark_blue>┃ <gold>Points <dark_gray>» %points%"),
        Map.entry("info-members", "<reset><dark_blue>┣━ <gold><bold>MEMBERS</bold> <dark_gray>(%count%)"),
        Map.entry("info-member", "<reset><dark_blue>┃  <blue>• %status%%player% <dark_gray>· <gray>%role%"),
        Map.entry("info-footer", "<reset><dark_blue>╰━━━━━━━━━━━━━━━━━━━━━━━━━━━━"),
        Map.entry("info-rank-value", "<reset><gold>#%rank%"),
        Map.entry("info-points-value", "<reset><aqua>%points%"),
        Map.entry("info-disabled", "<reset><dark_gray>Disabled"),
        Map.entry("info-online", "<reset><green>"),
        Map.entry("info-offline", "<reset><gray>"));
    private static final Map<String, String> PREVIOUS_SIMPLE_TEAM_INFO_DEFAULTS = Map.ofEntries(
        Map.entry("info-member", "<reset><gold>  • %status%%player% <reset><dark_gray>· <reset><gray>%role%"),
        Map.entry("info-online", "<reset><aqua>"),
        Map.entry("info-offline", "<reset><aqua>"));
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEGACY_AMPERSAND = LegacyComponentSerializer.legacyAmpersand();
    private static final LegacyComponentSerializer LEGACY_OUTPUT = LegacyComponentSerializer.builder()
        .character('§').hexColors().useUnusualXRepeatedCharacterHexFormat().build();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Pattern LEGACY_CODE = Pattern.compile("(?i)&(?:[0-9a-fk-or]|#[0-9a-f]{6})");

    private final JavaPlugin plugin;
    private YamlConfiguration messages;

    public Messages(JavaPlugin plugin) {
        this.plugin = plugin;
        File file = new File(plugin.getDataFolder(), "messages.yml");
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.updateUnchecked(plugin, "messages.yml");
        this.messages = YamlConfiguration.loadConfiguration(file);
        applyDefaults(this.messages);
    }

    public void reload() throws Exception {
        File file = new File(plugin.getDataFolder(), "messages.yml");
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin, "messages.yml");
        YamlConfiguration updated = new YamlConfiguration();
        updated.load(file);
        applyDefaults(updated);
        this.messages = updated;
    }

    private void migrateDefaultStyles(File file) throws IOException {
        String original = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        String newLine = "prefix: \"" + NEW_DEFAULT_PREFIX + "\"";
        String updated = original
            .replace("/strafe points", "/strafe tiers")
            .replace("items|reload|points|history", "items|reload|tiers|history")
            .replace("prefix: \"" + OLD_DEFAULT_PREFIX + "\"", newLine)
            .replace("prefix: \"" + PREVIOUS_DEFAULT_PREFIX + "\"", newLine);
        YamlConfiguration existing = YamlConfiguration.loadConfiguration(file);
        String existingTeamHelp = existing.getString("team.help");
        if (OLD_TEAM_HELP_DEFAULT.equals(existingTeamHelp) || LEGACY_TEAM_HELP_DEFAULT.equals(existingTeamHelp)) {
            String oldYaml = LEGACY_TEAM_HELP_DEFAULT.equals(existingTeamHelp)
                ? LEGACY_TEAM_HELP_DEFAULT : OLD_TEAM_HELP_DEFAULT.replace("\\", "\\\\");
            updated = updated.replace("  help: \"" + oldYaml + "\"",
                "  help: \"" + bundledTeamHelpTitle() + "\"");
        }
        try (InputStream stream = plugin.getResource("messages.yml")) {
            if (stream == null) throw new IllegalStateException("Bundled messages.yml is missing");
            YamlConfiguration bundled = YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
            String previousNameRule = "<reset><red>Team names must be 1-%length% visible characters using letters, numbers, spaces, underscores, or dashes. Use & codes for colors.";
            if (previousNameRule.equals(existing.getString("team.invalid-name"))) {
                updated = updated.replace(previousNameRule, bundled.getString("team.invalid-name"));
            }
            String oldChecking = "<reset><yellow>Checking your account before entering the battle queue.";
            if (oldChecking.equals(existing.getString("account.checking"))) {
                updated = updated.replace(oldChecking, bundled.getString("account.checking"));
            }
            String previousFetching = "<reset><yellow>StrafeTiers is fetching authentication status";
            for (String key : List.of("checking", "fetching")) {
                if (previousFetching.equals(existing.getString("account." + key))) {
                    updated = updated.replace("  " + key + ": \"" + previousFetching + "\"",
                        "  " + key + ": \"" + bundled.getString("account." + key) + "\"");
                }
            }
            Map<String, String> previousSoloResults = Map.of(
                "solo-win", "<reset><green>You defeated <reset><white>%opponent%<reset><green>. Gather loot for %seconds% seconds.",
                "solo-loss", "<reset><red>You were defeated by <reset><white>%opponent%<reset><red>."
            );
            for (Map.Entry<String, String> entry : previousSoloResults.entrySet()) {
                String key = entry.getKey();
                String oldValue = entry.getValue();
                if (!oldValue.equals(existing.getString("battle." + key))) continue;
                updated = updated.replace("  " + key + ": \"" + oldValue + "\"",
                    "  " + key + ": \"" + bundled.getString("battle." + key) + "\"");
            }
            if (PREVIOUS_QUEUE_ANNOUNCEMENT.equals(existing.getString("battle.public-queue-announcement"))) {
                updated = updated.replace(PREVIOUS_QUEUE_ANNOUNCEMENT, bundled.getString("battle.public-queue-announcement"));
            }
            for (Map<String, String> previousDefaults : List.of(LEGACY_TEAM_INFO_DEFAULTS, OLD_TEAM_INFO_DEFAULTS, PREVIOUS_TEAM_INFO_DEFAULTS, CURRENT_TEAM_INFO_DEFAULTS, PREVIOUS_SIMPLE_TEAM_INFO_DEFAULTS)) {
                for (Map.Entry<String, String> entry : previousDefaults.entrySet()) {
                    String key = entry.getKey();
                    String oldValue = entry.getValue();
                    if (!oldValue.equals(existing.getString("team." + key))) continue;
                    String newValue = bundled.getString("team." + key);
                    if (newValue == null) continue;
                    updated = updated.replace("  " + key + ": \"" + oldValue + "\"",
                        "  " + key + ": \"" + newValue + "\"");
                }
            }
        }
        if (!updated.equals(original)) Files.writeString(file.toPath(), updated, StandardCharsets.UTF_8);
        // Upgrade only the previous shipped queue descriptions, preserving custom lore.
        YamlConfiguration migrated = YamlConfiguration.loadConfiguration(file);
        boolean changed = false;
        try (InputStream stream = plugin.getResource("messages.yml")) {
            if (stream == null) throw new IllegalStateException("Bundled messages.yml is missing");
            YamlConfiguration bundled = YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
            Map<String, List<String>> previousLore = Map.of(
                "battle.gui.solo-queue-lore", List.of("<reset><gray>Search for a 1v1 ranked duel.", "<reset><gray>Uses the configured battle arena.", "<reset><gray>Teammates will not be matched.", "", "<reset><gray>Your points: <reset><aqua>%points%", "<reset><green>Click to enter queue."),
                "battle.gui.ranked-lore", List.of("<reset><gray>Search for another team.", "<reset><gray>Choose who plays before queueing.", "", "<reset><gray>Online Members: <reset><green>%online%", "<reset><gray>Minimum Active: <reset><white>%minimum%", "", "<reset><gray>Ranked battles affect:", "<reset><aqua>Team Points", "<reset><aqua>Team Ranking", "", "<reset><green>Click to choose your roster.")
            );
            for (var entry : previousLore.entrySet()) if (entry.getValue().equals(migrated.getStringList(entry.getKey()))) {
                migrated.set(entry.getKey(), bundled.getStringList(entry.getKey())); changed = true;
            }
            if ("<reset><red>That player is not in a team.".equals(migrated.getString("team.target-no-team"))) {
                migrated.set("team.target-no-team", bundled.getString("team.target-no-team")); changed = true;
            }
        }
        if (changed) migrated.save(file);
    }

    private String bundledTeamHelpTitle() {
        try (InputStream stream = plugin.getResource("messages.yml")) {
            if (stream == null) return "<reset><aqua>/TEAM";
            return YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8)).getString("team.help", "<reset><aqua>/TEAM");
        } catch (IOException error) {
            return "<reset><aqua>/TEAM";
        }
    }

    private void applyDefaults(YamlConfiguration target) {
        try (InputStream stream = plugin.getResource("messages.yml")) {
            if (stream == null) throw new IllegalStateException("Bundled messages.yml is missing");
            target.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8)));
            Map.of(
                "team.chat.format", "<dark_gray>[<aqua>Team<dark_gray>] <white>%player% <dark_gray>» <white>%message%",
                "team.chat.ally-format", "<dark_gray>[<aqua>Allies<dark_gray>] <white>[%prefix%<white>] %player% <dark_gray>» <white>%message%"
            ).forEach((key, previous) -> {
                if (previous.equals(target.getString(key))) target.set(key, target.getDefaults().getString(key));
            });
            Map<String, String> previousLabels = Map.of(
                "custom-items.mole.invalid-target", "<reset><red>You cannot use Moler's Dream on that player right now.",
                "custom-items.give-usage", "<reset><red>Usage: /strafe items give <pickaxe|sword|hoe|elytra|molers_dream> [player]",
                "battle.sudden-death", "<reset><red>Sudden death! The battle border is now %radius% blocks from the center. Players inside take fixed damage every second.",
                "battle.gui.queues-disabled-name", "<red>Queue Disabled",
                "battle.gui.queues-disabled-description", "<gray>Queuing is currently closed.",
                "team.echest-battle-locked", "<reset><red>Team storage cannot be opened while a member is queued or fighting.",
                "battle.queue-roster-offline", "<reset><yellow>Your ranked queue ended because a rostered player or team manager went offline.",
                "battle.roster-locked", "<reset><red>Team membership cannot change while any member is queued or in a battle."
            );
            previousLabels.forEach((key, previous) -> {
                if (previous.equals(target.getString(key))) target.set(key, target.getDefaults().getString(key));
            });
            Map<String, String> previousMoleLabels = Map.ofEntries(
                Map.entry("requires-fawe", "<reset><yellow>Moler's Dream requires FastAsyncWorldEdit."),
                Map.entry("gui-only", "<reset><gray>Get Moler's Dream from <white>/strafe items<gray>."),
                Map.entry("cooldown", "<reset><yellow>Moler's Dream is ready in %seconds%s."),
                Map.entry("busy", "<reset><yellow>Moler's Dream is unavailable right now. Try again shortly."),
                Map.entry("invalid-target", "<reset><red>You cannot use Moler's Dream on that target right now."),
                Map.entry("protected", "<reset><red>Moler's Dream cannot be used in this protected area."),
                Map.entry("protection-unavailable", "<reset><yellow>Moler's Dream cannot verify server protection right now. Check the console."),
                Map.entry("no-space", "<reset><yellow>No safe underground space was found. Your cooldown was not used."),
                Map.entry("preparing", "<reset><gray>Preparing the underground chamber..."),
                Map.entry("interrupted", "<reset><yellow>Moler's Dream was interrupted. Your cooldown was not used."),
                Map.entry("activated", "<reset><#C5B59D>Moler's Dream activated."),
                Map.entry("pulled", "<reset><#C5B59D>You were pulled underground by Moler's Dream."),
                Map.entry("retry-entry", "<reset><gray>Preparing a safe return location. Retry your teleport shortly.")
            );
            previousMoleLabels.forEach((name, previous) -> {
                String key = "custom-items.mole." + name;
                if (previous.equals(target.getString(key))) target.set(key, target.getDefaults().getString(key));
            });
            Map.of("preparing", "<reset><gray>Preparing...", "busy", "<reset><yellow>Busy. Try again.").forEach((name, previous) -> {
                String key = "custom-items.mole." + name;
                if (previous.equals(target.getString(key))) target.set(key, target.getDefaults().getString(key));
            });
            if ("<reset><gray>Activated! Stay near target to teleport".equals(target.getString("custom-items.mole.preparing")))
                target.set("custom-items.mole.preparing", target.getDefaults().getString("custom-items.mole.preparing"));
            Map.ofEntries(
                Map.entry("requires-fawe", "<reset><yellow>FAWE required."),
                Map.entry("gui-only", "<reset><gray>Use <white>/strafe items<gray>."),
                Map.entry("cooldown", "<reset><yellow>Cooldown: %seconds%s"),
                Map.entry("busy", "<reset><yellow>Target already selected!"),
                Map.entry("unavailable", "<reset><yellow>Ability unavailable."),
                Map.entry("no-arenas", "<reset><yellow>No arenas available."),
                Map.entry("arena-not-ready", "<reset><yellow>Arena not ready."),
                Map.entry("invalid-target", "<reset><red>Invalid target."),
                Map.entry("protected", "<reset><red>Protected area."),
                Map.entry("protection-unavailable", "<reset><yellow>Protection check failed."),
                Map.entry("no-space", "<reset><yellow>No safe space found."),
                Map.entry("preparing", "<reset><gray>Target selected! Stay near target to activate"),
                Map.entry("interrupted", "<reset><yellow>Cast cancelled."),
                Map.entry("activated", "<reset><#C5B59D>Mole fight started."),
                Map.entry("pulled", "<reset><#C5B59D>Pulled into a mole fight."),
                Map.entry("retry-entry", "<reset><gray>Retry teleport shortly.")
            ).forEach((name, previous) -> {
                String key = "custom-items.mole." + name;
                if (previous.equals(target.getString(key))) target.set(key, target.getDefaults().getString(key));
            });
            // Upgrade only known defaults in memory; keep administrators' customized copy.
            Map<String, String> reviewLabels = Map.of(
                "account.checking", "<reset><yellow>Fetching Authentication...",
                "account.fetching", "<reset><yellow>Fetching Authentication...",
                "custom-items.inventory-full", "<reset><yellow>Your inventory was full; the item was dropped at your feet.",
                "battle.queue-roster-left", "<reset><yellow>Stopped queuing for team battle - a roster member has left the team",
                "battle.team-leave-locked", "<reset><red>You cannot leave the team while participating in a team battle or while a team membership change is being saved.",
                "battle.arena-high-demand", "<reset><yellow>Arenas are in high demand!<newline><gray>Matchmaking might take a longer time",
                "battle.roster-locked", "<reset><red>That action affects a player assigned to a match, or a team update is pending."
            );
            reviewLabels.forEach((key, previous) -> {
                if (previous.equals(target.getString(key))) target.set(key, target.getDefaults().getString(key));
            });
            Map<String, List<String>> duplicateResultLines = Map.of(
                "battle.match-result-winner-personal", List.of("<reset><green>You have <white>%seconds% seconds <green>to gather your loot."),
                "battle.match-result-solo-winner-personal", List.of("<reset><green>You won the duel.", "<reset><green>You have <white>%seconds% seconds <green>to gather your loot."),
                "battle.match-result-draw", List.of("<reset><gray>The match ended in a draw.")
            );
            duplicateResultLines.forEach((key, duplicates) -> {
                List<String> current = target.getStringList(key);
                List<String> defaultLines = target.getDefaults().getStringList(key);
                if (current.size() > defaultLines.size() && current.stream().filter(line -> !duplicates.contains(line)).toList().equals(defaultLines))
                    target.set(key, defaultLines);
            });
            // Upgrade existing result templates as well as the bundled defaults.
            List<String> results = target.getStringList("battle.match-result-team");
            List<String> textResults = results.stream()
                .map(line -> line.replace("[+]", "🏆").replace("[x]", "☠")
                    .replace("🏆\uFE0F", "🏆").replace("💀\uFE0F", "☠")
                    .replace("💀", "☠").replace("☠\uFE0F", "☠"))
                .toList();
            if (!textResults.equals(results)) target.set("battle.match-result-team", textResults);
            if ("<reset><red>That action affects a queued or battling player, or a team update is pending.".equals(target.getString("battle.roster-locked")))
                target.set("battle.roster-locked", target.getDefaults().getString("battle.roster-locked"));
            // Apply command changes to existing help lists as well as fresh configurations.
            List<String> memberHelp = target.getStringList("team.help-commands-members");
            List<String> updatedHelp = memberHelp.stream()
                .filter(line -> !Pattern.compile("(?i)/team\\s+join\\b").matcher(line).find())
                .map(line -> line.matches("(?i).*/team\\s+(accept|decline)\\s*") ? line.stripTrailing() + " [player|team]" : line)
                .toList();
            if (!updatedHelp.equals(memberHelp)) target.set("team.help-commands-members", updatedHelp);
            Map.of("team.help-commands-team", "/team chat", "team.help-commands-allies", "/team allychat").forEach((key, command) -> {
                List<String> lines = new java.util.ArrayList<>(target.getStringList(key));
                lines.replaceAll(line -> line.contains(command) ? line.replace("[on|off|message]", "[on|off|toggle|message]") : line);
                if (lines.stream().noneMatch(line -> line.contains(command))) {
                    target.getDefaults().getStringList(key).stream().filter(line -> line.contains(command)).findFirst().ifPresent(lines::add);
                }
                target.set(key, lines);
            });
            if (OLD_TEAM_HELP_DEFAULT.equals(target.getString("team.help")) || LEGACY_TEAM_HELP_DEFAULT.equals(target.getString("team.help")))
                target.set("team.help", bundledTeamHelpTitle());
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Could not read bundled messages.yml", error);
        }
    }

    /** Chat messages retain MiniMessage hover and click events. Replacement values cannot inject tags. */
    public void send(CommandSender sender, String key, Map<String, ?> replacements) {
        sender.sendMessage(withPrefix(component(key, replacements)));
    }

    public void send(CommandSender sender, String key) { send(sender, key, Map.of()); }

    /** Sends a prebuilt component with the configured plugin prefix and its events intact. */
    public void sendComponent(CommandSender sender, Component message) {
        sender.sendMessage(withPrefix(message));
    }

    /** Sends an inline legacy-formatted message using the same configured prefix as message keys. */
    public void sendLegacy(CommandSender sender, String message) {
        sender.sendMessage(withPrefix(legacy(message)));
    }

    public void sendWithoutPrefix(CommandSender sender, String key, Map<String, ?> replacements) {
        sender.sendMessage(component(key, replacements));
    }

    public void sendWithoutPrefix(CommandSender sender, String key) { sendWithoutPrefix(sender, key, Map.of()); }

    /** Build one immutable chat component for delivery to several recipients. */
    public Component componentWithoutPrefix(String key, Map<String, ?> replacements) { return component(key, replacements); }

    /** Server-wide announcements retain interactive command links and omit the chat prefix. */
    public void broadcastWithoutPrefix(String key) {
        Bukkit.broadcast(component(key, Map.of()));
    }

    /** Legacy strings are used where the Bukkit API still expects a String, such as inventory titles. */
    public String get(String key) {
        return LEGACY_OUTPUT.serialize(withPrefix(component(key, Map.of())));
    }

    public String raw(String key) { return LEGACY_OUTPUT.serialize(component(key, Map.of())); }

    public String text(String key, Map<String, ?> replacements) {
        return LEGACY_OUTPUT.serialize(component(key, replacements));
    }

    public List<String> list(String key) {
        return messages.getStringList(key).stream()
            .map(line -> LEGACY_OUTPUT.serialize(render(line, Map.of())))
            .toList();
    }

    public List<String> lines(String key, Map<String, ?> replacements) {
        return messages.getStringList(key).stream()
            .map(line -> LEGACY_OUTPUT.serialize(render(line, replacements)))
            .toList();
    }

    /** Chat delivery retains font choices, which cannot be represented by legacy strings. */
    public List<Component> componentLines(String key, Map<String, ?> replacements) {
        return messages.getStringList(key).stream().map(line -> render(line, replacements)).toList();
    }

    private Component component(String key, Map<String, ?> replacements) {
        return render(messages.getString(key, key.equals("prefix") ? "" : "<red>Missing message: " + key), replacements);
    }

    private Component withPrefix(Component message) {
        Component prefix = component("prefix", Map.of());
        String visible = PLAIN.serialize(prefix);
        if (!visible.isEmpty() && !Character.isWhitespace(visible.charAt(visible.length() - 1))) {
            prefix = prefix.append(Component.space());
        }
        return prefix.append(message);
    }

    private Component render(String template, Map<String, ?> replacements) {
        template = formatMmr(template, replacements);
        if (LEGACY_CODE.matcher(template).find() || template.indexOf('§') >= 0) {
            String expanded = template;
            for (Map.Entry<String, ?> entry : replacements.entrySet()) {
                expanded = expanded.replace("%" + entry.getKey() + "%", String.valueOf(entry.getValue()));
            }
            return legacy(expanded);
        }
        TagResolver.Builder tags = TagResolver.builder();
        String resolved = template;
        int index = 0;
        for (Map.Entry<String, ?> entry : replacements.entrySet()) {
            String tag = "strafe_value_" + index++;
            resolved = resolved.replace("%" + entry.getKey() + "%", "<" + tag + ">");
            Object value = entry.getValue();
            tags.resolver(Placeholder.component(tag,
                value instanceof Component component ? component : legacy(String.valueOf(value))));
        }
        return MINI_MESSAGE.deserialize(resolved, tags.build());
    }

    private static String formatMmr(String template, Map<String, ?> replacements) {
        boolean legacyTemplate = LEGACY_CODE.matcher(template).find() || template.indexOf('§') >= 0;
        for (Map.Entry<String, ?> entry : replacements.entrySet()) {
            String key = entry.getKey();
            if (!(key.equals("points") || key.equals("points_a") || key.equals("points_b") || key.endsWith("_points"))) continue;
            String value = ChatColor.stripColor(ChatColor.translateAlternateColorCodes('&', String.valueOf(entry.getValue())));
            // Rating deltas (+/-), disabled states and history text keep their own formatting.
            if (value == null || !value.matches("[0-9]+(?:,[0-9]{3})*")) continue;
            String token = "%" + key + "%";
            String codes = "(?:<[^>]+>|[&§][0-9a-fk-or]|&#[0-9a-f]{6})*";
            template = template.replaceAll("(?i)\\[" + codes + Pattern.quote(token) + codes + "\\]",
                java.util.regex.Matcher.quoteReplacement(token));
            template = template.replace(token, legacyTemplate ? "&b[" + token + "]&r" : "<aqua>[" + token + "]</aqua>");
        }
        return template;
    }

    private static Component legacy(String value) {
        return LEGACY_AMPERSAND.deserialize(value.replace('§', '&'));
    }

    /** Team labels use legacy strings, including RGB colors compiled from prefix MiniMessage. */
    public static String color(String text) {
        String value = text == null ? "" : text;
        if (value.contains("&#") || value.contains("§#")) return LEGACY_OUTPUT.serialize(legacy(value.replace('§', '&')));
        return ChatColor.translateAlternateColorCodes('&', value);
    }
}
