package cerberooz.cerberooz.strafeSMPCore.module;

import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.bukkit.DyeColor;
import org.joml.Quaternionf;
import org.joml.Vector3f;

public final class PortalTintVerification {
    public static void main(String[] args) throws Exception {
        int checks = 0;
        for (DyeColor dye : DyeColor.values()) {
            if (PortalTextures.netherTint(dye.name()) == null) throw new AssertionError(dye);
            checks++;
        }
        if (!Objects.equals(PortalTextures.netherTint("#123456"), 0x123456)) throw new AssertionError("hex color");
        if (PortalTextures.netherTint("invalid") != null) throw new AssertionError("invalid tint accepted");
        checks += 2;
        Path assets = Files.createTempDirectory("strafe-portal-tints-");
        PortalModels.writeAssets(assets, Map.of());
        var image = ImageIO.read(assets.resolve("textures/block/nether_portal_neutral.png").toFile());
        try (var stream = PortalModels.class.getResourceAsStream("/portal/nether_portal.png")) {
            var original = ImageIO.read(stream);
            if (image.getWidth() != original.getWidth() || image.getHeight() != original.getHeight()) throw new AssertionError("animation dimensions");
            for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
                int pixel = image.getRGB(x, y);
                int red = pixel >> 16 & 255, green = pixel >> 8 & 255, blue = pixel & 255;
                if (red != green || green != blue) throw new AssertionError("palette quantized grey to purple");
                if ((pixel >>> 24) != (original.getRGB(x, y) >>> 24)) throw new AssertionError("alpha changed");
            }
            checks += 3;
        }
        if (!Files.readString(assets.resolve("textures/block/nether_portal_neutral.png.mcmeta")).contains("animation")) throw new AssertionError("missing animation");
        Set<PortalSurface.Cell> mask = Set.of(new PortalSurface.Cell(0, 0), new PortalSurface.Cell(1, 0), new PortalSurface.Cell(0, 1));
        PortalSurface red = new PortalSurface(mask, new PortalTextures.Texture(PortalTextures.TINTED_NETHER_SPRITE, 0xff3020));
        PortalSurface cyan = new PortalSurface(mask, new PortalTextures.Texture(PortalTextures.TINTED_NETHER_SPRITE, 0x00d9df));
        if (red.modelKey().equals(cyan.modelKey())) throw new AssertionError("tints share a cached model");
        if (!cyan.itemJson().contains("minecraft:constant")) throw new AssertionError("missing item tint provider");
        checks += 3;
        checks += orientations();
        System.out.println("Portal tint verification passed: " + checks + " checks");
    }

    private static int orientations() {
        var world = UUID.randomUUID();
        var xy = CommandPortals.DisplayPlane.XY;
        var zy = CommandPortals.DisplayPlane.ZY;
        var floor = CommandPortals.DisplayPlane.FLOOR;
        Set<CommandPortals.BlockKey> alongX = new HashSet<>(), alongZ = new HashSet<>();
        for (int u = 15; u <= 17; u++) for (int y = 63; y <= 65; y++) {
            alongX.add(new CommandPortals.BlockKey(world, u, y, -7));
            alongZ.add(new CommandPortals.BlockKey(world, -7, y, u));
        }
        if (CommandPortals.inferVerticalPlane(alongX) != xy) throw new AssertionError("infer X-wide opening");
        if (CommandPortals.inferVerticalPlane(alongZ) != zy) throw new AssertionError("infer Z-wide opening");
        if (CommandPortals.inferVerticalPlane(Set.of(new CommandPortals.BlockKey(world, 1, 64, 2))) != xy)
            throw new AssertionError("narrow portal preserves legacy facing in Auto");

        for (var direction : List.of(xy, zy, floor)) {
            int v = direction == floor ? -4 : 63;
            var bounds = new PortalSurface.Rect(15, v, 3, 2);
            var anchor = direction.block(world, -7, 16, v + 1);
            if (direction.fixed(anchor) != -7 || !direction.cell(anchor).equals(new PortalSurface.Cell(16, v + 1)))
                throw new AssertionError("anchor coordinate round trip: " + direction);
            var transform = CommandPortals.transform(new CommandPortals.Visual("probe", anchor, bounds, direction, "model"));
            Vector3f min = modelCorner(transform, anchor, -.5f, -.5f);
            Vector3f max = modelCorner(transform, anchor, .5f, .5f);
            switch (direction) {
                case FLOOR -> {
                    near(min, 15, -5.999f, -4);
                    near(max, 18, -5.999f, -2);
                }
                case XY -> {
                    near(min, 15, 63, -6.5f);
                    near(max, 18, 65, -6.5f);
                }
                case ZY -> {
                    near(min, -6.5f, 63, 15);
                    near(max, -6.5f, 65, 18);
                }
            }
        }
        for (var sourcePlane : List.of(xy, zy)) {
            var bounds = new PortalSurface.Rect(15, 63, 3, 2);
            var anchor = sourcePlane.block(world, -7, 16, 64);
            var original = CommandPortals.transform(new CommandPortals.Visual("probe", anchor, bounds, sourcePlane, "same-model"));
            Vector3f center = modelCorner(original, anchor, 0, 0);
            float[] yaws = {0, (float) (-Math.PI / 2), (float) Math.PI, (float) (Math.PI / 2)};
            for (float yaw : yaws) {
                var visual = new CommandPortals.Visual("probe", anchor, bounds, sourcePlane, "same-model", yaw);
                var transformed = CommandPortals.transform(visual);
                Vector3f rotatedCenter = modelCorner(transformed, anchor, 0, 0);
                near(rotatedCenter, center.x, center.y, center.z);
                Vector3f left = modelCorner(transformed, anchor, -.5f, 0);
                Vector3f right = modelCorner(transformed, anchor, .5f, 0);
                if (Math.abs(left.distance(right) - 3) > .0001f)
                    throw new AssertionError("Cardinal facing must preserve portal width");
                Vector3f facing = transformed.getLeftRotation().transform(new Vector3f(0, 0, -1));
                near(facing, -(float) Math.sin(yaw), 0, -(float) Math.cos(yaw));
            }
        }
        return 36;
    }

    private static Vector3f modelCorner(org.bukkit.util.Transformation transform, CommandPortals.BlockKey anchor,
                                        float u, float v) {
        var point = new Quaternionf().rotationY((float) Math.PI).transform(new Vector3f(u, v, 0));
        transform.getRightRotation().transform(point).mul(transform.getScale());
        return transform.getLeftRotation().transform(point).add(transform.getTranslation())
                .add(anchor.x(), anchor.y(), anchor.z());
    }

    private static void near(Vector3f actual, float x, float y, float z) {
        if (actual.distance(x, y, z) > .0001f)
            throw new AssertionError("Portal corner " + actual + " differs from " + new Vector3f(x, y, z));
    }
}
