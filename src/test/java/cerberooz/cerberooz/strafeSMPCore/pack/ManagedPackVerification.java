package cerberooz.cerberooz.strafeSMPCore.pack;

import com.google.gson.JsonParser;
import java.nio.file.*;
import java.util.Arrays;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import org.bukkit.configuration.file.YamlConfiguration;

/** Disk-level publication, allocation and rollback checks; no network or running server. */
public final class ManagedPackVerification {
    private static int assertions;
    public static void main(String[] args) throws Exception {
        vanillaFallbacks();
        try (var registries = org.mockito.Mockito.mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = org.mockito.Mockito.mock(io.papermc.paper.registry.RegistryAccess.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var itemRegistry = org.bukkit.Registry.ITEM;
            var blockRegistry = org.bukkit.Registry.BLOCK;
            org.mockito.Mockito.doReturn(null).when(blockRegistry).get(org.mockito.ArgumentMatchers.any(org.bukkit.NamespacedKey.class));
            org.mockito.Mockito.doReturn(null).when(itemRegistry).get(org.mockito.ArgumentMatchers.any(org.bukkit.NamespacedKey.class));
            org.mockito.Mockito.doReturn(null).when(itemRegistry).getOrThrow(org.mockito.ArgumentMatchers.any(net.kyori.adventure.key.Key.class));
            org.mockito.Mockito.doReturn(org.mockito.Mockito.mock(org.bukkit.inventory.ItemType.class))
                    .when(itemRegistry).get(org.mockito.ArgumentMatchers.any(org.bukkit.NamespacedKey.class));
            solarisDefaultsUpgrade();
            ManagedGuiVerification.run();
            publicationConflicts();
            run();
        }
    }

    private static void vanillaFallbacks() throws Exception {
        for (String name : VanillaBlockModels.BLOCKS) {
            var vanilla = VanillaBlockModels.definition(name).getAsJsonObject("model");
            check(vanilla.get("model").getAsString().equals("minecraft:block/" + name),
                    "Vanilla block fallback references an existing block model: " + name);
            var root = JsonParser.parseString("{\"model\":{\"type\":\"minecraft:range_dispatch\","
                    + "\"property\":\"minecraft:custom_model_data\",\"entries\":[{\"threshold\":1001,"
                    + "\"model\":{\"type\":\"minecraft:model\",\"model\":\"strafe_pack:item/rtp\"}}],"
                    + "\"fallback\":{\"type\":\"minecraft:model\",\"model\":\"minecraft:item/" + name + "\"}}}");
            var dispatch = root.getAsJsonObject().getAsJsonObject("model");
            var before = dispatch.get("entries").deepCopy();
            check(VanillaBlockModels.repair(root, name, vanilla)
                            && dispatch.getAsJsonObject("fallback").get("model").getAsString().equals("minecraft:block/" + name)
                            && dispatch.get("entries").equals(before),
                    "Repair leaves custom thresholds and models intact: " + name);
            if (name.equals("grass_block"))
                check(dispatch.getAsJsonObject("fallback").get("tints").equals(vanilla.get("tints")),
                        "Grass retains vanilla grass colouring");
            check(!VanillaBlockModels.repair(root, name, vanilla), "Repeated pack builds are idempotent: " + name);
        }
        for (String name : VanillaBlockModels.MENU_MATERIALS) {
            var vanilla = VanillaBlockModels.definition(name).getAsJsonObject("model");
            String legacy = name.equals("chest") ? "builtin/entity" : "item/generated";
            var root = JsonParser.parseString("""
                    {"model":{"type":"minecraft:select","property":"minecraft:custom_model_data","cases":[],
                      "fallback":{"type":"minecraft:range_dispatch","property":"minecraft:custom_model_data",
                        "entries":[{"threshold":201,"model":{"type":"minecraft:model","model":"strafe_pack:item/test"}}],
                        "fallback":{"type":"minecraft:model","model":"minecraft:%s"}}}}
                    """.formatted(legacy)).getAsJsonObject();
            var dispatch = root.getAsJsonObject("model").getAsJsonObject("fallback");
            var entries = dispatch.get("entries").deepCopy();
            check(VanillaBlockModels.repair(root, name, vanilla)
                            && dispatch.get("fallback").equals(vanilla) && dispatch.get("entries").equals(entries),
                    "Restores the vanilla rank menu material while preserving custom thresholds: " + name);
            check(!VanillaBlockModels.repair(root, name, vanilla), "Rank menu fallback repair is idempotent: " + name);
        }
    }
    private static void run() throws Exception {
        Path directory = Files.createTempDirectory("strafe-managed-pack-");
        Path core = directory.resolve("Core"), oraxen = directory.resolve("Oraxen");
        ManagedPackStore store = new ManagedPackStore(core);
        var oraxenSettings = new YamlConfiguration();
        oraxenSettings.set("unrelated-setting", "preserved");
        Files.createDirectories(oraxen);
        oraxenSettings.save(oraxen.resolve("settings.yml").toFile());
        store.run(oraxen, null, null, null);
        var publishedSettings = YamlConfiguration.loadConfiguration(oraxen.resolve("settings.yml").toFile());
        check(publishedSettings.getBoolean("Pack.generation.appearance.model_data_float")
                && publishedSettings.getString("unrelated-setting").equals("preserved"),
                "Enables vanilla CMD routing while preserving Oraxen settings");
        var defaults = YamlConfiguration.loadConfiguration(oraxen.resolve("items/strafe_pack_manager.yml").toFile());
        check(defaults.getString("strafe_pack_anvil_paper.Components.item_model").equals("minecraft:paper"),
                "Managed items point at a vanilla model for pack-free clients");
        check(defaults.getString("strafe_pack_solaris_sword.material").equals("NETHERITE_SWORD")
                        && defaults.getString("strafe_pack_solaris_sword.Components.item_model").equals("minecraft:netherite_sword"),
                "Solaris uses a normal netherite sword model when the resource pack is absent");
        check(defaults.getString("strafe_pack_solaris_sword.Pack.model").equals("strafe_pack:item/solaris_sword")
                        && defaults.getInt("strafe_pack_solaris_sword.Pack.custom_model_data") > 0,
                "Solaris appearance is selected through managed custom model data");
        check(json(oraxen.resolve("pack/assets/strafe_pack/models/item/solaris_sword.json"))
                        .get("parent").getAsString().equals("strafe:solaris_sword"),
                "Solaris generated wrapper references the imported sword model");
        var solaris = json(oraxen.resolve("pack/assets/strafe/models/solaris_sword.json"));
        var solarisSource = json(core.resolve("pack-manager/models/solaris_sword.json"));
        check(solaris.getAsJsonObject("textures").get("0").getAsString().equals("strafe:solaris_sword")
                        && solaris.getAsJsonObject("textures").get("particle").getAsString().equals("strafe:solaris_sword"),
                "Solaris texture references resolve to the published texture namespace");
        check(solaris.get("elements").equals(solarisSource.get("elements"))
                        && solaris.get("display").equals(solarisSource.get("display")),
                "Solaris geometry and held-item transforms survive the import");
        check(Arrays.equals(Files.readAllBytes(core.resolve("pack-manager/textures/solaris_sword.png")),
                        Files.readAllBytes(oraxen.resolve("pack/assets/strafe/textures/solaris_sword.png"))),
                "Solaris texture is published without altering the supplied image");
        checkRankMenuItem(defaults, "bundle_pro", "LIGHT_BLUE_BUNDLE", 101);
        checkRankMenuItem(defaults, "bundle_tuff", "BLUE_BUNDLE", 102);
        checkRankMenuItem(defaults, "bundle_booster", "PINK_BUNDLE", 103);
        checkRankMenuItem(defaults, "bundle_booster_plus", "MAGENTA_BUNDLE", 104);
        checkRankMenuItem(defaults, "bundle_stride", "LIME_BUNDLE", 105);
        checkRankMenuItem(defaults, "bundle_strafe", "CYAN_BUNDLE", 106);
        checkRankMenuItem(defaults, "bundle_strafe_plus", "YELLOW_BUNDLE", 107);
        checkRankMenuItem(defaults, "bundle_supreme", "RED_BUNDLE", 108);
        checkRankMenuItem(defaults, "bundle_media", "RED_BUNDLE", 109);
        checkRankMenuItem(defaults, "gui_store", "EMERALD", 201);
        checkRankMenuItem(defaults, "gui_kits", "CHEST", 202);
        checkRankMenuItem(defaults, "gui_discord", "BELL", 203);
        check(Files.exists(core.resolve("pack-manager/.defaults-rtp4-installed")),
                "RTP defaults install independently of the existing v1 defaults");
        check(defaults.getInt("strafe_pack_rtp_overworld.Pack.custom_model_data") == 1001
                && defaults.getString("strafe_pack_rtp_overworld.material").equals("GRASS_BLOCK")
                && defaults.getInt("strafe_pack_rtp_back.Pack.custom_model_data") == 1004,
                "RTP models retain their supplied material and CMD mapping");
        check(Files.isDirectory(core.resolve("pack-manager/models")) && Files.isDirectory(core.resolve("pack-manager/textures")), "Simple dump folders are created automatically");
        check(!Files.exists(core.resolve("pack-manager/assets")), "Fresh installs do not require a resource-pack folder tree");
        Path assets = core.resolve("pack-manager/assets/strafe");
        Files.createDirectories(assets.resolve("models/item"));
        Files.createDirectories(assets.resolve("equipment"));
        png(assets.resolve("textures/item/icon.png"), 0xff00aaff);
        png(assets.resolve("textures/block/placed.png"), 0xffaa3300);
        var first = store.run(oraxen, "z_last", "create", "");
        int initialCmd = first.items().get("z_last").cmd();
        var second = store.run(oraxen, "a_first", "create", "");
        check(second.items().get("z_last").cmd() == initialCmd, "Existing CMD remains stable when earlier ID is created");
        check(second.items().get("a_first").cmd() != initialCmd, "New ID receives a free CMD");
        store.run(oraxen, "z_last", "item.texture", "strafe/textures/item/icon.png");
        var blocks = store.run(oraxen, "z_last", "block.texture", "strafe:block/placed");
        int blockState = blocks.items().get("z_last").variation();
        var moreBlocks = store.run(oraxen, "a_first", "block.texture", "strafe:block/placed");
        check(moreBlocks.items().get("a_first").variation() != blockState, "New block does not steal persisted block state");
        Path held = oraxen.resolve("pack/assets/strafe_pack/models/item/z_last.json");
        Path placed = oraxen.resolve("pack/assets/strafe_pack/models/block/z_last.json");
        check(json(held).getAsJsonObject("textures").get("layer0").getAsString().equals("strafe:item/icon"), "Held item uses item icon");
        check(json(placed).getAsJsonObject("textures").get("all").getAsString().equals("strafe:block/placed"), "Placed block has independent texture");
        var generated = YamlConfiguration.loadConfiguration(oraxen.resolve("items/strafe_pack_manager.yml").toFile());
        check(generated.getString("strafe_pack_z_last.Pack.model").equals("strafe_pack:item/z_last"), "Oraxen item points at held model");
        check(generated.getString("strafe_pack_z_last.Mechanics.block.appearance.model").equals("strafe_pack:block/z_last"), "Oraxen block points at placed model");
        check(generated.getMapList("strafe_pack_z_last.Mechanics.block.breaking").getFirst().containsKey("else"), "Placed block has a matching default break rule");
        png(assets.resolve("textures/item/new_upload.png"), 0xffcccccc);
        var refreshed = store.run(oraxen, null, null, null);
        check(refreshed.catalog().textures().contains("strafe/textures/item/new_upload.png"), "Reload discovers newly uploaded assets");
        byte[] original = Files.readAllBytes(held);
        reject(() -> store.run(oraxen, "z_last", "custom-model-data", Integer.toString(refreshed.items().get("a_first").cmd())), "Reject conflicting CMD");
        check(Arrays.equals(original, Files.readAllBytes(held)), "Failed edit leaves published model unchanged");
        reject(() -> store.run(oraxen, "z_last", "item.texture", "../escape.png"), "Reject path traversal");
        Files.writeString(assets.resolve("models/item/missing.json"), "{\"parent\":\"strafe:item/absent\"}");
        reject(() -> store.run(oraxen, null, null, null), "Reject missing custom model dependency");
        Files.delete(assets.resolve("models/item/missing.json"));
        Files.writeString(assets.resolve("equipment/helmet.json"), "{\"layers\":{\"humanoid\":[{\"texture\":\"strafe:leather\"}]}}");
        store.run(oraxen, "z_last", "material", "DIAMOND_HELMET");
        store.run(oraxen, "z_last", "equipment.model", "strafe:helmet");
        generated = YamlConfiguration.loadConfiguration(oraxen.resolve("items/strafe_pack_manager.yml").toFile());
        check(generated.getString("strafe_pack_z_last.Components.equippable.slot").equals("HEAD"), "Equipment maps to armor slot");
        Path foreign = oraxen.resolve("pack/assets/other/keep.json");
        Files.createDirectories(foreign.getParent()); Files.writeString(foreign, "{}");
        store.run(oraxen, "z_last", "delete", "");
        check(Files.exists(foreign), "Deletion preserves unrelated pack files");
        check(!Files.exists(held) && !Files.exists(placed), "Deletion prunes only owned generated models");
        png(oraxen.resolve("pack/pack.png"), 0xff111111);
        byte[] originalIcon = Files.readAllBytes(oraxen.resolve("pack/pack.png"));
        png(core.resolve("pack-manager/pack.png"), 0xff00ffff);
        store.run(oraxen, null, null, null);
        check(!Arrays.equals(originalIcon, Files.readAllBytes(oraxen.resolve("pack/pack.png"))), "Configured pack icon is applied");
        Files.delete(core.resolve("pack-manager/pack.png"));
        store.run(oraxen, null, null, null);
        check(Arrays.equals(originalIcon, Files.readAllBytes(oraxen.resolve("pack/pack.png"))), "Removing icon override restores original");
        store.run(oraxen, "a_first", "item.texture", "none");
        store.run(oraxen, "a_first", "item.parent", "diamond_pickaxe");
        check(json(oraxen.resolve("pack/assets/strafe_pack/models/item/a_first.json")).get("parent").getAsString().equals("minecraft:item/diamond_pickaxe"), "Vanilla model template is honored without an uploaded texture");
        Path dump = core.resolve("pack-manager");
        png(dump.resolve("textures/my_item.png"), 0xff55aaff);
        String uploadedModel = "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"my_item\"}}";
        Files.writeString(dump.resolve("models/my_model.json"), uploadedModel);
        Files.writeString(dump.resolve("models/my_block.json"), "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"my_item.png\"}}");
        Files.writeString(dump.resolve("models/my_armor.json"), "{\"layers\":{\"humanoid\":[{\"texture\":\"my_item\"}]}}");
        var flat = store.run(oraxen, "dump_item", "create", "");
        check(flat.catalog().completions().get("textures").contains("my_item.png"), "Texture dump filename appears in reload completion");
        check(flat.catalog().completions().get("models").contains("my_model.json"), "Model dump filename appears in reload completion");
        check(flat.catalog().completions().get("equipment").contains("my_armor.json"), "Equipment JSON is detected in model dump");
        var mapped = store.run(oraxen, "dump_item", "item.texture", "my_item.png");
        int assigned = mapped.items().get("dump_item").cmd();
        check(assigned > 0, "PNG assignment has automatic model data");
        Path mappedModel = oraxen.resolve("pack/assets/strafe_pack/models/item/dump_item.json");
        check(json(mappedModel).getAsJsonObject("textures").get("layer0").getAsString().equals("strafe:my_item"), "Flat PNG is automatically mapped to a generated model");
        var saved = YamlConfiguration.loadConfiguration(dump.resolve("items/dump_item.yml").toFile());
        check(saved.getString("item.texture").equals("strafe/textures/my_item.png"), "Selected filename is pinned to its resolved asset");
        store.run(oraxen, "dump_item", "item.model", "my_model.json");
        check(json(mappedModel).get("parent").getAsString().equals("strafe:my_model"), "Model filename automatically resolves");
        check(json(oraxen.resolve("pack/assets/strafe/models/my_model.json")).getAsJsonObject("textures").get("layer0").getAsString().equals("strafe:my_item"), "Imported model texture references are remapped");
        check(Files.readString(dump.resolve("models/my_model.json")).equals(uploadedModel), "Uploaded model source remains unchanged");
        store.run(oraxen, "dump_item", "block.model", "my_block.json");
        check(json(oraxen.resolve("pack/assets/strafe_pack/models/block/dump_item.json")).get("parent").getAsString().equals("strafe:my_block"), "Placed block uses an independent dump model");
        store.run(oraxen, "dump_item", "material", "DIAMOND_HELMET");
        var equipped = store.run(oraxen, "dump_item", "equipment.model", "my_armor.json");
        check(equipped.items().get("dump_item").cmd() == assigned, "Automatic model data stays stable through edits");
        check(Files.exists(oraxen.resolve("pack/assets/strafe/textures/entity/equipment/humanoid/my_item.png")), "Equipment texture layout is generated automatically");
        check(equipped.catalog().completions().get("textures").contains("my_item.png"), "Generated equipment aliases do not cause filename ambiguity");
        store.run(oraxen, "a_first", "item.texture", "new_upload.png");
        png(dump.resolve("textures/new_upload.png"), 0xff123456);
        var duplicated = store.run(oraxen, null, null, null);
        check(duplicated.items().get("a_first").texture().equals("strafe/textures/item/new_upload.png"), "Later filename duplicates cannot remap an existing item");
        check(!duplicated.catalog().completions().get("textures").contains("new_upload.png"), "Ambiguous filenames are excluded from short completion");
        reject(() -> store.run(oraxen, "a_first", "item.texture", "new_upload.png"), "Ambiguous filename assignments are rejected");
        store.run(oraxen, "a_first", "item.texture", "textures/item/new_upload.png");
        check(json(oraxen.resolve("pack/assets/strafe_pack/models/item/a_first.json")).getAsJsonObject("textures").get("layer0").getAsString().equals("strafe:item/new_upload"), "Relative paths disambiguate duplicate names");
        System.out.println("Managed pack verification passed: " + assertions + " assertions; fixtures: " + directory);
    }
    private static void solarisDefaultsUpgrade() throws Exception {
        Path core = Files.createTempDirectory("strafe-solaris-upgrade-");
        Path root = core.resolve("pack-manager");
        Files.createDirectories(root);
        Files.write(root.resolve(".defaults-v1-installed"), new byte[0]);
        Files.write(root.resolve(".defaults-rtp4-installed"), new byte[0]);
        ManagedPackStore store = new ManagedPackStore(core);
        var installed = store.run(null, null, null, null);
        check(installed.items().containsKey("solaris_sword")
                        && Files.exists(root.resolve(".defaults-solaris-installed")),
                "Existing installations receive Solaris independently of earlier default bundle markers");
        check(installed.items().get("solaris_sword").material() == org.bukkit.Material.NETHERITE_SWORD,
                "Solaris upgrade installs the vanilla netherite fallback material");
        store.run(null, "solaris_sword", "material", "DIAMOND_SWORD");
        var reloaded = store.run(null, null, null, null);
        check(reloaded.items().get("solaris_sword").material() == org.bukkit.Material.DIAMOND_SWORD,
                "Later reloads preserve customized Solaris definitions");
        store.run(null, "solaris_sword", "delete", "");
        check(!store.run(null, null, null, null).items().containsKey("solaris_sword"),
                "A deliberately deleted Solaris definition is not recreated on every reload");
    }

    private static void publicationConflicts() throws Exception {
        Path directory = Files.createTempDirectory("strafe-pack-repair-");
        Path core = directory.resolve("Core"), oraxen = directory.resolve("Oraxen");
        ManagedPackStore store = new ManagedPackStore(core);
        Path output = oraxen.resolve("pack/assets/strafe/textures/anvil_paper.png");
        png(output, 0xff338877);
        byte[] conflict = Files.readAllBytes(output);
        Path shared = oraxen.resolve("pack/assets/strafe/textures/gui_store.png");
        try (var resource = ManagedPackVerification.class.getResourceAsStream("/pack-manager/textures/gui_store.png")) {
            Files.write(shared, resource.readAllBytes());
        }
        Path unrelated = oraxen.resolve("pack/assets/other/keep.txt");
        Files.createDirectories(unrelated.getParent());
        Files.writeString(unrelated, "unrelated pack content");
        Path settings = oraxen.resolve("settings.yml");
        Files.writeString(settings, "unrelated: preserved\n");
        byte[] beforeSettings = Files.readAllBytes(settings);
        Path manifest = core.resolve("pack-manager/published.yml");
        try {
            store.run(oraxen, null, null, null);
            throw new AssertionError("Normal reload must reject a conflicting unowned texture");
        } catch (java.io.IOException expected) {
            check(expected.getMessage().contains("/strafe pack repair"), "Conflict explains the recovery command");
        }
        check(Arrays.equals(conflict, Files.readAllBytes(output)) && !Files.exists(manifest)
                        && !Files.exists(oraxen.resolve("items/strafe_pack_manager.yml")),
                "Conflict preflight leaves exports and publication ownership untouched");
        check(Arrays.equals(beforeSettings, Files.readAllBytes(settings)), "Failed publication rolls back Oraxen settings");
        store.repair(oraxen);
        Path source = core.resolve("pack-manager/textures/anvil_paper.png");
        check(Arrays.equals(Files.readAllBytes(source), Files.readAllBytes(output)), "Repair replaces the conflicting anvil export from its authoritative source");
        Path backup;
        try (var backups = Files.list(core.resolve("pack-manager/publication-backups"))) { backup = backups.findFirst().orElseThrow(); }
        check(Arrays.equals(conflict, Files.readAllBytes(backup.resolve("pack/assets/strafe/textures/anvil_paper.png"))),
                "Repair preserves the exact conflicting texture in its backup");
        var info = YamlConfiguration.loadConfiguration(backup.resolve("repair.yml").toFile());
        check(info.getString("destination").equals(oraxen.toAbsolutePath().normalize().toString())
                        && info.getStringList("files").contains("pack/assets/strafe/textures/anvil_paper.png"),
                "Backup records the export destination and affected file paths");
        var ownership = YamlConfiguration.loadConfiguration(manifest.toFile());
        check(ownership.getMapList("files").stream().anyMatch(entry -> "pack/assets/strafe/textures/anvil_paper.png".equals(entry.get("path"))),
                "Repaired conflicting export is tracked for subsequent updates");
        check(ownership.getMapList("files").stream().noneMatch(entry -> "pack/assets/strafe/textures/gui_store.png".equals(entry.get("path"))),
                "Repair does not claim an identical preexisting shared texture");
        check(Files.readString(unrelated).equals("unrelated pack content"), "Repair leaves unrelated Oraxen assets intact");
        store.run(oraxen, null, null, null);
        png(source, 0xff123456);
        store.run(oraxen, null, null, null);
        check(Arrays.equals(Files.readAllBytes(source), Files.readAllBytes(output)), "Normal source updates work after repair and subsequent reload");

        png(output, 0xffcc2255);
        byte[] edited = Files.readAllBytes(output), previousManifest = Files.readAllBytes(manifest);
        reject(() -> store.run(oraxen, null, null, null), "Normal reload still rejects external changes to a managed export");
        check(Arrays.equals(edited, Files.readAllBytes(output)) && Arrays.equals(previousManifest, Files.readAllBytes(manifest)),
                "Rejected managed conflict retains the external edit and previous manifest");
        // Preflight sees a new target, but its parent cannot be created during publication.
        Path blockedSource = core.resolve("pack-manager/textures/z_blocked/icon.png");
        png(blockedSource, 0xff112233);
        Path blockedParent = oraxen.resolve("pack/assets/strafe/textures/z_blocked");
        Files.writeString(blockedParent, "keep this unrelated file");
        reject(() -> store.repair(oraxen), "Repair reports a failure halfway through output publication");
        check(Arrays.equals(edited, Files.readAllBytes(output)) && Arrays.equals(previousManifest, Files.readAllBytes(manifest)),
                "Failed repair restores previously changed exports and keeps the previous manifest");
        check(Files.readString(blockedParent).equals("keep this unrelated file"), "Failed repair preserves the blocking unrelated file");
        Files.delete(blockedSource);
        store.repair(oraxen);
        check(Arrays.equals(Files.readAllBytes(source), Files.readAllBytes(output)), "Repair succeeds after the blocked source is removed");

        Path obsoleteSource = core.resolve("pack-manager/textures/obsolete.png");
        Path obsoleteOutput = oraxen.resolve("pack/assets/strafe/textures/obsolete.png");
        png(obsoleteSource, 0xff112233);
        store.run(oraxen, null, null, null);
        Files.delete(obsoleteSource);
        png(obsoleteOutput, 0xff445566);
        byte[] obsolete = Files.readAllBytes(obsoleteOutput);
        reject(() -> store.run(oraxen, null, null, null), "Normal reload protects an externally changed stale export");
        store.repair(oraxen);
        check(!Files.exists(obsoleteOutput), "Repair prunes a stale export after backing it up");
        try (var backups = Files.list(core.resolve("pack-manager/publication-backups"))) {
            boolean found = false;
            for (Path folder : backups.toList()) {
                Path copy = folder.resolve("pack/assets/strafe/textures/obsolete.png");
                if (Files.exists(copy) && Arrays.equals(obsolete, Files.readAllBytes(copy))) {
                    found = Files.exists(folder.resolve("published.yml")); break;
                }
            }
            check(found, "Stale export backup retains exact bytes and its previous publication manifest");
        }

        Path blockedCore = directory.resolve("BlockedCore");
        ManagedPackStore blockedStore = new ManagedPackStore(blockedCore);
        Path blockedOraxen = directory.resolve("BlockedOraxen");
        blockedStore.run(blockedOraxen, null, null, null);
        Path blockedOutput = blockedOraxen.resolve("pack/assets/strafe/textures/anvil_paper.png");
        png(blockedOutput, 0xff332211);
        byte[] blockedBefore = Files.readAllBytes(blockedOutput);
        Path blockedManifest = blockedCore.resolve("pack-manager/published.yml");
        byte[] blockedManifestBefore = Files.readAllBytes(blockedManifest);
        Files.writeString(blockedCore.resolve("pack-manager/publication-backups"), "not a directory");
        reject(() -> blockedStore.repair(blockedOraxen), "Repair aborts if it cannot save backups");
        check(Arrays.equals(blockedBefore, Files.readAllBytes(blockedOutput))
                        && Arrays.equals(blockedManifestBefore, Files.readAllBytes(blockedManifest)),
                "Backup failure leaves exported assets and ownership unchanged");
        reject(() -> store.repair(null), "Repair requires an Oraxen destination");
    }

    private static void checkRankMenuItem(YamlConfiguration defaults, String id, String material, int cmd) {
        String key = "strafe_pack_" + id;
        check(material.equals(defaults.getString(key + ".material"))
                        && ("minecraft:" + material.toLowerCase(java.util.Locale.ROOT)).equals(defaults.getString(key + ".Components.item_model"))
                        && defaults.getInt(key + ".Pack.custom_model_data") == cmd
                        && ("strafe_pack:item/" + id).equals(defaults.getString(key + ".Pack.model")),
                "Fresh install publishes the rank menu material, model and custom model data: " + id);
    }
    private static com.google.gson.JsonObject json(Path file) throws Exception { return JsonParser.parseString(Files.readString(file)).getAsJsonObject(); }
    private static void png(Path file, int color) throws Exception {
        Files.createDirectories(file.getParent());
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) image.setRGB(x, y, color);
        ImageIO.write(image, "png", file.toFile());
    }
    private interface Attempt { void run() throws Exception; }
    private static void reject(Attempt attempt, String reason) throws Exception {
        try { attempt.run(); } catch (java.io.IOException expected) { check(true, reason); return; }
        throw new AssertionError(reason);
    }
    private static void check(boolean result, String reason) { assertions++; if (!result) throw new AssertionError(reason); }
}
