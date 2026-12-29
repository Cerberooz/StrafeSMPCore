package cerberooz.cerberooz.strafeSMPCore.pack;

import static org.mockito.Mockito.*;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.placeholder.TeamPlaceholderExpansion;
import com.google.gson.JsonParser;
import java.nio.file.*;
import java.util.Arrays;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;

/** Exercises GUI installation, named-font publication, rollback and player-aware title placeholders. */
final class ManagedGuiVerification {
    private static int checks;

    static void run() throws Exception {
        Path directory = Files.createTempDirectory("strafe-managed-gui-");
        Path core = directory.resolve("Core"), oraxen = directory.resolve("Oraxen");
        Path root = core.resolve("pack-manager");
        Files.createDirectories(root);
        for (String previous : java.util.List.of("v1", "rtp4", "solaris"))
            Files.write(root.resolve(".defaults-" + previous + "-installed"), new byte[0]);
        Path existingFont = oraxen.resolve("pack/assets/minecraft/font/default.json");
        Files.createDirectories(existingFont.getParent());
        byte[] unrelatedFont = "{\"providers\":[{\"type\":\"space\",\"advances\":{\"X\":3}}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(existingFont, unrelatedFont);
        ManagedPackStore store = new ManagedPackStore(core);
        var snapshot = store.run(oraxen, null, null, null);
        check(snapshot.guis().keySet().equals(java.util.Set.of("shop", "guide")), "Older installations receive both GUI defaults");
        check(snapshot.items().isEmpty(), "GUI definitions do not create Oraxen inventory items");
        check(Files.exists(root.resolve(".defaults-guis-installed")), "GUI bundle has its own installation marker");
        check(Arrays.equals(Files.readAllBytes(existingFont), unrelatedFont), "Publishing GUIs preserves existing Minecraft default font providers");
        ManagedGui shop = snapshot.guis().get("shop");
        check(shop.rows() == 5 && shop.height() == 256 && shop.ascent() == 13
                && shop.offset() == -8 && shop.advance() == -249 && shop.code().equals("U+EB02"), "Shop keeps the supplied five-row artwork and font metrics");
        check(snapshot.guis().get("guide").code().equals("U+EB03"), "Guide keeps the supplied glyph");
        Path fontFile = oraxen.resolve("pack/assets/strafe_pack/font/gui/shop.json");
        var providers = JsonParser.parseString(Files.readString(fontFile)).getAsJsonObject().getAsJsonArray("providers");
        check(providers.get(0).getAsJsonObject().getAsJsonObject("advances").get(ManagedGui.BEFORE).getAsInt() == -8
                && providers.get(0).getAsJsonObject().getAsJsonObject("advances").get(ManagedGui.AFTER).getAsInt() == -249,
                "Named font includes the negative spacing characters");
        check(providers.get(1).getAsJsonObject().get("file").getAsString().equals("strafe:gui/shop.png")
                && providers.get(1).getAsJsonObject().getAsJsonArray("chars").get(0).getAsString().equals(shop.character()),
                "Bitmap provider points to the published GUI texture and correct glyph");
        check(Arrays.equals(Files.readAllBytes(root.resolve("textures/gui/shop.png")),
                Files.readAllBytes(oraxen.resolve("pack/assets/strafe/textures/gui/shop.png"))), "Published GUI texture retains its exact bytes");
        check(shop.titleSnippet().contains("<font:strafe_pack:gui/shop>") && shop.titleSnippet().contains(shop.glyphs()),
                "Copyable title snippet scopes the GUI glyphs to their own font");
        legacyFonts(snapshot);

        byte[] beforeFont = Files.readAllBytes(fontFile), beforeSource = Files.readAllBytes(root.resolve("guis/shop.yml"));
        for (String[] invalid : new String[][] {{"gui.height", "0"}, {"gui.height", "2.5"}, {"gui.ascent", "257"},
                {"gui.rows", "7"}, {"gui.offset", "2048"}, {"gui.advance", "-2048"}, {"gui.character", "U+EA08"},
                {"gui.character", "A"}, {"gui.character", "hello"}, {"gui.texture", "../escape.png"}, {"gui.texture", "missing.png"},
                {"gui.legacy-title", "maybe"}, {"gui.character", "U+EB03"}, {"gui.offset", "-10"}}) {
            reject(() -> store.run(oraxen, "shop", invalid[0], invalid[1]), "Reject invalid GUI input: " + Arrays.toString(invalid));
            check(Arrays.equals(beforeFont, Files.readAllBytes(fontFile)) && Arrays.equals(beforeSource, Files.readAllBytes(root.resolve("guis/shop.yml"))),
                    "Invalid GUI edit preserves the published font and saved definition");
        }
        store.run(oraxen, "shop", "gui.legacy-title", "false");
        store.run(oraxen, "shop", "gui.ascent", "10");
        store.run(oraxen, "shop", "gui.offset", "-10");
        store.run(oraxen, "shop", "gui.advance", "-245");
        var edited = store.run(oraxen, "shop", "gui.character", "U+E111");
        check(edited.guis().get("shop").code().equals("U+E111") && edited.guis().get("shop").ascent() == 10
                && edited.guis().get("shop").offset() == -10 && edited.guis().get("shop").advance() == -245,
                "Font glyph and spacing remain editable and persist together");
        check(store.run(oraxen, null, null, null).guis().get("shop").ascent() == 10, "Defaults never overwrite GUI customizations on reload");
        reject(() -> store.run(oraxen, "shop", "material", "PAPER"), "Item settings cannot silently alter a GUI");
        reject(() -> store.run(oraxen, "shop", "create", ""), "Creating an item cannot overwrite a GUI definition");
        store.run(oraxen, "new_gui", "create-gui", "");
        check(!Files.exists(oraxen.resolve("pack/assets/strafe_pack/font/gui/new_gui.json")), "Unassigned GUI definitions do not publish missing textures");
        var assigned = store.run(oraxen, "new_gui", "gui.texture", "guide.png");
        check(assigned.guis().get("new_gui").texture().equals("strafe/textures/gui/guide.png"), "GUI picker pins short uploaded texture names");
        check(Files.exists(oraxen.resolve("pack/assets/strafe_pack/font/gui/new_gui.json")), "Assigning a texture publishes the new GUI font");
        store.run(oraxen, "new_gui", "gui.texture", "none");
        check(!Files.exists(oraxen.resolve("pack/assets/strafe_pack/font/gui/new_gui.json")), "Clearing a texture removes the unused font");
        store.run(oraxen, "shop", "delete", "");
        check(!store.run(oraxen, null, null, null).guis().containsKey("shop") && !Files.exists(fontFile),
                "Deleting a GUI prunes its font and does not reinstall the default");
        check(Arrays.equals(Files.readAllBytes(existingFont), unrelatedFont), "GUI edits and deletion preserve unrelated font providers");
        placeholders(snapshot);
        System.out.println("Managed GUI verification passed: " + checks + " assertions");
    }

