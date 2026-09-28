package cerberooz.cerberooz.strafeSMPCore.message;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

public final class Messages {
    private final JavaPlugin plugin;
    private YamlConfiguration messages;

    public Messages(JavaPlugin plugin) {
        this.plugin = plugin;
        File file = new File(plugin.getDataFolder(), "messages.yml");
        if (!file.exists()) plugin.saveResource("messages.yml", false);
        this.messages = YamlConfiguration.loadConfiguration(file);
        applyDefaults(this.messages);
    }

    public void reload() throws Exception {
        File file = new File(plugin.getDataFolder(), "messages.yml");
        YamlConfiguration updated = new YamlConfiguration();
        updated.load(file);
        applyDefaults(updated);
        this.messages = updated;
    }

    private void applyDefaults(YamlConfiguration target) {
        try (InputStream stream = plugin.getResource("messages.yml")) {
            if (stream == null) throw new IllegalStateException("Bundled messages.yml is missing");
            target.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8)));
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Could not read bundled messages.yml", error);
        }
    }

    public String get(String key) {
        String prefix = color(messages.getString("prefix", ""));
        return prefix + color(messages.getString(key, "&cMissing message: " + key));
    }

    public String raw(String key) { return color(messages.getString(key, "")); }

    public String text(String key, Map<String, ?> replacements) {
        String text = messages.getString(key, "&cMissing message: " + key);
        for (Map.Entry<String, ?> entry : replacements.entrySet()) text = text.replace("%" + entry.getKey() + "%", String.valueOf(entry.getValue()));
        return color(text);
    }

    public void send(CommandSender sender, String key, Map<String, ?> replacements) {
        String message = get(key);
        for (Map.Entry<String, ?> entry : replacements.entrySet()) message = message.replace("%" + entry.getKey() + "%", String.valueOf(entry.getValue()));
        sender.sendMessage(color(message));
    }

    public void send(CommandSender sender, String key) { sender.sendMessage(get(key)); }

    public List<String> list(String key) {
        return messages.getStringList(key).stream().map(Messages::color).toList();
    }

    public List<String> lines(String key, Map<String, ?> replacements) {
        return messages.getStringList(key).stream().map(line -> {
            for (Map.Entry<String, ?> entry : replacements.entrySet()) line = line.replace("%" + entry.getKey() + "%", String.valueOf(entry.getValue()));
            return color(line);
        }).toList();
    }

    public static String color(String text) {
        return ChatColor.translateAlternateColorCodes('&', text == null ? "" : text);
    }
}
