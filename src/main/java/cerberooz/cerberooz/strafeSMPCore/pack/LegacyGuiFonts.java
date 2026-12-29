package cerberooz.cerberooz.strafeSMPCore.pack;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.event.*;
import org.bukkit.plugin.java.JavaPlugin;

/** Adds opt-in GUI references to Oraxen's finished default font, without editing other font sources. */
final class LegacyGuiFonts {
    private static final String PREFIX = ManagedPackStore.GENERATED + ":gui/";

    static void validate(Collection<ManagedGui> guis) throws IOException {
        ManagedGui first = null;
        Set<String> characters = new HashSet<>();
        for (ManagedGui gui : guis) {
            if (!gui.legacyTitle() || gui.texture().isEmpty()) continue;
            if (!characters.add(gui.character())) throw new IOException("Legacy GUI characters must be unique: " + gui.code());
            if (first != null && (first.offset() != gui.offset() || first.advance() != gui.advance()))
                throw new IOException("Legacy GUIs share spacing characters. Match their offset/advance, or disable legacy-title for " + gui.id() + " and use its named font.");
            first = gui;
        }
    }

    static boolean merge(JsonObject root, Collection<ManagedGui> guis) throws IOException {
        validate(guis);
        JsonArray previous;
        if (!root.has("providers")) previous = new JsonArray();
        else if (root.get("providers") instanceof JsonArray array) previous = array;
        else throw new IOException("The generated default font has an invalid providers list.");
        List<ManagedGui> selected = guis.stream().filter(gui -> gui.legacyTitle() && !gui.texture().isEmpty())
                .sorted(Comparator.comparing(ManagedGui::id)).toList();
        Set<String> characters = new HashSet<>();
        if (!selected.isEmpty()) { characters.add(ManagedGui.BEFORE); characters.add(ManagedGui.AFTER); }
        selected.forEach(gui -> characters.add(gui.character()));
        JsonArray retained = new JsonArray();
        for (JsonElement provider : previous) {
            if (provider instanceof JsonObject object) {
                if (object.get("type") instanceof JsonPrimitive type && type.getAsString().equals("reference")
                        && object.get("id") instanceof JsonPrimitive id && id.getAsString().startsWith(PREFIX)) continue;
                if (object.get("chars") instanceof JsonArray rows) for (JsonElement row : rows) {
                    if (row.isJsonPrimitive()) for (String character : characters)
                        if (row.getAsString().contains(character)) throw new IOException("GUI character conflict in the default font: U+%04X. Disable legacy-title or choose a free character.".formatted((int) character.charAt(0)));
                }
                if (object.get("advances") instanceof JsonObject advances) for (String character : characters)
                    if (advances.has(character)) throw new IOException("GUI spacing character is already used by another default-font provider.");
            }
            retained.add(provider);
        }
        JsonArray merged = new JsonArray();
        for (ManagedGui gui : selected) {
            JsonObject reference = new JsonObject(); reference.addProperty("type", "reference"); reference.addProperty("id", gui.font());
            merged.add(reference);
        }
        retained.forEach(merged::add);
        if (previous.equals(merged)) return false;
        root.add("providers", merged);
        return true;
    }

    static void attach(JavaPlugin plugin, Listener listener, Supplier<Collection<ManagedGui>> source) {
        var oraxen = Bukkit.getPluginManager().getPlugin("Oraxen");
        if (oraxen == null || !oraxen.isEnabled()) return;
        try {
            ClassLoader loader = oraxen.getClass().getClassLoader();
            var eventType = Class.forName("io.th0rgal.oraxen.api.events.OraxenPackGeneratedEvent", true, loader).asSubclass(Event.class);
            var output = eventType.getMethod("getOutput");
            var fileType = Class.forName("io.th0rgal.oraxen.utils.VirtualFile", true, loader);
            var path = fileType.getMethod("getPath");
            var read = fileType.getMethod("getInputStream");
            var write = fileType.getMethod("setInputStream", InputStream.class);
            var construct = fileType.getConstructor(String.class, String.class, InputStream.class);
            Bukkit.getPluginManager().registerEvent(eventType, listener, EventPriority.HIGHEST, (ignored, event) -> {
                if (!plugin.getConfig().getBoolean("modules.pack-manager.enabled", true)) return;
                try {
                    @SuppressWarnings("unchecked") Collection<Object> files = (Collection<Object>) output.invoke(event);
                    Collection<ManagedGui> guis = List.copyOf(source.get());
                    Set<String> available = new HashSet<>();
                    for (Object file : files) available.add((String) path.invoke(file));
                    for (ManagedGui gui : guis) if (gui.legacyTitle() && !gui.texture().isEmpty()
                            && !available.contains("assets/" + ManagedPackStore.GENERATED + "/font/gui/" + gui.id() + ".json"))
                        throw new IOException("Generated pack is missing GUI font " + gui.id() + "; rebuild after the pack manager finishes loading.");
                    boolean foundDefault = false;
                    for (Object file : files) {
                        String name = (String) path.invoke(file);
                        if (!name.equals("assets/minecraft/font/default.json") && !name.equals("assets/minecraft/font/uniform.json")) continue;
                        if (name.endsWith("/default.json")) foundDefault = true;
                        byte[] bytes;
                        try (InputStream input = (InputStream) read.invoke(file)) { bytes = input.readAllBytes(); }
                        write.invoke(file, new ByteArrayInputStream(bytes));
                        if (bytes.length > 1024 * 1024) throw new IOException("Generated font is too large to merge safely.");
                        JsonObject root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                        if (merge(root, guis)) write.invoke(file, new ByteArrayInputStream(root.toString().getBytes(StandardCharsets.UTF_8)));
                    }
                    if (!foundDefault && guis.stream().anyMatch(gui -> gui.legacyTitle() && !gui.texture().isEmpty())) {
                        JsonObject root = new JsonObject(); JsonArray providers = new JsonArray();
                        for (String include : List.of("space", "default", "unifont")) {
                            JsonObject reference = new JsonObject(); reference.addProperty("type", "reference");
                            reference.addProperty("id", "minecraft:include/" + include); providers.add(reference);
                        }
                        root.add("providers", providers); merge(root, guis);
                        files.add(construct.newInstance("assets/minecraft/font", "default.json",
                                new ByteArrayInputStream(root.toString().getBytes(StandardCharsets.UTF_8))));
                    }
                } catch (Exception failure) {
                    plugin.getLogger().warning("Could not enable legacy GUI titles in the generated pack: " + failure.getMessage());
                }
            }, plugin);
        } catch (ReflectiveOperationException | LinkageError failure) {
            plugin.getLogger().warning("Could not attach legacy GUI font compatibility: " + failure.getMessage());
        }
    }
}