    private static void placeholders(ManagedPackStore.Snapshot snapshot) throws Exception {
        StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        PackEditor editor = mock(PackEditor.class, CALLS_REAL_METHODS);
        var pluginField = PackEditor.class.getDeclaredField("plugin"); pluginField.setAccessible(true); pluginField.set(editor, plugin);
        var snapshotField = PackEditor.class.getDeclaredField("snapshot"); snapshotField.setAccessible(true); snapshotField.set(editor, snapshot);
        when(plugin.getPackEditor()).thenReturn(editor);
        TeamPlaceholderExpansion placeholders = new TeamPlaceholderExpansion(plugin, null, null);
        org.bukkit.entity.Player player = mock(org.bukkit.entity.Player.class);
        java.util.UUID id = java.util.UUID.randomUUID(); when(player.getUniqueId()).thenReturn(id);
        when(player.isOp()).thenReturn(true);
        var title = net.kyori.adventure.text.Component.text("My Shop");
        check(placeholders.onRequest(player, "gui_shop").isEmpty(), "Players without a confirmed pack load receive a plain-title placeholder");
        check(placeholders.onRequest(player, "gui_legacy_shop").isEmpty(), "Legacy titles hide background glyphs when the player has no pack");
        check(editor.guiTitle(id, "shop", title) == title, "Core GUI integration returns the original title when the pack is absent");
        when(plugin.isResourcePackLoaded(id)).thenReturn(true);
        check(placeholders.onRequest(player, "gui_shop").contains("strafe_pack:gui/shop"), "Loaded-pack players receive the GUI font title");
        check(placeholders.onRequest(player, "gui_legacy_shop").equals("&r&f" + snapshot.guis().get("shop").glyphs() + "&r"),
                "DeluxeMenus placeholder uses legacy formatting and the exported raw glyphs");
        check(placeholders.onRequest(player, "gui_legacy_missing").isEmpty(), "Unknown legacy GUI titles remain empty");
        check(placeholders.onRequest(null, "gui_shop").contains("strafe_pack:gui/shop"), "Null-context placeholder queries expose the reusable title snippet");
        var rendered = editor.guiTitle(id, "shop", title);
        check(rendered.font().asString().equals("strafe_pack:gui/shop")
                && rendered.children().getFirst().font().asString().equals("minecraft:default"), "Core GUI integration scopes bitmap glyphs and ordinary title text to their correct fonts");
        check(editor.guiTitle(id, "missing", title) == title, "Unknown GUI IDs preserve the plain inventory title");
        check(editor.complete(player, new String[]{"pack", "create", "my_menu", "g"}).equals(java.util.List.of("gui")), "GUI type is offered by command completion");
        check(editor.complete(player, new String[]{"pack", "guirows", "shop", ""}).size() == 6, "Row completion exposes only supported chest sizes");
        check(editor.command(player, new String[]{"pack", "guititle", "shop"}), "GUI title command accepts a managed GUI");
        try (var bukkit = mockStatic(org.bukkit.Bukkit.class)) {
            var inventory = mock(org.bukkit.inventory.Inventory.class);
            java.util.List<net.kyori.adventure.text.Component> titles = new java.util.ArrayList<>();
            bukkit.when(() -> org.bukkit.Bukkit.createInventory(any(org.bukkit.inventory.InventoryHolder.class), eq(45), any(net.kyori.adventure.text.Component.class)))
                    .thenAnswer(call -> { when(inventory.getHolder()).thenReturn(call.getArgument(0)); titles.add(call.getArgument(2)); return inventory; });
            editor.command(player, new String[]{"pack", "preview", "shop"});
            check(titles.size() == 1 && titles.getFirst().font().asString().equals("strafe_pack:gui/shop"), "Preview uses the configured five-row size and loaded-pack title");
            var view = mock(org.bukkit.inventory.InventoryView.class); when(view.getTopInventory()).thenReturn(inventory);
            var click = mock(org.bukkit.event.inventory.InventoryClickEvent.class); when(click.getView()).thenReturn(view);
            editor.click(click); verify(click).setCancelled(true); checks++;
            var drag = mock(org.bukkit.event.inventory.InventoryDragEvent.class); when(drag.getView()).thenReturn(view);
            editor.drag(drag); verify(drag).setCancelled(true); checks++;
            when(plugin.isResourcePackLoaded(id)).thenReturn(false);
            editor.command(player, new String[]{"pack", "preview", "shop"});
            check(titles.getLast().font() == null, "Pack-free previews render an ordinary inventory title");
        }
    }

