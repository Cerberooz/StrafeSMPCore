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
    private Location home;
    private ItemStack[] storage = new ItemStack[27];
    private int points;
    private int wins;
    private int losses;
    private boolean friendlyFire;

    public Team(UUID id, String name, String prefix, UUID owner, int points, int wins, int losses, boolean friendlyFire) {
        this.id = id;
        this.name = name;
        this.prefix = prefix;
        this.owner = owner;
        this.points = points;
        this.wins = wins;
        this.losses = losses;
        this.friendlyFire = friendlyFire;
        this.members.put(owner, Role.OWNER);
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
    public Role role(UUID player) { return members.get(player); }
    public boolean hasPermission(UUID player) { Role role = role(player); return role == Role.OWNER || role == Role.MANAGER; }
    public void setName(String name) { this.name = name; }
    public void setPrefix(String prefix) { this.prefix = prefix; }
    public void setOwner(UUID owner) { this.owner = owner; members.replaceAll((uuid, role) -> role == Role.OWNER ? Role.MANAGER : role); members.put(owner, Role.OWNER); }
    public void addMember(UUID player, Role role) { members.put(player, role); }
    public void removeMember(UUID player) { members.remove(player); }
    public void setRole(UUID player, Role role) { if (members.containsKey(player)) members.put(player, role); }
    public void setHome(Location home) { this.home = home == null ? null : home.clone(); }
    public void setWarp(String name, Location location) { warps.put(name.toLowerCase(Locale.ROOT), location.clone()); }
    public void removeWarp(String name) { warps.remove(name.toLowerCase(Locale.ROOT)); }
    public void setStorage(ItemStack[] contents) { storage = Arrays.copyOf(contents, 27); }
    public void setPoints(int points) { this.points = points; }
    public void record(boolean won) { if (won) wins++; else losses++; }
    public void setRecord(int wins, int losses) { this.wins = wins; this.losses = losses; }
    public void setFriendlyFire(boolean friendlyFire) { this.friendlyFire = friendlyFire; }
}
