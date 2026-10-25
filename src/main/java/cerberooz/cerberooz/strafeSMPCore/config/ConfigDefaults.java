package cerberooz.cerberooz.strafeSMPCore.config;

import org.bukkit.plugin.java.JavaPlugin;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.representer.Representer;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.util.*;

/** Additive updates to bundled YAML. Existing scalars, nulls and entire lists are authoritative. */
public final class ConfigDefaults {
    private ConfigDefaults() {}

    private static final Map<String, String> FILES = Map.ofEntries(
            Map.entry("config.yml", "config.yml"), Map.entry("database.yml", "database.yml"),
            Map.entry("messages.yml", "messages.yml"), Map.entry("custom_items.yml", "custom_items.yml"),
            Map.entry("death_messages.yml", "death_messages.yml"), Map.entry("matches/tabs.yml", "matches/tabs.yml"),
            Map.entry("media/config.yml", "media/config.yml"), Map.entry("media/rewards.yml", "media/rewards.yml"),
            Map.entry("voting/voting_sites.yml", "Voting/voting_sites.yml"),
            Map.entry("voting/streaks.yml", "Vote/streaks.yml"));

    public static void updateAll(JavaPlugin plugin) throws IOException {
        for (var entry : FILES.entrySet()) update(plugin, entry.getKey(), entry.getValue());
        // blacklist_words.yml is updated by its loader after legacy blacklist imports.
    }

    public static void update(JavaPlugin plugin, String resource) throws IOException {
        update(plugin, resource, resource);
    }

    public static void updateUnchecked(JavaPlugin plugin, String resource) {
        try { update(plugin, resource); }
        catch (IOException error) { throw new IllegalStateException("Could not upgrade " + resource + "; existing file retained", error); }
    }

    public static synchronized void update(JavaPlugin plugin, String resource, String relativePath) throws IOException {
        Path root = plugin.getDataFolder().toPath().toAbsolutePath().normalize();
        Path file = root.resolve(relativePath).normalize();
        if (!file.startsWith(root)) throw new IOException("Configuration path outside plugin directory");
        String defaults;
        try (InputStream input = plugin.getResource(resource)) {
            if (input == null) throw new IOException("Missing bundled configuration: " + resource);
            defaults = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        boolean exists = Files.exists(file);
        String original = exists ? Files.readString(file, StandardCharsets.UTF_8) : "";
        String output;
        int added;
        try {
            LoaderOptions loader = new LoaderOptions();
            loader.setProcessComments(true);
            loader.setAllowDuplicateKeys(false);
            DumperOptions dumper = new DumperOptions();
            dumper.setProcessComments(true);
            dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            dumper.setIndent(2);
            dumper.setSplitLines(false);
            Yaml yaml = new Yaml(new SafeConstructor(loader), new Representer(dumper), dumper, loader);
            Map<?, ?> bundled = mapping(yaml.load(defaults), resource);
            if (!exists) { output = defaults; added = bundled.size(); }
            else {
                Object loaded = yaml.load(original);
                Map<?, ?> values = mapping(loaded, relativePath);
                Node current = yaml.compose(new StringReader(original));
                Node source = yaml.compose(new StringReader(defaults));
                // A blank file represents an empty configuration; an explicit non-map is invalid.
                if (current == null) { output = defaults; added = bundled.size(); }
                else {
                    added = merge((MappingNode) current, (MappingNode) source, values);
                    if (added == 0) return;
                    StringWriter writer = new StringWriter();
                    yaml.serialize(current, writer);
                    output = writer.toString();
                    yaml.load(output); // Validate before backing up/replacing any user file.
                }
            }
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid YAML in " + relativePath + "; file was not replaced", invalid);
        }
        Files.createDirectories(file.getParent());
        if (exists) {
            Path backup = root.resolve("config-backups").resolve(UUID.randomUUID().toString()).resolve(relativePath);
            Files.createDirectories(backup.getParent());
            Files.copy(file, backup, StandardCopyOption.COPY_ATTRIBUTES);
        }
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".upgrade.tmp");
        try {
            Files.writeString(temporary, output, StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
        plugin.getLogger().info((exists ? "Added missing settings to " : "Created configuration ") + relativePath
                + (exists ? " (" + added + " keys; original saved in config-backups)." : "."));
    }

    private static Map<?, ?> mapping(Object value, String file) {
        if (value == null) return Map.of();
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException(file + " must contain a YAML mapping");
        return map;
    }

    private static int merge(MappingNode target, MappingNode source, Map<?, ?> existing) {
        Map<String, Node> nodes = new HashMap<>();
        for (NodeTuple tuple : target.getValue()) {
            if (!(tuple.getKeyNode() instanceof ScalarNode key)) throw new IllegalArgumentException("Configuration keys must be scalars");
            nodes.put(key.getValue(), tuple.getValueNode());
        }
        int added = 0;
        for (NodeTuple tuple : source.getValue()) {
            ScalarNode key = (ScalarNode) tuple.getKeyNode();
            if (!existing.containsKey(key.getValue())) {
                target.getValue().add(tuple); added++;
            } else if (nodes.get(key.getValue()) instanceof MappingNode current
                    && tuple.getValueNode() instanceof MappingNode defaults
                    && existing.get(key.getValue()) instanceof Map<?, ?> values) {
                added += merge(current, defaults, values);
            }
        }
        return added;
    }
}
