package cerberooz.cerberooz.strafeSMPCore.pack;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;

/** Disk work runs on the pack editor's single background worker. */
final class ManagedPackStore {
    static final String GENERATED = "strafe_pack";
    private static final String GENERATED_ITEMS = "items/strafe_pack_manager.yml";
    static final String ITEM_PREFIX = "strafe_pack_";
    static final int MAX_ITEMS = 256;
    private static final int MAX_FILES = 4096;
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final Pattern ID = Pattern.compile("[a-z0-9_]{1,40}");
    private final Path root;

    record Item(String id, Material material, int cmd, String parent, String model, String texture,
                String blockModel, String blockTexture, int variation, String equipment) {
        boolean block() { return !blockModel.isEmpty() || !blockTexture.isEmpty(); }
        String oraxenId() { return ITEM_PREFIX + id; }
    }
    record Catalog(Map<String, Path> files, List<String> models, List<String> textures, List<String> equipment,
                   Map<String, List<String>> completions, Map<String, byte[]> rewritten) {}
    record Snapshot(Map<String, Item> items, Catalog catalog, Map<String, ManagedGui> guis) {
        static Snapshot empty() {
            return new Snapshot(Map.of(), new Catalog(Map.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()), Map.of());
        }
    }

    ManagedPackStore(Path dataFolder) {
        root = dataFolder.resolve("pack-manager").toAbsolutePath().normalize();
    }

    Snapshot run(Path oraxen, String id, String field, String value) throws Exception {
        // A quick plugin unload/load must not race the previous worker's rollback.
        synchronized (ManagedPackStore.class) {
            return update(oraxen, id, field, value, false);
        }
    }

    Snapshot repair(Path oraxen) throws Exception {
        if (oraxen == null) throw new IOException("Enable Oraxen before repairing published pack files.");
        synchronized (ManagedPackStore.class) {
            return update(oraxen, null, null, null, true);
        }
    }

