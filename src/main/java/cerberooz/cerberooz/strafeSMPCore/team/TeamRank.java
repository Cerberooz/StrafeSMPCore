package cerberooz.cerberooz.strafeSMPCore.team;

import java.util.Locale;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;

public enum TeamRank {
    COPPER(6, 0, 3, 0, "#D99672"),
    IRON(7, 1, 4, 5_000, "#D7E2EA"),
    GOLD(8, 2, 5, 10_000, "#FFD76A"),
    DIAMOND(9, 3, 6, 100_000, "#6FE7FF"),
    NETHERITE(10, 4, 6, 500_000, "#C3AECF");

    private final int members, warps, rows;
    private final double price;
    private final String color;
    TeamRank(int members, int warps, int rows, double price, String color) {
        this.members = members; this.warps = warps; this.rows = rows; this.price = price; this.color = color;
    }
    public String key() { return name().toLowerCase(Locale.ROOT); }
    public String display() { return name().charAt(0) + key().substring(1); }
    public String color() { return color; }
    public Material icon() { return Material.valueOf((this == GOLD ? "GOLDEN" : name()) + "_NAUTILUS_ARMOR"); }
    private String root() { return "teams.ranks." + key() + "."; }
    public int members(ConfigurationSection config) { return Math.max(1, Math.min(1000, config.getInt(root() + "members", members))); }
    public int warps(ConfigurationSection config) { return Math.max(0, Math.min(45, config.getInt(root() + "warps", warps))); }
    public int rows(ConfigurationSection config) { return Math.max(1, Math.min(6, config.getInt(root() + "enderchest-rows", rows))); }
    public double price(ConfigurationSection config) {
        double value = config.getDouble(root() + "cost", price);
        return Double.isFinite(value) && value >= 0 ? value : price;
    }
}