    private static void legacyFonts(ManagedPackStore.Snapshot snapshot) throws Exception {
        var guis = snapshot.guis().values();
        check(guis.stream().allMatch(ManagedGui::legacyTitle), "Bundled shop and guide export legacy title glyphs");
        var root = JsonParser.parseString("{\"providers\":[{\"type\":\"space\",\"advances\":{\"X\":3}},{\"type\":\"reference\",\"id\":\"minecraft:include/default\"}]}").getAsJsonObject();
        var original = root.deepCopy();
        check(LegacyGuiFonts.merge(root, guis), "Legacy export adds references to the finished default font");
        var merged = root.getAsJsonArray("providers");
        check(merged.size() == 4 && merged.get(2).equals(original.getAsJsonArray("providers").get(0))
                && merged.get(3).equals(original.getAsJsonArray("providers").get(1)), "Legacy merge retains unrelated providers exactly");
        check(merged.get(0).getAsJsonObject().get("id").getAsString().equals("strafe_pack:gui/guide")
                && merged.get(1).getAsJsonObject().get("id").getAsString().equals("strafe_pack:gui/shop"), "Both background fonts are referenced deterministically");
        check(!LegacyGuiFonts.merge(root, guis), "Repeating a generated-font merge is idempotent");
        LegacyGuiFonts.merge(root, java.util.List.of(snapshot.guis().get("shop")));
        check(root.getAsJsonArray("providers").size() == 3, "Removing a GUI prunes only its managed font reference");
        LegacyGuiFonts.merge(root, java.util.List.of());
        check(root.equals(original), "Disabling legacy titles restores all original font providers");
        for (String conflict : java.util.List.of(
                "{\"providers\":[{\"type\":\"bitmap\",\"chars\":[\"\\uEB02\"]}]}",
                "{\"providers\":[{\"type\":\"space\",\"advances\":{\"\\uEA08\":5}}]}",
                "{\"providers\":{}}")) {
            var conflicting = JsonParser.parseString(conflict).getAsJsonObject(); var before = conflicting.deepCopy();
            reject(() -> LegacyGuiFonts.merge(conflicting, guis), "Reject conflicting or malformed existing default fonts");
            check(conflicting.equals(before), "Font conflict leaves existing providers unchanged");
        }
        var old = new YamlConfiguration(); old.set("character", "U+EB02");
        check(ManagedGui.read("shop", old, "strafe/textures/gui/shop.png").legacyTitle(), "Older bundled GUI definitions gain legacy support without overwriting their settings");
        check(!ManagedGui.read("custom", old, "strafe/textures/gui/shop.png").legacyTitle(), "Custom GUI definitions require opt-in legacy export");
    }

    private interface Attempt { void run() throws Exception; }
    private static void reject(Attempt attempt, String reason) throws Exception {
        try { attempt.run(); } catch (java.io.IOException expected) { check(true, reason); return; }
        throw new AssertionError(reason);
    }
    private static void check(boolean condition, String reason) { if (!condition) throw new AssertionError(reason); checks++; }
}
