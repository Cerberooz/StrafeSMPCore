package cerberooz.cerberooz.strafeSMPCore.module;

import com.google.gson.Gson;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Planar portal geometry in block units. Texture coordinates are shared across a whole plane. */
final class PortalSurface {
    record Cell(int u, int v) {}
    record Rect(int u, int v, int width, int height) {}

    private static final Gson JSON = new Gson();
    private final Rect bounds;
    private final PortalTextures.Texture texture;
    private final List<Rect> pieces;
    private final String modelKey;

    PortalSurface(Set<Cell> cells, PortalTextures.Texture texture) {
        this.texture = texture;
        int minU = cells.stream().mapToInt(Cell::u).min().orElseThrow();
        int minV = cells.stream().mapToInt(Cell::v).min().orElseThrow();
        int maxU = cells.stream().mapToInt(Cell::u).max().orElseThrow();
        int maxV = cells.stream().mapToInt(Cell::v).max().orElseThrow();
        bounds = new Rect(minU, minV, maxU - minU + 1, maxV - minV + 1);
        pieces = merge(cells);
        StringBuilder shape = new StringBuilder("portal-v2:").append(texture.sprite()).append(':')
            .append(texture.tint()).append(':').append(bounds.width()).append(':').append(bounds.height());
        for (Rect piece : pieces) {
            shape.append(':').append(piece.u() - minU).append(',').append(piece.v() - minV)
                .append(',').append(piece.width()).append(',').append(piece.height());
        }
        modelKey = UUID.nameUUIDFromBytes(shape.toString().getBytes(StandardCharsets.UTF_8)).toString();
    }

    Rect bounds() { return bounds; }
    String modelKey() { return modelKey; }

    /** Merge selected cells without filling holes or iterating over the unmarked bounding area. */
    private static List<Rect> merge(Set<Cell> cells) {
        Set<Cell> remaining = new HashSet<>(cells);
        List<Rect> result = new ArrayList<>();
        List<Cell> ordered = cells.stream().sorted(Comparator.comparingInt(Cell::v).thenComparingInt(Cell::u)).toList();
        for (Cell start : ordered) {
            if (!remaining.contains(start)) continue;
            int width = remaining.size();
            int bestWidth = 1, bestHeight = 1;
            for (int height = 1; remaining.contains(new Cell(start.u(), start.v() + height - 1)); height++) {
                int run = 0;
                while (run < width && remaining.contains(new Cell(start.u() + run, start.v() + height - 1))) run++;
                width = run;
                if (width * height > bestWidth * bestHeight) {
                    bestWidth = width;
                    bestHeight = height;
                }
            }
            for (int v = 0; v < bestHeight; v++) {
                for (int u = 0; u < bestWidth; u++) remaining.remove(new Cell(start.u() + u, start.v() + v));
            }
            result.add(new Rect(start.u(), start.v(), bestWidth, bestHeight));
        }
        return List.copyOf(result);
    }

    String meshJson() {
        List<Map<String, Object>> elements = new ArrayList<>();
        for (Rect piece : pieces) {
            double x1 = 16.0 * (piece.u() - bounds.u()) / bounds.width();
            double x2 = 16.0 * (piece.u() - bounds.u() + piece.width()) / bounds.width();
            double y1 = 16.0 * (piece.v() - bounds.v()) / bounds.height();
            double y2 = 16.0 * (piece.v() - bounds.v() + piece.height()) / bounds.height();
            elements.add(Map.of("from", List.of(x1, y1, 7.999), "to", List.of(x2, y2, 8.001),
                "shade", false, "light_emission", 15, "faces", Map.of(
                    "north", face(List.of(16 - x2, 16 - y2, 16 - x1, 16 - y1)),
                    "south", face(List.of(x1, 16 - y2, x2, 16 - y1)))));
        }
        return JSON.toJson(Map.of("ambientocclusion", false, "textures",
            Map.of("portal", texture.sprite(), "particle", texture.sprite()),
            "elements", elements));
    }

    private Map<String, Object> face(List<Double> uv) {
        if (texture.tint() == null) return Map.of("uv", uv, "texture", "#portal");
        return Map.of("uv", uv, "texture", "#portal", "tintindex", 0);
    }

    String itemJson() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("type", "minecraft:model");
        model.put("model", "strafesmpcore:item/portal/" + modelKey);
        if (texture.tint() != null) {
            model.put("tints", List.of(Map.of("type", "minecraft:constant", "value", texture.tint() | 0xff000000)));
        }
        return JSON.toJson(Map.of("model", model));
    }
}
