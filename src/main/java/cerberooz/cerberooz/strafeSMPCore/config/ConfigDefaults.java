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

/** Additive YAML updates with a targeted upgrade for the old default team storage progression. */
public final class ConfigDefaults {
    private ConfigDefaults() {}

    private static final Map<String, String> FILES = Map.ofEntries(
            Map.entry("axir-discord.yml", "axir-discord.yml"),
            Map.entry("config.yml", "config.yml"), Map.entry("database.yml", "database.yml"),
            Map.entry("rtpq.yml", "rtpq.yml"),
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
                    if (resource.equals("config.yml")) {
                        added += upgradeTeamStorageDefaults((MappingNode) current, (MappingNode) source);
                        added += upgradeTeamBenefitDefaults((MappingNode) current, (MappingNode) source);
                        added += upgradeMoneyBoostSubtitle((MappingNode) current, (MappingNode) source);
                    }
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

    /** Only the complete old 1/2/3/4/5 progression is replaced; customized capacities stay authoritative. */
    private static int upgradeTeamStorageDefaults(MappingNode current, MappingNode bundled) {
        String[] tiers = {"copper", "iron", "gold", "diamond", "netherite"};
        List<MappingNode> targets = new ArrayList<>();
        List<Node> replacements = new ArrayList<>();
        for (int i = 0; i < tiers.length; i++) {
            Node target = child(current, "teams", "ranks", tiers[i]);
            Node old = child(target, "enderchest-rows");
            Node replacement = child(bundled, "teams", "ranks", tiers[i], "enderchest-rows");
            if (!(target instanceof MappingNode mapping) || !(old instanceof ScalarNode scalar)
                    || !scalar.getValue().equals(Integer.toString(i + 1)) || replacement == null) return 0;
            targets.add(mapping); replacements.add(replacement);
        }
        for (int i = 0; i < targets.size(); i++) {
            List<NodeTuple> entries = targets.get(i).getValue();
            for (int j = 0; j < entries.size(); j++) {
                NodeTuple entry = entries.get(j);
                if (entry.getKeyNode() instanceof ScalarNode key && key.getValue().equals("enderchest-rows")) {
                    entries.set(j, new NodeTuple(entry.getKeyNode(), replacements.get(i))); break;
                }
            }
        }
        return tiers.length;
    }

    private static Node child(Node node, String... keys) {
        for (String key : keys) {
            if (!(node instanceof MappingNode mapping)) return null;
            node = mapping.getValue().stream().filter(entry -> entry.getKeyNode() instanceof ScalarNode scalar
                    && scalar.getValue().equals(key)).map(NodeTuple::getValueNode).findFirst().orElse(null);
        }
        return node;
    }

    /** Update the old default subtitle while preserving customized lore. */
    private static int upgradeMoneyBoostSubtitle(MappingNode current,MappingNode bundled) {
        int changed=0;
        for(String key:List.of("lore","locked-lore")) {
            Node old=child(current,"teams","benefits","money",key),replacement=child(bundled,"teams","benefits","money",key);
            if(old instanceof org.yaml.snakeyaml.nodes.SequenceNode target&&replacement instanceof org.yaml.snakeyaml.nodes.SequenceNode source
                &&!target.getValue().isEmpty()&&!source.getValue().isEmpty()&&target.getValue().getFirst() instanceof ScalarNode line
                &&line.getValue().equals("&8Earn more together")) {
                target.getValue().set(0,source.getValue().getFirst());changed++;
            }
        }
        return changed;
    }

    /** Replace only the exact previous reward defaults; custom rewards and commands are retained. */
    private static int upgradeTeamBenefitDefaults(MappingNode current,MappingNode bundled) {
        Node node=child(current,"teams","benefits","key-all");
        if(!(node instanceof MappingNode target))return 0;
        Node description=child(target,"reward-description"),commands=child(target,"commands");
        if(!(description instanceof ScalarNode scalar)||!scalar.getValue().equals("1 Rare Key per eligible member")
            ||!(commands instanceof org.yaml.snakeyaml.nodes.SequenceNode list)||list.getValue().size()!=1
            ||!(list.getValue().getFirst() instanceof ScalarNode command)||!command.getValue().equals("crates key give %player% rare 1"))return 0;
        for(int index=0;index<target.getValue().size();index++) {
            NodeTuple entry=target.getValue().get(index);
            if(entry.getKeyNode() instanceof ScalarNode key&&Set.of("commands","reward-description").contains(key.getValue()))
                target.getValue().set(index,new NodeTuple(entry.getKeyNode(),child(bundled,"teams","benefits","key-all",key.getValue())));
        }
        return 2;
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