    private Snapshot update(Path oraxen, String id, String field, String value, boolean repair) throws Exception {
        checkActive();
        Files.createDirectories(root.resolve("items"));
        Files.createDirectories(root.resolve("guis"));
        Files.createDirectories(root.resolve("models"));
        Files.createDirectories(root.resolve("textures"));
        installDefaults();
        Catalog catalog = scan();
        Map<String, YamlConfiguration> definitions = definitions();
        Map<String, YamlConfiguration> guiDefinitions = definitions("guis");
        Path changed = null;
        byte[] original = null;
        if (field != null) {
            if (id == null || !ID.matcher(id).matches()) throw new IOException("Use a lowercase item ID with letters, numbers and underscores.");
            boolean gui = field.equals("create-gui") || field.startsWith("gui.") || guiDefinitions.containsKey(id);
            if (gui && definitions.containsKey(id) || !gui && guiDefinitions.containsKey(id))
                throw new IOException("That ID is already used by another pack type.");
            changed = root.resolve((gui ? "guis/" : "items/") + id + ".yml");
            original = Files.exists(changed) ? Files.readAllBytes(changed) : null;
            if (gui) {
                if (field.equals("create-gui")) {
                    if (guiDefinitions.containsKey(id)) throw new IOException("That GUI already exists.");
                    if (guiDefinitions.size() >= MAX_ITEMS) throw new IOException("Too many GUI definitions.");
                    guiDefinitions.put(id, ManagedGui.defaults());
                } else {
                    var config = guiDefinitions.get(id);
                    if (config == null) throw new IOException("GUI not found.");
                    if (field.equals("delete")) guiDefinitions.remove(id);
                    else if (field.startsWith("gui.")) config.set(field.substring(4), value.equals("none") ? null : value);
                    else throw new IOException("Use GUI settings for this definition.");
                }
            } else if (field.equals("create")) {
                if (definitions.containsKey(id)) throw new IOException("That item already exists.");
                if (definitions.size() >= MAX_ITEMS) throw new IOException("The pack supports up to " + MAX_ITEMS + " definitions.");
                YamlConfiguration item = new YamlConfiguration();
                item.set("material", "PAPER");
                item.set("item.parent", "minecraft:item/generated");
                definitions.put(id, item);
            } else {
                YamlConfiguration item = definitions.get(id);
                if (item == null) throw new IOException("Item not found.");
                if (field.equals("delete")) definitions.remove(id);
                else {
                    item.set(field, value.equals("none") ? null : value);
                    if (field.equals("item.texture")) item.set("item.model", null);
                    if (field.equals("item.model")) item.set("item.texture", null);
                    if (field.equals("block.texture")) item.set("block.model", null);
                    if (field.equals("block.model")) item.set("block.texture", null);
                    if (field.equals("item.parent")) item.set("item.model", null);
                }
            }
        }

        Map<String, String> cmdOwners = new HashMap<>();
        Map<Integer, String> blockOwners = new HashMap<>();
        if (oraxen != null) externalMappings(oraxen, cmdOwners, blockOwners);
        // Reserve persisted assignments before allocating new IDs, irrespective of file order.
        for (var entry : definitions.entrySet()) {
            var config = entry.getValue();
            String key = entry.getKey();
            int cmd = config.getInt("custom-model-data", 0);
            if (cmd != 0) {
                String material = config.getString("material", "PAPER").toUpperCase(Locale.ROOT).replace("MINECRAFT:", "");
                String owner = cmdOwners.putIfAbsent(material + ":" + cmd, key);
                if (owner != null) throw new IOException(key + " conflicts with " + owner + " for material and custom model data.");
            }
            int variation = config.getInt("block.variation", -1);
            if (variation >= 0 && (!config.getString("block.model", "").isBlank() || !config.getString("block.texture", "").isBlank())) {
                String owner = blockOwners.putIfAbsent(variation, key);
                if (owner != null) throw new IOException(key + " has a block variation already used by " + owner + ".");
            }
        }
        Map<String, Item> items = new TreeMap<>();
        for (var entry : definitions.entrySet()) {
            String key = entry.getKey();
            YamlConfiguration config = entry.getValue();
            Material material = Material.matchMaterial(config.getString("material", "PAPER"));
            if (material == null || !material.isItem() || material.isAir()) throw new IOException(key + " has an invalid item material.");
            int cmd = config.getInt("custom-model-data", 0);
            if (config.contains("custom-model-data")) {
                try { cmd = Integer.parseInt(config.getString("custom-model-data")); }
                catch (NumberFormatException bad) { throw new IOException(key + " needs a numeric custom model data value."); }
            }
            if (cmd == 0) {
                cmd = 100000;
                while (cmdOwners.containsKey(material.name() + ":" + cmd)) cmd++;
            }
            if (cmd < 1 || cmd > 16777215) throw new IOException("Custom model data must be between 1 and 16777215.");
            String existing = cmdOwners.putIfAbsent(material.name() + ":" + cmd, key);
            if (existing != null && !existing.equals(key)) throw new IOException(key + " conflicts with " + existing + " for material and custom model data.");
            config.set("custom-model-data", cmd);
            String model = asset(catalog, config.getString("item.model", ""), "models", ".json");
            String texture = asset(catalog, config.getString("item.texture", ""), "textures", ".png");
            String parent = config.getString("item.parent", "minecraft:item/generated");
            if (parent.equals("generated") || parent.equals("handheld")) parent = "minecraft:item/" + parent;
            if (parent.equals("cube")) parent = "minecraft:block/cube_all";
            if (!parent.contains(":")) {
                Material vanilla = Material.matchMaterial(parent);
                if (vanilla != null && vanilla.isItem()) parent = "minecraft:item/" + vanilla.getKey().getKey();
            }
            if (!parent.matches("minecraft:(item|block)/[a-z0-9_/.-]+") || parent.contains("..")) {
                throw new IOException("Choose generated, handheld, cube or a minecraft:item/model reference.");
            }
            String blockModel = asset(catalog, config.getString("block.model", ""), "models", ".json");
            String blockTexture = asset(catalog, config.getString("block.texture", ""), "textures", ".png");
            int variation = config.getInt("block.variation", -1);
            if (!blockModel.isEmpty() || !blockTexture.isEmpty()) {
                if (variation == -1) {
                    variation = 0;
                    while (blockOwners.containsKey(variation)) variation++;
                }
                if (variation < 0 || variation > 773) throw new IOException("No free Oraxen full-block variation is available.");
                String owner = blockOwners.putIfAbsent(variation, key);
                if (owner != null && !owner.equals(key)) throw new IOException(key + " has a block variation already used by " + owner + ".");
                config.set("block.variation", variation);
            }
            String equipment = asset(catalog, config.getString("equipment.model", ""), "equipment", ".json");
            if (!equipment.isEmpty() && slot(material) == null) throw new IOException("Equipment needs an armor or elytra material.");
            // Bind short filenames once so future uploads with the same name cannot change an existing item.
            if (!model.isEmpty()) config.set("item.model", model);
            if (!texture.isEmpty()) config.set("item.texture", texture);
            if (!blockModel.isEmpty()) config.set("block.model", blockModel);
            if (!blockTexture.isEmpty()) config.set("block.texture", blockTexture);
            if (!equipment.isEmpty()) config.set("equipment.model", equipment);
            items.put(key, new Item(key, material, cmd, parent, model, texture, blockModel, blockTexture, variation, equipment));
        }
        Map<String, ManagedGui> guis = new TreeMap<>();
        for (var entry : guiDefinitions.entrySet()) {
            if (items.containsKey(entry.getKey())) throw new IOException("Pack item and GUI share an ID: " + entry.getKey());
            String texture = asset(catalog, entry.getValue().getString("texture", ""), "textures", ".png");
            if (!texture.isEmpty()) entry.getValue().set("texture", texture);
            guis.put(entry.getKey(), ManagedGui.read(entry.getKey(), entry.getValue(), texture));
        }
        LegacyGuiFonts.validate(guis.values());
        Map<String, byte[]> output = generate(items, catalog);
        for (ManagedGui gui : guis.values()) {
            if (gui.texture().isEmpty()) continue;
            String path = "pack/assets/" + GENERATED + "/font/gui/" + gui.id() + ".json";
            if (output.putIfAbsent(path, gui.fontJson()) != null) throw new IOException("GUI font asset conflicts: " + gui.id());
        }
        // Keep definitions on disk in sync with allocated CMD and block state numbers.
        Map<Path, byte[]> sources = new LinkedHashMap<>();
        for (var entry : guiDefinitions.entrySet()) {
            Path file = root.resolve("guis/" + entry.getKey() + ".yml");
            byte[] bytes = entry.getValue().saveToString().getBytes(StandardCharsets.UTF_8);
            if (!Files.exists(file) || !Arrays.equals(Files.readAllBytes(file), bytes)) sources.put(file, bytes);
        }
        for (var entry : definitions.entrySet()) {
            Path file = root.resolve("items/" + entry.getKey() + ".yml");
            byte[] bytes = entry.getValue().saveToString().getBytes(StandardCharsets.UTF_8);
            if (!Files.exists(file) || !Arrays.equals(Files.readAllBytes(file), bytes)) sources.put(file, bytes);
        }
        if (oraxen != null) {
            Path settingsFile = oraxen.resolve("settings.yml");
            requireSafe(oraxen, settingsFile);
            YamlConfiguration settings = new YamlConfiguration();
            if (Files.exists(settingsFile)) settings.load(settingsFile.toFile());
            String path = "Pack.generation.appearance.model_data_float";
            if (!settings.getBoolean(path, false)) {
                settings.set(path, true);
                sources.put(settingsFile, settings.saveToString().getBytes(StandardCharsets.UTF_8));
            }
        }
        Map<Path, byte[]> before = new LinkedHashMap<>();
        for (Path file : sources.keySet()) before.put(file, Files.exists(file) ? Files.readAllBytes(file) : null);
        if (changed != null && field.equals("delete")) before.put(changed, original);
        try {
            for (var entry : sources.entrySet()) { checkActive(); write(entry.getKey(), entry.getValue()); }
            if (changed != null && field.equals("delete")) Files.deleteIfExists(changed);
            if (oraxen != null) publish(oraxen, output, repair);
        } catch (Exception failure) {
            for (var entry : before.entrySet()) {
                try { restore(entry.getKey(), entry.getValue()); }
                catch (IOException rollback) { failure.addSuppressed(rollback); }
            }
            throw failure;
        }
        return new Snapshot(Collections.unmodifiableMap(items), catalog, Collections.unmodifiableMap(guis));
    }

