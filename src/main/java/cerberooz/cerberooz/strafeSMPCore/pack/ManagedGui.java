package cerberooz.cerberooz.strafeSMPCore.pack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.bukkit.configuration.file.YamlConfiguration;

/** A single-image inventory title font. Definitions never replace Minecraft's default font. */
record ManagedGui(String id, String texture, int height, int ascent, String character,
                  int offset, int advance, int rows, boolean legacyTitle) {
    static final String BEFORE = "\uEA08", AFTER = "\uEA09";

    static YamlConfiguration defaults() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("height", 256);
        yaml.set("ascent", 13);
        yaml.set("character", "U+E000");
        yaml.set("offset", -8);
        yaml.set("advance", -249);
        yaml.set("rows", 5);
        yaml.set("legacy-title", false);
        return yaml;
    }

    static ManagedGui read(String id, YamlConfiguration yaml, String texture) throws IOException {
        int height = integer(yaml, "height", 256, 1, 1024);
        int ascent = integer(yaml, "ascent", 13, -1024, height);
        int offset = integer(yaml, "offset", -8, -1024, 1024);
        int advance = integer(yaml, "advance", -249, -1024, 1024);
        int rows = integer(yaml, "rows", 5, 1, 6);
        String value = yaml.getString("character", "U+E000");
        int code;
        try {
            if (value.matches("(?i)U\\+[0-9a-f]{4}")) code = Integer.parseInt(value.substring(2), 16);
            else if (value.matches("(?i)\\\\u[0-9a-f]{4}")) code = Integer.parseInt(value.substring(2), 16);
            else if (value.length() == 1) code = value.charAt(0);
            else throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw new IOException(id + " needs a GUI character such as U+EB02.");
        }
        if (code < 0xE000 || code > 0xF8FF || code == 0xEA08 || code == 0xEA09)
            throw new IOException(id + " GUI character must be U+E000–U+F8FF, excluding spacing characters U+EA08/U+EA09.");
        Object legacy = yaml.get("legacy-title");
        if (legacy != null && !legacy.toString().equalsIgnoreCase("true") && !legacy.toString().equalsIgnoreCase("false"))
            throw new IOException("GUI legacy-title must be true or false.");
        boolean legacyTitle = legacy == null ? id.equals("shop") || id.equals("guide") : Boolean.parseBoolean(legacy.toString());
        return new ManagedGui(id, texture, height, ascent, String.valueOf((char) code), offset, advance, rows, legacyTitle);
    }

    private static int integer(YamlConfiguration yaml, String key, int fallback, int min, int max) throws IOException {
        int result;
        try { result = Integer.parseInt(yaml.getString(key, Integer.toString(fallback))); }
        catch (NumberFormatException invalid) { throw new IOException("GUI " + key + " must be a whole number."); }
        if (result < min || result > max) throw new IOException("GUI " + key + " must be between " + min + " and " + max + ".");
        return result;
    }

    String font() { return ManagedPackStore.GENERATED + ":gui/" + id; }
    String code() { return "U+%04X".formatted((int) character.charAt(0)); }
    String glyphs() { return BEFORE + character + AFTER; }
    String titleSnippet() { return texture.isEmpty() ? "" : "<white><font:" + font() + ">" + glyphs() + "</font></white>"; }

    byte[] fontJson() {
        JsonObject space = new JsonObject(), advances = new JsonObject();
        space.addProperty("type", "space");
        advances.addProperty(BEFORE, offset);
        advances.addProperty(AFTER, advance);
        space.add("advances", advances);
        JsonObject bitmap = new JsonObject();
        bitmap.addProperty("type", "bitmap");
        int slash = texture.indexOf('/');
        bitmap.addProperty("file", texture.substring(0, slash) + ":" + texture.substring(slash + "/textures/".length()));
        bitmap.addProperty("height", height);
        bitmap.addProperty("ascent", ascent);
        JsonArray chars = new JsonArray(); chars.add(character); bitmap.add("chars", chars);
        JsonArray providers = new JsonArray(); providers.add(space); providers.add(bitmap);
        JsonObject root = new JsonObject(); root.add("providers", providers);
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }
}
