package cerberooz.cerberooz.strafeSMPCore.claimables;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;

import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** All reward values live in signed item data. No value lookup or item registry is required. */
final class ClaimItems {
    private final NamespacedKey payloadKey, signatureKey;
    private final byte[] key;
    private final JavaPlugin plugin;

    ClaimItems(JavaPlugin plugin) throws Exception {
        this.plugin = plugin;
        payloadKey = new NamespacedKey(plugin, "claimable");
        signatureKey = new NamespacedKey(plugin, "claimable_signature");
        Path file = plugin.getDataFolder().toPath().resolve("claimables-signing.key");
        Files.createDirectories(file.getParent());
        if (!Files.exists(file)) {
            byte[] secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            try {
                Files.write(file, secret, StandardOpenOption.CREATE_NEW);
            } catch (java.nio.file.FileAlreadyExistsException ignored) {
            }
        }
        key = Files.readAllBytes(file);
        if (key.length != 32) throw new IllegalStateException("Invalid claimables signing key");
    }

    boolean tagged(ItemStack item) {
        return item != null && item.getPersistentDataContainer().has(payloadKey);
    }

    ClaimToken read(ItemStack item) {
        if (!tagged(item)) return null;
        var data = item.getPersistentDataContainer();
        String payload = data.get(payloadKey, PersistentDataType.STRING);
        String signature = data.get(signatureKey, PersistentDataType.STRING);
        if (signature == null
                || signature.length() > 64
                || payload == null
                || payload.length() > 160) throw new IllegalArgumentException("Invalid voucher.");
        try {
            if (!MessageDigest.isEqual(sign(payload), Base64.getDecoder().decode(signature)))
                throw new IllegalArgumentException("Invalid voucher.");
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid voucher.");
        }
        return ClaimToken.parse(payload);
    }

    ItemStack create(
            ClaimToken token,
            ClaimSettings.Appearance appearance,
            java.util.Map<String, String> values) {
        ItemStack item = new ItemStack(appearance.material());
        var meta = item.getItemMeta();
        meta.setMaxStackSize(1);
        meta.setEnchantmentGlintOverride(true);
        if (appearance.customModelData() > 0) {
            meta.setItemModel(NamespacedKey.minecraft(appearance.material().getKey().getKey()));
            var modelData = meta.getCustomModelDataComponent();
            modelData.setFloats(List.of((float) appearance.customModelData()));
            meta.setCustomModelDataComponent(modelData);
            if (plugin instanceof StrafeSMPCore core && core.getPackEditor() != null)
                core.getPackEditor().applyItemModel(meta, appearance.material(), appearance.customModelData());
        }
        meta.displayName(text(appearance.name(), values));
        meta.lore(lore(appearance.lore(), values));
        String payload = token.payload();
        meta.getPersistentDataContainer().set(payloadKey, PersistentDataType.STRING, payload);
        meta.getPersistentDataContainer()
                .set(
                        signatureKey,
                        PersistentDataType.STRING,
                        Base64.getEncoder().encodeToString(sign(payload)));
        item.setItemMeta(meta);
        if (token.kind() == ClaimToken.Kind.KIT && meta instanceof BundleMeta) hideBundleTooltip(item);
        return item;
    }

    /** Refresh an already verified claimable while retaining its serial, material and custom lore. */
    boolean refreshAppearance(ItemStack item, ClaimToken token, ClaimSettings settings) {
        var meta = item.getItemMeta();
        boolean nameChanged = false;
        if (token.kind() == ClaimToken.Kind.KIT) {
            String legacy = ClaimSettings.legacyKitName(token.id());
            ClaimSettings.Kit kit = settings.kits().get(token.id());
            if (legacy != null && kit != null && text(legacy, Map.of()).equals(meta.displayName())) {
                meta.displayName(text(kit.appearance().name(), Map.of()));
                nameChanged = true;
            }
        }
        boolean glintMissing = !meta.hasEnchantmentGlintOverride() || !Boolean.TRUE.equals(meta.getEnchantmentGlintOverride());
        boolean stockLore = lore(ClaimLore.legacy(token.kind()), Map.of()).equals(meta.lore());
        boolean modelChanged = meta.hasItemModel() && !"minecraft".equals(meta.getItemModel().getNamespace());
        if (modelChanged) meta.setItemModel(NamespacedKey.minecraft(item.getType().getKey().getKey()));
        if (glintMissing) meta.setEnchantmentGlintOverride(true);
        if (stockLore) {
            Map<String, String> values = switch (token.kind()) {
                case CASH -> Map.of("amount", ClaimToken.money(token.value()));
                case RANK -> Map.of("duration", ClaimToken.duration(token.value()));
                case KIT -> Map.of();
            };
            meta.lore(lore(ClaimLore.current(token.kind()), values));
        }
        if (glintMissing || stockLore || modelChanged || nameChanged) item.setItemMeta(meta);
        boolean tooltipChanged = token.kind() == ClaimToken.Kind.KIT && meta instanceof BundleMeta bundle
            && !bundle.hasItems() && hideBundleTooltip(item);
        return glintMissing || stockLore || modelChanged || tooltipChanged || nameChanged;
    }

    private static boolean hideBundleTooltip(ItemStack item) {
        TooltipDisplay existing = item.getData(DataComponentTypes.TOOLTIP_DISPLAY);
        if (existing != null && existing.hiddenComponents().contains(DataComponentTypes.BUNDLE_CONTENTS)) return false;
        var tooltip = TooltipDisplay.tooltipDisplay();
        if (existing != null) {
            tooltip.hideTooltip(existing.hideTooltip()).hiddenComponents(existing.hiddenComponents());
        }
        item.setData(DataComponentTypes.TOOLTIP_DISPLAY, tooltip.addHiddenComponents(DataComponentTypes.BUNDLE_CONTENTS));
        return true;
    }

    private static List<Component> lore(List<String> lines, Map<String, String> values) {
        return lines.stream().map(line -> text(line, values)).toList();
    }

    private byte[] sign(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Component text(String value, java.util.Map<String, String> replacements) {
        for (var entry : replacements.entrySet())
            value = value.replace("{" + entry.getKey() + "}", entry.getValue());
        return MiniMessage.miniMessage()
                .deserialize(value)
                .decoration(TextDecoration.ITALIC, false);
    }
}
