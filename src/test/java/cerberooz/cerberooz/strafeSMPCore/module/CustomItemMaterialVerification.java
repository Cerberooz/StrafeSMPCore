package cerberooz.cerberooz.strafeSMPCore.module;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.papermc.paper.registry.RegistryAccess;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.CustomModelDataComponent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import static org.mockito.Mockito.*;

/** Real pack merge and appearance refresh; Bukkit boundaries are mocked. */
public final class CustomItemMaterialVerification {
    private static int checks;
    public static void main(String[] args) throws Exception {
        try (var registries = mockStatic(RegistryAccess.class)) {
            var access = mock(RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(RegistryAccess::registryAccess).thenReturn(access);
            Registry<org.bukkit.block.BlockType> blocks = Registry.BLOCK;
            doReturn(null).when(blocks).get(any(NamespacedKey.class));
            AmethystDurabilityVerification.run();
            migrateMendingDefaults();
            JavaPlugin plugin = mock(JavaPlugin.class);
            when(plugin.getConfig()).thenReturn(new YamlConfiguration());
            CustomItemsModule module = mock(CustomItemsModule.class, CALLS_REAL_METHODS);
            YamlConfiguration config = new YamlConfiguration();
            for (String kind : List.of("pickaxe", "sword", "hoe")) {
                String root = "items.amethyst_" + kind;
                config.set(root + ".enabled", true);
                config.set(root + ".material", "DIAMOND_" + kind.toUpperCase(Locale.ROOT));
                config.set(root + ".item-model", "strafesmpcore:amethyst_" + kind);
            }
            set(module, "plugin", plugin); set(module, "itemsConfig", config);
            NamespacedKey marker = new NamespacedKey("strafesmpcore", "custom_item_id");
            set(module, "itemIdKey", marker);
            YamlConfiguration upgraded = new YamlConfiguration();
            for (String kind : List.of("pickaxe", "sword", "hoe"))
                upgraded.set("items.amethyst_" + kind + ".material", "DIAMOND_" + kind.toUpperCase(Locale.ROOT));
            upgraded.set("items.amethyst_pickaxe.enchants.efficiency", 7);
            check(CustomItemsModule.upgradeAmethystMaterials(upgraded), "Existing Diamond defaults upgrade without deleting the configuration");
            for (String kind : List.of("pickaxe", "sword", "hoe"))
                check(upgraded.getString("items.amethyst_" + kind + ".material").equals("NETHERITE_" + kind.toUpperCase(Locale.ROOT)),
                        "Configured Amethyst tool becomes Netherite: " + kind);
            check(upgraded.getInt("items.amethyst_pickaxe.enchants.efficiency") == 7
                    && !CustomItemsModule.upgradeAmethystMaterials(upgraded), "Material migration preserves custom enchantments and runs once");
            upgraded.set("items.amethyst_pickaxe.material", "GOLDEN_PICKAXE");
            check(!CustomItemsModule.upgradeAmethystMaterials(upgraded), "Non-default administrator material choices remain configurable");
            try (var input = CustomItemsModule.class.getResourceAsStream("/custom_items.yml")) {
                var bundled = YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(java.util.Objects.requireNonNull(input), java.nio.charset.StandardCharsets.UTF_8));
                for (String kind : List.of("pickaxe", "sword", "hoe", "elytra"))
                    check(bundled.isBoolean("items.amethyst_"+kind+".unmendable") && !bundled.getBoolean("items.amethyst_"+kind+".unmendable"),
                            "Fresh and upgraded configurations allow Mending by default: "+kind);
                for (String kind : List.of("pickaxe", "sword", "hoe")) {
                    check(bundled.getString("items.amethyst_" + kind + ".material").equals("NETHERITE_" + kind.toUpperCase(Locale.ROOT)), "Fresh install uses Netherite: " + kind);
                    String root = "/custom-items/pack/assets/strafesmpcore/";
                    check(CustomItemsModule.class.getResource(root + "models/item/amethyst_" + kind + ".json") != null
                            && CustomItemsModule.class.getResource(root + "textures/item/amethyst_" + kind + ".png") != null,
                            "Custom model and texture are bundled for this Netherite tool");
                }
            }
            Path temporary = Files.createTempDirectory("strafe-material-models-");
            try {
                Path sword = temporary.resolve("minecraft/items/netherite_sword.json");
                Files.createDirectories(sword.getParent());
                JsonObject existing = JsonParser.parseString("{\"hand_animation_on_swap\":false,\"model\":{\"type\":\"minecraft:range_dispatch\",\"property\":\"minecraft:custom_model_data\",\"entries\":[],\"fallback\":{\"type\":\"minecraft:model\",\"model\":\"minecraft:item/netherite_sword\"}}}").getAsJsonObject();
                Files.writeString(sword, existing.toString());
                Method install = CustomItemsModule.class.getDeclaredMethod("installVanillaItemModelDefinitions", Path.class);
                install.setAccessible(true);
                check((int) install.invoke(module, temporary) > 0, "First installation writes material mappings");
                for (String kind : List.of("pickaxe", "sword", "hoe")) {
                    var materials = CustomItemsModule.modelMaterials("amethyst_" + kind, Material.valueOf("DIAMOND_" + kind.toUpperCase(Locale.ROOT)));
                    check(materials.contains(Material.valueOf("NETHERITE_" + kind.toUpperCase(Locale.ROOT))), "Netherite tier included");
                    check(materials.stream().noneMatch(Material::isLegacy), "Legacy aliases do not create invalid vanilla model paths");
                    for (Material material : Material.values()) if (!material.isLegacy() && material.name().endsWith("_" + kind.toUpperCase(Locale.ROOT))) {
                        check(materials.contains(material), "Every available tier is mapped, including newly supported materials");
                        JsonObject definition = JsonParser.parseString(Files.readString(temporary.resolve("minecraft/items/" + material.name().toLowerCase(Locale.ROOT) + ".json"))).getAsJsonObject();
                        check(definition.getAsJsonObject("model").getAsJsonArray("cases").asList().stream()
                            .anyMatch(element -> element.getAsJsonObject().get("when").getAsString().equals("strafesmpcore:custom_item/amethyst_" + kind)), "Custom appearance is present on this base material");
                    }
                }
                JsonObject merged = JsonParser.parseString(Files.readString(sword)).getAsJsonObject();
                check(merged.getAsJsonObject("model").get("fallback").equals(existing.get("model"))
                    && !merged.get("hand_animation_on_swap").getAsBoolean(), "Other pack mappings and root metadata survive");
                check((int) install.invoke(module, temporary) == 0, "Unchanged reload does not rewrite model definitions");
                config.set("items.amethyst_pickaxe.material", "NETHERITE_PICKAXE");
                config.set("items.amethyst_sword.material", "NETHERITE_SWORD");
                config.set("items.amethyst_hoe.material", "NETHERITE_HOE");
                check((int) install.invoke(module, temporary) == 0, "Changing diamond tools to netherite uses mappings already prepared in the pack");
                generatedPack(module, existing);
                config.set("items.amethyst_pickaxe.item-model", "myserver:new_pickaxe");
                check((int) install.invoke(module, temporary) > 0, "Changing a model updates the material mappings");
                for (Material material : CustomItemsModule.modelMaterials("amethyst_pickaxe", Material.NETHERITE_PICKAXE)) {
                    String json = Files.readString(temporary.resolve("minecraft/items/" + material.name().toLowerCase(Locale.ROOT) + ".json"));
                    check(json.contains("myserver:item/new_pickaxe") && !json.contains("strafesmpcore:item/amethyst_pickaxe"), "All tiers receive the current model without stale duplicate cases");
                }
                appearance(module, marker);
                Path binary = temporary.resolve("textures/sample.png");
                check(CustomItemsModule.writeChangedPackAsset(binary, new byte[]{1,2,3}), "New asset is installed");
                var modified = Files.getLastModifiedTime(binary);
                check(!CustomItemsModule.writeChangedPackAsset(binary, new byte[]{1,2,3}) && Files.getLastModifiedTime(binary).equals(modified), "Identical asset keeps its modification time");
                check(CustomItemsModule.writeChangedPackAsset(binary, new byte[]{1,2,4}), "Changed asset is replaced");
            } finally {
                try (var paths = Files.walk(temporary)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
        }
        System.out.println("Custom item material verification passed: " + checks + " checks; mocked Bukkit, real JSON and filesystem.");
    }

    private static void appearance(CustomItemsModule module, NamespacedKey marker) throws Exception {
        Method refresh = CustomItemsModule.class.getDeclaredMethod("refreshPackAwareModel", ItemStack.class); refresh.setAccessible(true);
        for (String kind : List.of("pickaxe", "sword", "hoe")) {
        for (Material actual : List.of(Material.valueOf("DIAMOND_" + kind.toUpperCase(Locale.ROOT)),
                Material.valueOf("NETHERITE_" + kind.toUpperCase(Locale.ROOT)))) {
            ItemStack item = mock(ItemStack.class); ItemMeta meta = mock(ItemMeta.class);
            PersistentDataContainer pdc = mock(PersistentDataContainer.class);
            CustomModelDataComponent data = mock(CustomModelDataComponent.class);
            when(item.getType()).thenReturn(actual); when(item.hasItemMeta()).thenReturn(true); when(item.getItemMeta()).thenReturn(meta);
            when(meta.getPersistentDataContainer()).thenReturn(pdc); when(meta.getCustomModelDataComponent()).thenReturn(data);
            when(pdc.get(marker, PersistentDataType.STRING)).thenReturn("amethyst_" + kind);
            refresh.invoke(module, item);
            verify(meta).setItemModel(actual.getKey());
            verify(data).setStrings(List.of("strafesmpcore:custom_item/amethyst_" + kind));
            verify(item, never()).setType(any());
            verify(meta, never()).addEnchant(any(), anyInt(), anyBoolean());
            verify(data, never()).setFloats(any());
            check(true, "Tagged existing gear follows actual material without changing material, enchantments or numeric model data");
        }
        }
        ItemStack plain = mock(ItemStack.class); ItemMeta meta = mock(ItemMeta.class);
        when(plain.getType()).thenReturn(Material.DIAMOND_PICKAXE); when(plain.hasItemMeta()).thenReturn(true); when(plain.getItemMeta()).thenReturn(meta);
        when(meta.getPersistentDataContainer()).thenReturn(mock(PersistentDataContainer.class));
        refresh.invoke(module, plain);
        verify(meta, never()).setItemModel(any()); check(true, "Untagged vanilla gear remains untouched");
    }

    /** Exercise the real startup config updater against an existing customized server file. */
    private static void migrateMendingDefaults() throws Exception {
        Path folder=Files.createTempDirectory("strafe-mending-config-");
        JavaPlugin plugin=mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        when(plugin.getResource("custom_items.yml")).thenAnswer(call->CustomItemsModule.class.getResourceAsStream("/custom_items.yml"));
        YamlConfiguration previous;
        try(var input=CustomItemsModule.class.getResourceAsStream("/custom_items.yml")){
            previous=YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(Objects.requireNonNull(input),java.nio.charset.StandardCharsets.UTF_8));
        }
        for(String kind:List.of("pickaxe","sword","hoe","elytra"))previous.set("items.amethyst_"+kind+".unmendable",null);
        previous.set("items.amethyst_pickaxe.enchants.efficiency",7);
        previous.set("items.amethyst_sword.max-durability",4000);
        previous.set("items.amethyst_hoe.display-name","Custom Farm Tool");
        previous.set("items.amethyst_elytra.enabled",false);
        Path file=folder.resolve("custom_items.yml");String original=previous.saveToString();Files.writeString(file,original);
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin,"custom_items.yml");
        var migrated=YamlConfiguration.loadConfiguration(file.toFile());
        for(String kind:List.of("pickaxe","sword","hoe","elytra"))
            check(migrated.isBoolean("items.amethyst_"+kind+".unmendable")&&!migrated.getBoolean("items.amethyst_"+kind+".unmendable"),"Existing config receives unmendable: false automatically: "+kind);
        check(migrated.getInt("items.amethyst_pickaxe.enchants.efficiency")==7
                &&migrated.getInt("items.amethyst_sword.max-durability")==4000
                &&migrated.getString("items.amethyst_hoe.display-name").equals("Custom Farm Tool")
                &&!migrated.getBoolean("items.amethyst_elytra.enabled"),"Mending config migration preserves customized item settings");
        List<Path> backups;
        try(var paths=Files.walk(folder.resolve("config-backups"))){backups=paths.filter(Files::isRegularFile).toList();}
        check(backups.size()==1&&Files.readString(backups.getFirst()).equals(original),"Automatic migration backs up the exact original config");
        String updated=Files.readString(file);
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin,"custom_items.yml");
        check(Files.readString(file).equals(updated),"Repeated startup leaves the migrated config unchanged");
        migrated.set("items.amethyst_sword.unmendable",true);migrated.save(file.toFile());
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin,"custom_items.yml");
        check(YamlConfiguration.loadConfiguration(file.toFile()).getBoolean("items.amethyst_sword.unmendable"),"A later explicit per-item restriction is preserved on startup");
    }

    public static final class GeneratedFile {
        private java.io.InputStream input;
        final String path;
        GeneratedFile(String path, String json) { this.path = path; input = new java.io.ByteArrayInputStream(json.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
        public String getPath() { return path; }
        public java.io.InputStream getInputStream() { return input; }
        public void setInputStream(java.io.InputStream input) { this.input = input; }
    }

    private static void generatedPack(CustomItemsModule module, JsonObject generated) throws Exception {
        var file = new GeneratedFile("assets/minecraft/items/netherite_sword.json", generated.toString());
        var untouched = new GeneratedFile("assets/minecraft/items/paper.json", "{}");
        Method path = GeneratedFile.class.getMethod("getPath"), read = GeneratedFile.class.getMethod("getInputStream"),
                write = GeneratedFile.class.getMethod("setInputStream", java.io.InputStream.class);
        module.preserveGeneratedItemModels(List.of(file, untouched), path, read, write);
        String result = new String(file.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        var json = JsonParser.parseString(result).getAsJsonObject();
        check(json.getAsJsonObject("model").getAsJsonArray("cases").asList().stream()
                        .anyMatch(e -> e.getAsJsonObject().get("when").getAsString().equals("strafesmpcore:custom_item/amethyst_sword")),
                "Final generated Netherite sword output retains the Amethyst sword mapping");
        check(json.getAsJsonObject("model").get("fallback").equals(generated.get("model"))
                        && !json.get("hand_animation_on_swap").getAsBoolean(),
                "Final output retains Oraxen numeric routing, vanilla fallback and metadata");
        file.setInputStream(new java.io.ByteArrayInputStream(result.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        module.preserveGeneratedItemModels(List.of(file), path, read, write);
        check(result.equals(new String(file.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)),
                "Repeated generation does not accumulate duplicate sword cases");
        check(new String(untouched.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).equals("{}"),
                "Unrelated item definitions are untouched");
    }
    private static void set(Object target, String name, Object value) throws Exception { Field field=CustomItemsModule.class.getDeclaredField(name); field.setAccessible(true); field.set(target,value); }
    private static void check(boolean passed, String description) { checks++; if(!passed) throw new AssertionError(description); }
}
