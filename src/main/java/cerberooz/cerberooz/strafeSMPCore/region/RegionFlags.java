package cerberooz.cerberooz.strafeSMPCore.region;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.flags.BooleanFlag;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.flags.FlagContext;
import com.sk89q.worldguard.protection.flags.InvalidFlagFormat;
import com.sk89q.worldguard.protection.flags.StringFlag;
import com.sk89q.worldguard.protection.flags.registry.FlagConflictException;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.minecart.ExplosiveMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Collection;
import java.util.logging.Level;

/** Explicit WorldGuard flags work without RegionPlus opt-in or a terrain snapshot. */
public final class RegionFlags implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final BooleanFlag tnt, water;
    private final Flag<Integer> decay;
    private final StringFlag locationAlias;
    private PlayerBuildDecay decayWorker;
    private RegionQuery query;
    private boolean warned;

    private RegionFlags(JavaPlugin plugin, BooleanFlag tnt, BooleanFlag water, Flag<Integer> decay, StringFlag locationAlias) {
        this.plugin = plugin;
        this.tnt = tnt;
        this.water = water;
        this.decay = decay;
        this.locationAlias = locationAlias;
    }

    /** Called during onLoad, before WorldGuard locks its flag registry. */
    public static RegionFlags register(JavaPlugin plugin) {
        return new RegionFlags(plugin, register("tnt-block-break"), register("water-griefing"), registerDecay(), registerLocationAlias(plugin));
    }

    private static StringFlag registerLocationAlias(JavaPlugin plugin) {
        String name = "strafe-location-allias";
        var registry = WorldGuard.getInstance().getFlagRegistry();
        StringFlag flag = new StringFlag(name);
        try { registry.register(flag); }
        catch (FlagConflictException conflict) {
            if (registry.get(name) instanceof StringFlag existing) return existing;
            plugin.getLogger().log(Level.WARNING, "A non-string WorldGuard flag already uses " + name + "; /team call will show the world name.", conflict);
            return null;
        }
        return flag;
    }

    /** Returns the configured region alias, or null when the region opts out. */
    public String locationAlias(org.bukkit.Location location) {
        if (locationAlias == null || location == null || location.getWorld() == null) return null;
        try {
            if (query == null) query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
            var regions = query.getApplicableRegions(BukkitAdapter.adapt(location));
            if (regions.isVirtual()) return null;
            String value = regions.queryValue(null, locationAlias);
            if (value == null || value.isBlank() || value.equalsIgnoreCase("false")) return null;
            return value.trim();
        } catch (RuntimeException | LinkageError error) {
            warn(error);
            return null;
        }
    }

    private static BooleanFlag register(String name) {
        var registry = WorldGuard.getInstance().getFlagRegistry();
        BooleanFlag flag = new BooleanFlag(name);
        try { registry.register(flag); }
        catch (FlagConflictException conflict) {
            if (registry.get(name) instanceof BooleanFlag existing) return existing;
            throw new IllegalStateException("An incompatible flag already uses " + name, conflict);
        }
        return flag;
    }

    private static Flag<Integer> registerDecay() {
        var registry = WorldGuard.getInstance().getFlagRegistry();
        var flag = new DecayFlag();
        try { registry.register(flag); }
        catch (FlagConflictException conflict) {
            if (registry.get(flag.getName()) instanceof DecayFlag existing) return existing;
            throw new IllegalStateException("An incompatible flag already uses " + flag.getName(), conflict);
        }
        return flag;
    }

    static final class DecayFlag extends Flag<Integer> {
        DecayFlag() { super("player-build-decay"); }
        static int seconds(String input) throws InvalidFlagFormat {
            if (input.equalsIgnoreCase("false")) return 0;
            try {
                int value = Integer.parseInt(input);
                if (value >= 0 && value <= 604800) return value;
            } catch (NumberFormatException ignored) { }
            throw new InvalidFlagFormat("Use false or 0 to 604800 seconds.");
        }
        @Override public Integer parseInput(FlagContext context) throws InvalidFlagFormat { return seconds(context.getUserInput()); }
        @Override public Integer unmarshal(Object value) {
            try { return value == null ? null : seconds(value.toString()); }
            catch (InvalidFlagFormat invalid) { return null; }
        }
        @Override public Object marshal(Integer value) {
            if (value != null && value == 0) return false;
            return value;
        }
    }

    public void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        decayWorker = new PlayerBuildDecay(plugin, this);
    }

    public void forgetPlacement(Block block) { if (decayWorker != null) decayWorker.forget(block); }

    int decaySeconds(Block block) {
        try {
            if (query == null) query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
            var regions = query.getApplicableRegions(BukkitAdapter.adapt(block.getLocation()));
            if (regions.isVirtual()) return 0;
            var values = regions.queryAllValues(null, decay);
            // A disabling value wins equal-priority overlaps; otherwise use the shortest duration.
            return values.stream().filter(java.util.Objects::nonNull).mapToInt(Integer::intValue).min().orElse(0);
        } catch (RuntimeException | LinkageError error) {
            warn(error);
            return 0;
        }
    }

    public Boolean waterGriefing(Block block) { return value(block, water, false, null); }

    boolean tntProtected(Block block) { return Boolean.TRUE.equals(value(block, tnt, true, null)); }

    private Boolean value(Block block, BooleanFlag flag, boolean restrictive, Player player) {
        try {
            if (query == null) query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
            var regions = query.getApplicableRegions(BukkitAdapter.adapt(block.getLocation()));
            if (regions.isVirtual()) return null;
            // WorldGuard resolves priority, inheritance and region groups first.
            // At equal priority, use the restrictive value deterministically.
            return resolve(regions.queryAllValues(player == null ? null : WorldGuardPlugin.inst().wrapPlayer(player), flag), restrictive);
        } catch (RuntimeException | LinkageError error) {
            warn(error);
            return null;
        }
    }

    private void warn(Throwable error) {
        if (warned) return;
        warned = true;
        plugin.getLogger().log(Level.WARNING, "Could not query RegionPlus WorldGuard flags; native WorldGuard restrictions still apply.", error);
    }

    static Boolean resolve(Collection<Boolean> values, boolean restrictive) {
        if (values.contains(restrictive)) return restrictive;
        return values.contains(!restrictive) ? !restrictive : null;
    }

    static boolean isWater(Block block) {
        return block.getType() == Material.WATER
                || block.getBlockData() instanceof Waterlogged data && data.isWaterlogged();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explosion(EntityExplodeEvent event) {
        if (event.getEntity() instanceof TNTPrimed || event.getEntity() instanceof ExplosiveMinecart)
            event.blockList().removeIf(this::tntProtected);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        if (isWater(event.getBlock()) && Boolean.FALSE.equals(waterGriefing(event.getToBlock())))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bucket(PlayerBucketEmptyEvent event) {
        if (event.getBucket() != Material.WATER_BUCKET
                || WorldGuard.getInstance().getPlatform().getSessionManager().hasBypass(
                    WorldGuardPlugin.inst().wrapPlayer(event.getPlayer()), BukkitAdapter.adapt(event.getPlayer().getWorld()))) return;
        if (Boolean.FALSE.equals(value(event.getBlock(), water, false, event.getPlayer()))) event.setCancelled(true);
    }

    @Override public void close() {
        if (decayWorker != null) decayWorker.close();
        HandlerList.unregisterAll(this);
    }
}
