package cerberooz.cerberooz.strafeSMPCore.module;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.DyeColor;

/** Representative face sprites from the vanilla 1.21.11 block models. */
final class PortalTextures {
    record Texture(String sprite, Integer tint) {}
    static final String TINTED_NETHER_SPRITE = "strafesmpcore:block/nether_portal_neutral";
    static final Map<String, Integer> NETHER_COLORS;
    static {
        Map<String, Integer> colors = new java.util.LinkedHashMap<>();
        for (DyeColor color : DyeColor.values()) colors.put(color.name().toLowerCase(java.util.Locale.ROOT), color.getColor().asRGB());
        colors.put("red", 0xff3020);
        colors.put("aqua", 0x55ffff);
        colors.put("cyan", 0x00d9df);
        NETHER_COLORS = java.util.Collections.unmodifiableMap(colors);
    }

    static Integer netherTint(String name) {
        if (name == null) return null;
        Integer color = NETHER_COLORS.get(name.toLowerCase(java.util.Locale.ROOT));
        if (color != null) return color;
        return name.matches("#[0-9a-fA-F]{6}") ? Integer.parseInt(name.substring(1), 16) : null;
    }
    private record Faces(Texture top, Texture side) {}
    private static final Texture STONE = new Texture("minecraft:block/stone", null);
    private final Map<String, Faces> blocks;

    PortalTextures() {
        try (var stream = PortalTextures.class.getResourceAsStream("/portal_block_faces.json")) {
            if (stream == null) throw new IllegalStateException("Missing portal face catalog");
            var reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
            var catalog = JsonParser.parseReader(reader).getAsJsonObject();
            Map<String, Faces> faces = new HashMap<>();
            catalog.entrySet().forEach(entry -> {
                JsonArray values = entry.getValue().getAsJsonArray();
                faces.put(entry.getKey(), new Faces(texture(values, 0), texture(values, 2)));
            });
            blocks = Map.copyOf(faces);
        } catch (IOException error) {
            throw new IllegalStateException("Could not read portal face catalog", error);
        }
    }

    private static Texture texture(JsonArray values, int offset) {
        var color = values.get(offset + 1);
        return new Texture(values.get(offset).getAsString(), color.isJsonNull() ? null : color.getAsInt());
    }

    Texture face(Material material, boolean horizontal) {
        Faces faces = blocks.get(material.getKey().getKey());
        if (faces == null) return STONE;
        return horizontal ? faces.top() : faces.side();
    }
}
