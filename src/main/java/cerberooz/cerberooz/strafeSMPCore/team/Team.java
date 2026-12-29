package cerberooz.cerberooz.strafeSMPCore.team;

import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;

import java.util.*;

public final class Team {
    public enum Role { OWNER, MANAGER, MEMBER }

    private final UUID id;
    private String name;
    private String prefix;
    private UUID owner;
    private final Map<UUID, Role> members = new LinkedHashMap<>();
    private final Map<String, Location> warps = new LinkedHashMap<>();
    private final Map<String, String> warpPasswords = new HashMap<>();
    private Location home;
    private ItemStack[] storage = new ItemStack[9];
    private volatile TeamRank rank = TeamRank.COPPER;
    private ItemStack banner;
    private int points;
    private int wins;
    private int losses;
    private boolean friendlyFire;
    private final boolean temporary;

    public Team(UUID id, String name, String prefix, UUID owner, int points, int wins, int losses, boolean friendlyFire) {
        this(id, name, prefix, owner, points, wins, losses, friendlyFire, false);
    }

    private Team(UUID id, String name, String prefix, UUID owner, int points, int wins, int losses, boolean friendlyFire, boolean temporary) {
        this.id = id;
        this.name = TeamFormatting.withDefaultGold(name);
        this.prefix = TeamFormatting.withDefaultGold(prefix);
        this.owner = owner;
        this.points = points;
        this.wins = wins;
        this.losses = losses;
        this.friendlyFire = friendlyFire;
        this.temporary = temporary;
        this.members.put(owner, Role.OWNER);
    }

    public static Team soloSide(UUID player, String name, int points, int wins, int losses) {
        return new Team(UUID.randomUUID(), name, "DUEL", player, points, wins, losses, false, true);
    }

    public UUID id() { return id; }
    public String name() { return name; }
    public String prefix() { return prefix; }
    public UUID owner() { return owner; }
    public Map<UUID, Role> members() { return Collections.unmodifiableMap(members); }
    public Map<String, Location> warps() { return Collections.unmodifiableMap(warps); }
    public Location home() { return home == null ? null : home.clone(); }
    public ItemStack[] storage() { return Arrays.stream(storage).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new); }
    public int points() { return points; }
    public int wins() { return wins; }
    public int losses() { return losses; }
    public boolean friendlyFire() { return friendlyFire; }
    public boolean temporary() { return temporary; }
    public TeamRank rank() { return rank; }
    public void setRank(TeamRank rank) { this.rank = Objects.requireNonNull(rank); }
    public ItemStack banner() { return banner == null ? TeamBanners.plain(org.bukkit.DyeColor.WHITE) : banner.clone(); }
    public void setBanner(ItemStack banner) { this.banner = banner.clone(); this.banner.setAmount(1); }
    public Role role(UUID player) { return members.get(player); }
    public boolean hasPermission(UUID player) { Role role = role(player); return role == Role.OWNER || role == Role.MANAGER; }
    public void setName(String name) { this.name = TeamFormatting.withDefaultGold(name); }
    public void setPrefix(String prefix) { this.prefix = TeamFormatting.withDefaultGold(prefix); }
    public void setOwner(UUID owner) { this.owner = owner; members.replaceAll((uuid, role) -> role == Role.OWNER ? Role.MANAGER : role); members.put(owner, Role.OWNER); }
    public void addMember(UUID player, Role role) { members.put(player, role); }
    public void removeMember(UUID player) { members.remove(player); }
    public void replaceMembers(Map<UUID, Role> updated) { members.clear(); members.putAll(updated); }
    public void setRole(UUID player, Role role) { if (members.containsKey(player)) members.put(player, role); }
    public void setHome(Location home) { this.home = home == null ? null : home.clone(); }
    public String warpPassword(String name) { return warpPasswords.getOrDefault(name.toLowerCase(Locale.ROOT), ""); }
    public void setWarp(String name, Location location) { setWarp(name, location, ""); }
    public void setWarp(String name, Location location, String passwordHash) {
        String key = name.toLowerCase(Locale.ROOT);
        warps.put(key, location.clone());
        if (passwordHash == null || passwordHash.isEmpty()) warpPasswords.remove(key);
        else warpPasswords.put(key, passwordHash);
    }
    public void removeWarp(String name) { String key = name.toLowerCase(Locale.ROOT); warps.remove(key); warpPasswords.remove(key); }
    public void setStorage(ItemStack[] contents) {
        if (contents.length < 9 || contents.length > 54 || contents.length % 9 != 0)
            throw new IllegalArgumentException("Team chest size must be 1-6 rows");
        storage = Arrays.stream(contents).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }
    public void setPoints(int points) { this.points = points; }
    public void record(boolean won) { if (won) wins++; else losses++; }
    public void setRecord(int wins, int losses) { this.wins = wins; this.losses = losses; }
    public void setFriendlyFire(boolean friendlyFire) { this.friendlyFire = friendlyFire; }
}
