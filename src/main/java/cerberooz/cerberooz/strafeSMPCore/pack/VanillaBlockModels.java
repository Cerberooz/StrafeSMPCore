package cerberooz.cerberooz.strafeSMPCore.pack;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.event.*;
import org.bukkit.plugin.java.JavaPlugin;

/** Restores vanilla item models that Oraxen's generated definitions can simplify. */
final class VanillaBlockModels {
    static final Set<String> BLOCKS = Set.of("grass_block", "end_stone", "warped_nylium");
    static final Set<String> MENU_MATERIALS = Set.of("chest", "bell", "emerald",
            "light_blue_bundle", "blue_bundle", "pink_bundle", "magenta_bundle",
            "lime_bundle", "cyan_bundle", "yellow_bundle", "red_bundle");

    static JsonObject definition(String name) throws IOException {
        try (var input = VanillaBlockModels.class.getResourceAsStream("/pack-manager/vanilla/" + name + ".json")) {
            if (input == null) throw new IOException("Missing vanilla item definition: " + name);
            return JsonParser.parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    static boolean repair(JsonElement element, String name, JsonObject vanilla) {
        if (MENU_MATERIALS.contains(name)) {
            return element instanceof JsonObject root && repairMenuFallback(root, name, vanilla);
        }
        boolean changed = false;
        if (element.isJsonObject()) {
            JsonObject node = element.getAsJsonObject();
            if (node.has("model") && node.get("model").isJsonPrimitive()
                    && node.get("model").getAsString().equals("minecraft:item/" + name)) {
                node.addProperty("model", "minecraft:block/" + name);
                if (vanilla.has("tints") && !node.has("tints")) node.add("tints", vanilla.get("tints").deepCopy());
                changed = true;
            }
            for (var entry : node.entrySet()) changed |= repair(entry.getValue(), name, vanilla);
        } else if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) changed |= repair(child, name, vanilla);
        }
        return changed;
    }

    private static boolean repairMenuFallback(JsonObject root, String name, JsonObject vanilla) {
        if (!(root.get("model") instanceof JsonObject model)) return false;
        while (model.get("property") instanceof JsonPrimitive property
                && property.getAsString().equals("minecraft:custom_model_data")
                && model.get("fallback") instanceof JsonObject fallback) {
            if (fallback.has("model") && fallback.get("model").isJsonPrimitive()) {
                String reference = fallback.get("model").getAsString();
                if (!reference.equals("minecraft:item/" + name) && !reference.equals("minecraft:item/generated")
                        && !(name.equals("chest") && reference.equals("minecraft:builtin/entity"))) return false;
                if (fallback.equals(vanilla)) return false;
                model.add("fallback", vanilla.deepCopy());
                return true;
            }
            model = fallback;
        }
        return false;
    }

    static void attach(JavaPlugin plugin, Listener listener) {
        var dependency = Bukkit.getPluginManager().getPlugin("Oraxen");
        if (dependency == null || !dependency.isEnabled()) return;
        try {
            var type = Class.forName("io.th0rgal.oraxen.api.events.OraxenPackGeneratedEvent", true,
                    dependency.getClass().getClassLoader()).asSubclass(Event.class);
            var output = type.getMethod("getOutput");
            var fileType = Class.forName("io.th0rgal.oraxen.utils.VirtualFile", true, dependency.getClass().getClassLoader());
            var path = fileType.getMethod("getPath");
            var read = fileType.getMethod("getInputStream");
            var write = fileType.getMethod("setInputStream", InputStream.class);
            Map<String, JsonObject> fallbacks = new HashMap<>();
            for (String name : BLOCKS) fallbacks.put(name, definition(name).getAsJsonObject("model"));
            for (String name : MENU_MATERIALS) fallbacks.put(name, definition(name).getAsJsonObject("model"));
            Bukkit.getPluginManager().registerEvent(type, listener, EventPriority.HIGHEST, (ignored, event) -> {
                if (!plugin.getConfig().getBoolean("modules.pack-manager.enabled", true)) return;
                try {
                    for (Object file : (Collection<?>) output.invoke(event)) {
                        String filename = (String) path.invoke(file);
                        String prefix = "assets/minecraft/items/";
                        if (!filename.startsWith(prefix) || !filename.endsWith(".json")) continue;
                        String name = filename.substring(prefix.length(), filename.length() - 5);
                        JsonObject fallback = fallbacks.get(name);
                        if (fallback == null) continue;
                        byte[] bytes;
                        try (var input = (InputStream) read.invoke(file)) { bytes = input.readAllBytes(); }
                        // Restore the stream even if parsing fails, so the pack writer can still read it.
                        write.invoke(file, new ByteArrayInputStream(bytes));
                        if (bytes.length > 1024 * 1024) continue;
                        JsonElement json = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
                        if (repair(json, name, fallback))
                            write.invoke(file, new ByteArrayInputStream(json.toString().getBytes(StandardCharsets.UTF_8)));
                    }
                } catch (Exception failure) {
                    plugin.getLogger().warning("Could not repair vanilla item fallbacks: " + failure.getMessage());
                }
            }, plugin);
        } catch (ReflectiveOperationException | IOException | LinkageError failure) {
            plugin.getLogger().warning("Could not attach vanilla item model compatibility: " + failure.getMessage());
        }
    }
}
