package cerberooz.cerberooz.strafeSMPCore.team;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Loads the editable label blacklists independently from the main plugin configuration. */
public final class BlacklistWordsConfig {
    private final JavaPlugin plugin;
    private final File file;
    private volatile Rules rules = new Rules(List.of(), List.of());

    public BlacklistWordsConfig(JavaPlugin plugin) throws Exception {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "blacklist_words.yml");
        if (!file.exists()) {
            plugin.saveResource("blacklist_words.yml", false);
            migrateLegacyLists();
        }
        reload();
    }

    public List<String> names() { return rules.names(); }
    public List<String> prefixes() { return rules.prefixes(); }

    public void reload() throws Exception {
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin, "blacklist_words.yml");
        YamlConfiguration loaded = new YamlConfiguration();
        loaded.load(file);
        rules = new Rules(readTerms(loaded, "name-blacklist"), readTerms(loaded, "prefix-blacklist"));
    }

    private void migrateLegacyLists() throws Exception {
        File oldConfigFile = new File(plugin.getDataFolder(), "config.yml");
        if (!oldConfigFile.exists()) return;
        YamlConfiguration oldConfig = new YamlConfiguration();
        oldConfig.load(oldConfigFile);
        boolean oldNames = oldConfig.isList("teams.name-blacklist");
        boolean oldPrefixes = oldConfig.isList("teams.prefix-blacklist");
        if (!oldNames && !oldPrefixes) return;

        YamlConfiguration destination = new YamlConfiguration();
        destination.load(file);
        if (oldNames) destination.set("name-blacklist", readTerms(oldConfig, "teams.name-blacklist"));
        if (oldPrefixes) destination.set("prefix-blacklist", readTerms(oldConfig, "teams.prefix-blacklist"));
        destination.options().header("StrafeSMPCore team label blacklists. Prefix an entry with = for whole-word matching.\n"
            + "Lists migrated from config.yml; edit this file from now on.");
        destination.save(file);
        plugin.getLogger().info("Migrated team label blacklists to blacklist_words.yml. Old config.yml lists are ignored.");
    }

    private static List<String> readTerms(YamlConfiguration configuration, String path) {
        if (!configuration.isList(path)) throw new IllegalArgumentException(path + " must be a YAML list");
        List<String> terms = new ArrayList<>();
        for (Object entry : configuration.getList(path)) {
            if (!(entry instanceof String) && !(entry instanceof Number)) {
                throw new IllegalArgumentException(path + " entries must be words or phrases");
            }
            terms.add(String.valueOf(entry));
        }
        return List.copyOf(terms);
    }

    private record Rules(List<String> names, List<String> prefixes) {}
}
