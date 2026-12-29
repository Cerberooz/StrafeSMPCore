package cerberooz.cerberooz.strafeSMPCore.team;

import java.util.Base64;
import org.bukkit.DyeColor;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BannerMeta;

public final class TeamBanners {
    private TeamBanners() {}
    public static ItemStack plain(DyeColor color) { return new ItemStack(Material.valueOf(color.name() + "_BANNER")); }
    public static String encode(ItemStack banner) {
        if (!(banner.getItemMeta() instanceof BannerMeta meta) || meta.numberOfPatterns() > 16)
            throw new IllegalArgumentException("Invalid team banner");
        ItemStack clean = banner.clone(); clean.setAmount(1);
        var cleanMeta = clean.getItemMeta();
        cleanMeta.displayName(null); cleanMeta.lore(null);
        clean.setItemMeta(cleanMeta);
        return Base64.getEncoder().encodeToString(clean.serializeAsBytes());
    }
    public static ItemStack decode(String value) {
        if (value == null || value.isBlank()) return plain(DyeColor.WHITE);
        if (value.length() > 65536) throw new IllegalArgumentException("Team banner is too large");
        ItemStack banner = ItemStack.deserializeBytes(Base64.getDecoder().decode(value));
        if (!(banner.getItemMeta() instanceof BannerMeta meta) || meta.numberOfPatterns() > 16)
            throw new IllegalArgumentException("Invalid stored team banner");
        banner.setAmount(1);
        return banner;
    }
}