    private Map<String, YamlConfiguration> definitions() throws Exception {
        return definitions("items");
    }

    private Map<String, YamlConfiguration> definitions(String folder) throws Exception {
        Map<String, YamlConfiguration> result = new TreeMap<>();
        try (Stream<Path> paths = Files.list(root.resolve(folder))) {
            for (Path file : paths.filter(path -> path.toString().endsWith(".yml")).limit(MAX_ITEMS + 1L).toList()) {
                requireSafe(root, file);
                if (Files.size(file) > 65536) throw new IOException("Item definition is too large: " + file.getFileName());
                String name = file.getFileName().toString().replaceFirst("\\.yml$", "");
                if (!ID.matcher(name).matches()) throw new IOException("Invalid item ID: " + name);
                YamlConfiguration yaml = new YamlConfiguration();
                yaml.load(file.toFile());
                result.put(name, yaml);
            }
        }
        if (result.size() > MAX_ITEMS) throw new IOException("Too many pack item definitions.");
        return result;
    }

    private void installDefaults() throws IOException {
        installDefaults("v1");
        installDefaults("rtp4");
        installDefaults("solaris");
        installDefaults("guis");
    }

    private void installDefaults(String bundle) throws IOException {
        Path marker = root.resolve(".defaults-" + bundle + "-installed");
        if (Files.exists(marker)) return;
        String prefix = "/pack-manager/";
        try (var manifest = ManagedPackStore.class.getResourceAsStream(prefix + "defaults-" + bundle + ".txt")) {
            if (manifest == null) throw new IOException("Missing bundled pack manager defaults.");
            for (String name : new String(manifest.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                checkActive();
                Path target = root.resolve(name);
                requireSafe(root, target);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var resource = ManagedPackStore.class.getResourceAsStream(prefix + name)) {
                    if (resource == null) throw new IOException("Missing bundled pack asset: " + name);
                    write(target, resource.readAllBytes());
                }
            }
        }
        write(marker, new byte[0]);
    }

    private Catalog scan() throws IOException {
        Map<String, Path> files = new TreeMap<>();
        Map<String, JsonObject> imported = new TreeMap<>();
        long total = 0;
        int scanned = 0;
        for (String folder : List.of("assets", "models", "textures")) {
            Path source = root.resolve(folder);
            if (!Files.isDirectory(source)) continue;
            try (Stream<Path> walk = Files.walk(source, 16)) {
                for (Path file : walk.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).limit(MAX_FILES + 1L).toList()) {
                    checkActive();
                    if (++scanned > MAX_FILES) throw new IOException("Too many pack files.");
                    requireSafe(root, file);
                    String local = source.relativize(file).toString().replace('\\', '/');
                    if (folder.equals("models") && !local.endsWith(".json")) continue;
                    if (folder.equals("textures") && !local.endsWith(".png") && !local.endsWith(".png.mcmeta")) continue;
                    String relative = folder.equals("assets") ? local : "strafe/" + folder + "/" + local;
                    if (relative.startsWith(GENERATED + "/")) throw new IOException("The strafe_pack namespace is reserved for generated models.");
                    if (!relative.matches("[a-z0-9_.-]+/[a-z0-9_./-]+") || relative.contains("..")) {
                        throw new IOException("Asset names must use lowercase letters: " + relative);
                    }
                    long size = Files.size(file);
                    if (size > 8L * 1024 * 1024 || (total += size) > MAX_BYTES) throw new IOException("Pack assets exceed the size limit.");
                    JsonObject json = null;
                    if (relative.endsWith(".json") || relative.endsWith(".mcmeta")) {
                        if (size > 1024 * 1024) throw new IOException("JSON asset is too large: " + relative);
                        var parsed = JsonParser.parseString(Files.readString(file));
                        if (!parsed.isJsonObject()) throw new IOException("Expected a JSON object: " + relative);
                        json = parsed.getAsJsonObject();
                    }
                    if (folder.equals("models") && json.has("layers")) {
                        relative = "strafe/equipment/" + (local.startsWith("equipment/") ? local.substring(10) : local);
                    }
                    if (relative.endsWith(".png")) validatePng(file);
                    if (files.putIfAbsent(relative, file) != null) throw new IOException("Conflicting asset: " + relative);
                    if (folder.equals("models")) imported.put(relative, json);
                    if (files.size() > MAX_FILES) throw new IOException("Too many pack assets.");
                }
            } catch (com.google.gson.JsonParseException invalid) {
                throw new IOException("A pack JSON asset is invalid.", invalid);
            }
        }
        Map<String, byte[]> rewritten = new HashMap<>();
        Set<String> aliases = new HashSet<>();
        for (var entry : imported.entrySet()) {
            JsonObject model = entry.getValue();
            if (model.has("parent")) model.addProperty("parent", importedReference(files, aliases, model.get("parent").getAsString(), "models", ".json"));
            if (model.has("textures")) for (var texture : model.getAsJsonObject("textures").entrySet()) {
                texture.setValue(new com.google.gson.JsonPrimitive(importedReference(files, aliases, texture.getValue().getAsString(), "textures", ".png")));
            }
            if (model.has("layers")) for (var layer : model.getAsJsonObject("layers").entrySet()) {
                if (!layer.getKey().matches("[a-z0-9_]+")) throw new IOException("Invalid equipment layer: " + layer.getKey());
                for (var element : layer.getValue().getAsJsonArray()) {
                    JsonObject detail = element.getAsJsonObject();
                    if (!detail.has("texture")) continue;
                    String ref = importedReference(files, aliases, detail.get("texture").getAsString(), "textures", ".png");
                    detail.addProperty("texture", ref);
                    String[] parts = ref.split(":", 2);
                    if (parts.length != 2 || parts[0].equals("minecraft")) continue;
                    String key = parts[0] + "/textures/" + parts[1] + ".png";
                    if (!files.containsKey(key)) throw new IOException("Missing equipment texture: " + ref);
                    String destination = parts[0] + "/textures/entity/equipment/" + layer.getKey() + "/" + parts[1] + ".png";
                    alias(files, aliases, key, destination);
                    if (files.containsKey(key + ".mcmeta")) alias(files, aliases, key + ".mcmeta", destination + ".mcmeta");
                }
            }
            rewritten.put(entry.getKey(), model.toString().getBytes(StandardCharsets.UTF_8));
        }
        long exportSize = 0;
        for (Path file : files.values()) if ((exportSize += Files.size(file)) > MAX_BYTES) throw new IOException("Pack assets exceed the size limit.");
        for (var entry : files.entrySet()) {
            String path = entry.getKey();
            if (!path.endsWith(".json") || !path.contains("/models/")) continue;
            JsonObject model = imported.get(path);
            if (model == null) model = JsonParser.parseString(Files.readString(entry.getValue())).getAsJsonObject();
            if (model.has("parent")) dependency(files, model.get("parent").getAsString(), "models", ".json");
            if (model.has("textures")) for (var texture : model.getAsJsonObject("textures").entrySet()) {
                String ref = texture.getValue().getAsString();
                if (!ref.startsWith("#")) dependency(files, ref, "textures", ".png");
            }
        }
        List<String> names = files.keySet().stream().filter(key -> !aliases.contains(key)).toList();
        List<String> models = names.stream().filter(name -> name.contains("/models/") && name.endsWith(".json")).toList();
        List<String> textures = names.stream().filter(name -> name.contains("/textures/") && name.endsWith(".png")).toList();
        List<String> equipment = names.stream().filter(name -> name.contains("/equipment/") && !name.contains("/textures/") && name.endsWith(".json")).toList();
        return new Catalog(Collections.unmodifiableMap(files), models, textures, equipment,
                Map.of("models", suggestions(models), "textures", suggestions(textures), "equipment", suggestions(equipment)), Map.copyOf(rewritten));
    }

    private static void alias(Map<String, Path> files, Set<String> aliases, String from, String to) throws IOException {
        if (from.equals(to)) return;
        Path existing = files.putIfAbsent(to, files.get(from));
        if (existing != null && !existing.equals(files.get(from))) throw new IOException("Conflicting equipment texture: " + to);
        if (existing == null) aliases.add(to);
        if (files.size() > MAX_FILES) throw new IOException("Too many generated pack assets.");
    }

    private static String importedReference(Map<String, Path> files, Set<String> aliases, String input, String type, String extension) throws IOException {
        if (input.startsWith("#") || input.startsWith("minecraft:") || input.startsWith("builtin/")) return input;
        String value = input.replace('\\', '/');
        String[] parts = value.split(":", 2);
        if (parts.length == 2 && files.containsKey(parts[0] + "/" + type + "/" + parts[1] + extension)) return input;
        value = parts[parts.length - 1];
        if (value.startsWith(type + "/")) value = value.substring(type.length() + 1);
        if (!value.endsWith(extension)) value += extension;
        String suffix = "/" + value;
        List<String> candidates = files.keySet().stream().filter(key -> !aliases.contains(key) && key.contains("/" + type + "/") && key.endsWith(suffix)).limit(2).toList();
        if (candidates.isEmpty() && value.contains("/")) {
            String leaf = value.substring(value.lastIndexOf('/'));
            candidates = files.keySet().stream().filter(key -> !aliases.contains(key) && key.contains("/" + type + "/") && key.endsWith(leaf)).limit(2).toList();
        }
        if (candidates.size() > 1) throw new IOException("Ambiguous model reference: " + input + ". Use its full asset reference.");
        if (candidates.size() == 1) return reference(candidates.getFirst(), type, extension);
        if (!input.contains(":") && !input.startsWith("item/") && !input.startsWith("block/"))
            throw new IOException("Missing uploaded " + type + " file: " + input);
        return input;
    }

    private static List<String> suggestions(List<String> paths) {
        Map<String, Integer> counts = new TreeMap<>();
        for (String path : paths) counts.merge(path.substring(path.lastIndexOf('/') + 1), 1, Integer::sum);
        List<String> choices = new ArrayList<>();
        counts.forEach((name, count) -> { if (count == 1) choices.add(name); });
        choices.addAll(paths);
        return List.copyOf(choices);
    }

    private static void dependency(Map<String, Path> files, String reference, String type, String extension) throws IOException {
        // Unqualified Minecraft model references resolve to the vanilla namespace.
        String[] parts = reference.contains(":") ? reference.split(":", 2) : new String[]{"minecraft", reference};
        if (parts[0].equals("minecraft") || reference.startsWith("builtin/")) return;
        String file = parts[0] + "/" + type + "/" + parts[1] + extension;
        if (!files.containsKey(file)) throw new IOException("Missing model dependency: " + reference);
    }

    private static void validatePng(Path file) throws IOException {
        try (var input = new java.io.DataInputStream(Files.newInputStream(file))) {
            if (input.readLong() != 0x89504e470d0a1a0aL || input.readInt() != 13 || input.readInt() != 0x49484452) {
                throw new IOException("Invalid PNG: " + file.getFileName());
            }
            int width = input.readInt(), height = input.readInt();
            if (width < 1 || height < 1 || (long) width * height > 16777216) throw new IOException("PNG dimensions are too large: " + file.getFileName());
        }
    }

    private static String asset(Catalog catalog, String file, String type, String extension) throws IOException {
        if (file.isBlank()) return "";
        String key = file.replace('\\', '/');
        if (file.contains(":")) {
            String[] parts = file.split(":", 2);
            key = parts[0] + "/" + type + "/" + parts[1] + (parts[1].endsWith(extension) ? "" : extension);
        }
        if (!file.contains(":") && !catalog.files().containsKey(key) && key.endsWith(extension) && !key.contains("..")) {
            String suffix = "/" + key;
            List<String> candidates = switch (type) {
                case "models" -> catalog.models();
                case "textures" -> catalog.textures();
                case "equipment" -> catalog.equipment();
                default -> List.of();
            };
            List<String> matches = candidates.stream().filter(path -> path.endsWith(suffix)).limit(2).toList();
            if (matches.size() > 1) throw new IOException("Multiple files match " + file + ". Use the full asset path.");
            if (matches.size() == 1) key = matches.getFirst();
        }
        if (!key.endsWith(extension) || !key.contains("/" + type + "/") || !catalog.files().containsKey(key)) {
            throw new IOException("File not found. Upload it to pack-manager/" + (type.equals("equipment") ? "models" : type) + ", then /strafe pack reload.");
        }
        return key;
    }

    private static String reference(String asset, String type, String extension) {
        int slash = asset.indexOf('/');
        return asset.substring(0, slash) + ":" + asset.substring(slash + type.length() + 2, asset.length() - extension.length());
    }

    private static String slot(Material material) {
        String name = material.name();
        if (name.endsWith("_HELMET") || material == Material.CARVED_PUMPKIN) return "HEAD";
        if (name.endsWith("_CHESTPLATE") || material == Material.ELYTRA) return "CHEST";
        if (name.endsWith("_LEGGINGS")) return "LEGS";
        return name.endsWith("_BOOTS") ? "FEET" : null;
    }

    private Map<String, byte[]> generate(Map<String, Item> items, Catalog catalog) throws IOException {
        Map<String, byte[]> output = new TreeMap<>();
        for (var file : catalog.files().entrySet()) {
            byte[] bytes = catalog.rewritten().get(file.getKey());
            output.put("pack/assets/" + file.getKey(), bytes != null ? bytes : Files.readAllBytes(file.getValue()));
        }
        Path icon = root.resolve("pack.png");
        if (Files.exists(icon)) {
            requireSafe(root, icon);
            if (Files.size(icon) > 8L * 1024 * 1024) throw new IOException("Pack icon is too large.");
            validatePng(icon);
            output.put("pack/pack.png", Files.readAllBytes(icon));
        }
        YamlConfiguration oraxen = new YamlConfiguration();
        for (Item item : items.values()) {
            String materialName = item.material().getKey().getKey();
            String base = item.oraxenId();
            String model = GENERATED + ":item/" + item.id();
            oraxen.set(base + ".material", item.material().name());
            // Route through a vanilla item definition so pack-free clients have a real model.
            oraxen.set(base + ".Components.item_model", "minecraft:" + item.material().getKey().getKey());
            oraxen.set(base + ".itemname", "<white>" + item.id().replace('_', ' '));
            oraxen.set(base + ".Pack.model", model);
            oraxen.set(base + ".Pack.generate_model", false);
            oraxen.set(base + ".Pack.custom_model_data", item.cmd());
            JsonObject itemModel = new JsonObject();
            boolean template = List.of("minecraft:item/generated", "minecraft:item/handheld", "minecraft:block/cube_all").contains(item.parent());
            itemModel.addProperty("parent", !item.model().isEmpty() ? reference(item.model(), "models", ".json")
                    : item.texture().isEmpty() && template ? "minecraft:"
                            + (VanillaBlockModels.BLOCKS.contains(materialName) ? "block/" : "item/") + materialName : item.parent());
            JsonObject textures = new JsonObject();
            if (!item.texture().isEmpty()) {
                textures.addProperty(item.parent().contains("cube") ? "all" : "layer0", reference(item.texture(), "textures", ".png"));
            }
            if (!textures.isEmpty()) itemModel.add("textures", textures);
            json(output, "models/item/" + item.id(), itemModel);
            if (item.block()) {
                String blockModel = GENERATED + ":block/" + item.id();
                JsonObject block = new JsonObject();
                block.addProperty("parent", item.blockModel().isEmpty() ? "minecraft:block/cube_all" : reference(item.blockModel(), "models", ".json"));
                if (item.blockModel().isEmpty()) {
                    JsonObject face = new JsonObject();
                    face.addProperty("all", reference(item.blockTexture(), "textures", ".png"));
                    block.add("textures", face);
                }
                json(output, "models/block/" + item.id(), block);
                String mechanic = base + ".Mechanics.block.";
                oraxen.set(mechanic + "type", "FULL");
                oraxen.set(mechanic + "custom-variation", item.variation());
                oraxen.set(mechanic + "appearance.model", blockModel);
                Map<String, Object> breaking = new LinkedHashMap<>();
                breaking.put("else", null);
                breaking.put("hardness", 1);
                breaking.put("drops", List.of(Map.of("item", base, "probability", 1.0)));
                oraxen.set(mechanic + "breaking", List.of(breaking));
            }
            if (!item.equipment().isEmpty()) {
                oraxen.set(base + ".Components.equippable.slot", slot(item.material()));
                oraxen.set(base + ".Components.equippable.model", reference(item.equipment(), "equipment", ".json"));
            }
        }
        output.put(GENERATED_ITEMS, oraxen.saveToString().getBytes(StandardCharsets.UTF_8));
        return output;
    }

    private static void json(Map<String, byte[]> output, String model, JsonObject content) {
        output.put("pack/assets/" + GENERATED + "/" + model + ".json", content.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void externalMappings(Path oraxen, Map<String, String> cmd, Map<Integer, String> blocks) throws Exception {
        Path items = oraxen.resolve("items");
        if (!Files.isDirectory(items)) return;
        try (Stream<Path> walk = Files.walk(items, 8)) {
            List<Path> files = walk.filter(path -> path.toString().endsWith(".yml")).limit(1025).toList();
            if (files.size() > 1024) throw new IOException("Too many Oraxen item files to check safely.");
            for (Path file : files) {
                if (file.equals(items.resolve("strafe_pack_manager.yml"))) continue;
                requireSafe(oraxen, file);
                if (Files.size(file) > 2L * 1024 * 1024) throw new IOException("Oraxen item file is too large to check safely.");
                YamlConfiguration config = new YamlConfiguration();
                config.load(file.toFile());
                for (String key : config.getKeys(false)) {
                    String material = config.getString(key + ".material", "").toUpperCase(Locale.ROOT);
                    int data = config.getInt(key + ".Pack.custom_model_data", config.getInt(key + ".pack.custom_model_data", 0));
                    if (data > 0) cmd.put(material + ":" + data, key);
                    for (String suffix : List.of(".Mechanics.block.custom-variation", ".mechanics.block.custom-variation",
                            ".Mechanics.noteblock.custom_variation")) {
                        if (config.contains(key + suffix)) blocks.put(config.getInt(key + suffix), key);
                    }
                    if (key.startsWith(ITEM_PREFIX)) throw new IOException("Oraxen item ID is already defined outside the pack manager: " + key);
                }
            }
        }
    }

    private void publish(Path destination, Map<String, byte[]> desired, boolean repair) throws Exception {
        Path manifest = root.resolve("published.yml");
        YamlConfiguration owned = new YamlConfiguration();
        if (Files.exists(manifest)) owned.load(manifest.toFile());
        Map<String, String> old = new HashMap<>();
        for (Map<?, ?> entry : owned.getMapList("files")) {
            if (entry.get("path") instanceof String path && entry.get("sha256") instanceof String hash) old.put(path, hash);
        }
        Map<String, byte[]> changes = new LinkedHashMap<>();
        Map<String, byte[]> before = new LinkedHashMap<>();
        Path iconBackup = root.resolve("original-pack-icon.png");
        List<Map<String, String>> next = new ArrayList<>();
        for (var entry : desired.entrySet()) {
            String relative = entry.getKey();
            Path file = destination.resolve(relative);
            requireSafe(destination, file);
            byte[] existing = Files.exists(file) ? Files.readAllBytes(file) : null;
            boolean takeIcon = relative.equals("pack/pack.png") && !old.containsKey(relative);
            boolean generatedItems = relative.equals(GENERATED_ITEMS);
            if (!generatedItems && existing != null && !Arrays.equals(existing, entry.getValue())) {
                if (!takeIcon && (!old.containsKey(relative) || !hash(existing).equals(old.get(relative)))) {
                    if (!repair) throw new IOException("Pack file conflict: " + relative
                            + ". Edit the pack-manager source, or run /strafe pack repair to back up and replace conflicting exports.");
                }
            }
            if (takeIcon && existing != null && !Files.exists(iconBackup)) write(iconBackup, existing);
            if (generatedItems || existing == null || old.containsKey(relative) || takeIcon
                    || repair && !Arrays.equals(existing, entry.getValue()))
                next.add(Map.of("path", relative, "sha256", hash(entry.getValue())));
            if (!Arrays.equals(existing, entry.getValue())) {
                before.put(relative, existing);
                changes.put(relative, entry.getValue());
            }
        }
        for (var entry : old.entrySet()) {
            if (desired.containsKey(entry.getKey())) continue;
            Path file = destination.resolve(entry.getKey());
            requireSafe(destination, file);
            if (Files.exists(file)) {
                byte[] content = Files.readAllBytes(file);
                if (!repair && !hash(content).equals(entry.getValue()))
                    throw new IOException("Previously published file was changed externally: " + entry.getKey()
                            + ". Edit the pack-manager source, or run /strafe pack repair to back up and replace conflicting exports.");
                before.put(entry.getKey(), content);
                changes.put(entry.getKey(), entry.getKey().equals("pack/pack.png") && Files.exists(iconBackup) ? Files.readAllBytes(iconBackup) : null);
            }
        }
        // Complete validation and preserve every file that repair will replace/remove before touching exports.
        if (repair && before.values().stream().anyMatch(Objects::nonNull)) {
            Path backup = root.resolve("publication-backups").resolve(UUID.randomUUID().toString());
            for (var entry : before.entrySet()) {
                if (entry.getValue() == null) continue;
                Path file = backup.resolve(entry.getKey());
                requireSafe(root, file);
                write(file, entry.getValue());
            }
            Path previousManifest = backup.resolve("published.yml");
            requireSafe(root, previousManifest);
            if (Files.exists(manifest)) write(previousManifest, Files.readAllBytes(manifest));
            YamlConfiguration info = new YamlConfiguration();
            info.set("destination", destination.toAbsolutePath().normalize().toString());
            info.set("files", before.entrySet().stream().filter(entry -> entry.getValue() != null).map(Map.Entry::getKey).toList());
            Path infoFile = backup.resolve("repair.yml");
            requireSafe(root, infoFile);
            write(infoFile, info.saveToString().getBytes(StandardCharsets.UTF_8));
        }
        try {
            for (var entry : changes.entrySet()) { checkActive(); restore(destination.resolve(entry.getKey()), entry.getValue()); }
            YamlConfiguration updated = new YamlConfiguration();
            updated.set("files", next);
            write(manifest, updated.saveToString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception error) {
            for (var entry : before.entrySet()) {
                try { restore(destination.resolve(entry.getKey()), entry.getValue()); }
                catch (IOException rollback) { error.addSuppressed(rollback); }
            }
            throw error;
        }
    }

    private static String hash(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void checkActive() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Pack update cancelled.");
    }

    private static void requireSafe(Path base, Path file) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        Path boundary = base.toAbsolutePath().normalize();
        if (!normalized.startsWith(boundary) || normalized.equals(boundary)) throw new IOException("Path is outside the pack folder.");
        for (Path path = normalized; path != null && path.startsWith(boundary); path = path.getParent()) {
            if (Files.isSymbolicLink(path)) throw new IOException("Pack paths cannot contain symbolic links.");
        }
    }

    private static void restore(Path file, byte[] bytes) throws IOException {
        if (bytes == null) Files.deleteIfExists(file);
        else write(file, bytes);
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "pack-manager-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
}
