package cerberooz.cerberooz.strafeSMPCore.battle;

import me.neznamy.tab.api.TabAPI;
import me.neznamy.tab.api.TabPlayer;
import me.neznamy.tab.api.event.EventBus;
import me.neznamy.tab.api.event.Subscribe;
import me.neznamy.tab.api.event.player.PlayerLoadEvent;
import me.neznamy.tab.api.event.plugin.TabLoadEvent;
import me.neznamy.tab.api.placeholder.PlaceholderManager;
import me.neznamy.tab.api.placeholder.PlayerPlaceholder;
import me.neznamy.tab.api.tablist.HeaderFooterManager;
import me.neznamy.tab.api.tablist.layout.Layout;
import me.neznamy.tab.api.tablist.layout.LayoutManager;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Loaded only when TAB is present. Its asynchronous readers see immutable cached strings. */
public final class BackendTabBridge implements AutoCloseable {
    private final JavaPlugin plugin;
    private final Runnable requestRefresh;
    private final Map<UUID, Applied> applied = new HashMap<>();
    private final Set<UUID> resetWarnings = new HashSet<>();
    private volatile Map<UUID, MatchTabs.Frame> frames = Map.of();
    private final AtomicBoolean reloaded = new AtomicBoolean();
    private final AtomicBoolean eventRefreshScheduled = new AtomicBoolean();
    private TabAPI api;
    private LayoutManager layouts;
    private HeaderFooterManager headers;
    private LayoutManager observedLayouts;
    private HeaderFooterManager observedHeaders;
    private PlaceholderManager placeholders;
    private EventBus events;
    private Layout layout;
    private final List<PlayerPlaceholder> registered = new ArrayList<>();
    private String unavailableReason = "TAB has not finished loading.";
    private volatile boolean closed;

    BackendTabBridge(JavaPlugin plugin, Runnable requestRefresh) {
        this.plugin = plugin;
        this.requestRefresh = requestRefresh;
    }

    boolean ready() {
        TabAPI current = TabAPI.getInstance();
        LayoutManager nextLayouts = current.getLayoutManager();
        HeaderFooterManager nextHeaders = current.getHeaderFooterManager();
        boolean forceRebind = reloaded.getAndSet(false);
        if (api != current || observedLayouts != nextLayouts || observedHeaders != nextHeaders || forceRebind) {
            if (!unbind()) {
                reloaded.set(true);
                unavailableReason = "Waiting to restore a previous match tab before rebinding TAB.";
                return false;
            }
            api = current;
            observedLayouts = nextLayouts;
            observedHeaders = nextHeaders;
            if (nextLayouts == null || nextHeaders == null) {
                unavailableReason = "Match tab requires layout.enabled: true and header-footer.enabled: true in TAB/config.yml.";
                return false;
            }
            var tab = Bukkit.getPluginManager().getPlugin("TAB");
            if (tab != null && !tabDirection(tab.getDataFolder()).equalsIgnoreCase("COLUMNS")) {
                unavailableReason = "Match tab requires layout.direction: COLUMNS in TAB/config.yml.";
                return false;
            }
            layouts = nextLayouts;
            headers = nextHeaders;
            placeholders = current.getPlaceholderManager();
            for (int i = 0; i < 40; i++) {
                final int slot = i;
                // Manual updates only: periodic TAB polling would include every online server player.
                registered.add(placeholders.registerPlayerPlaceholder(slotName(i), -1, player -> {
                    MatchTabs.Frame frame = frames.get(player.getUniqueId());
                    return frame == null ? " " : frame.slots().get(slot);
                }));
            }
            layout = layouts.createNewLayout("strafesmpcore_match", 40);
            for (int i = 0; i < 40; i++) layout.addFixedSlot(i + 1, slotName(i));
            events = current.getEventBus();
            events.register(this);
            plugin.getLogger().info("Connected match tabs to TAB's backend API.");
        }
        return layout != null;
    }

    String unavailableReason() { return unavailableReason; }
    private static String slotName(int index) { return "%strafematch_slot_" + (index + 1) + "%"; }

    private static String tabDirection(java.io.File folder) {
        var config = new org.bukkit.configuration.file.YamlConfiguration();
        try { config.load(new java.io.File(folder, "config.yml")); }
        catch (Exception error) { throw new IllegalStateException("Cannot read TAB/config.yml", error); }
        return config.getString("layout.direction", "COLUMNS");
    }

    void sync(Map<UUID, MatchTabs.Frame> next) {
        frames = next;
        for (UUID id : new HashSet<>(applied.keySet())) if (!next.containsKey(id)) removeApplied(id);
        for (Map.Entry<UUID, MatchTabs.Frame> entry : next.entrySet()) {
            UUID id = entry.getKey();
            TabPlayer player = api.getPlayer(id);
            if (player == null || !player.isLoaded() || player.isBedrockPlayer()) { removeApplied(id); continue; }
            MatchTabs.Frame frame = entry.getValue();
            Applied previous = applied.get(id);
            if (previous != null && previous.player != player) { removeApplied(id); previous = null; }
            // TAB's reload or reconnect produces a fresh player/feature binding, so apply again.
            if (previous == null || !previous.frame.matchId().equals(frame.matchId())) {
                applied.put(id, new Applied(player, frame)); // Track partial API application for rollback.
                push(player, frame, null);
                layouts.sendLayout(player, layout);
                headers.setHeaderAndFooter(player, frame.header(), frame.footer());
            } else {
                push(player, frame, previous.frame);
                if (!previous.frame.header().equals(frame.header()) || !previous.frame.footer().equals(frame.footer()))
                    headers.setHeaderAndFooter(player, frame.header(), frame.footer());
                applied.put(id, new Applied(player, frame));
            }
        }
    }

    private void push(TabPlayer player, MatchTabs.Frame next, MatchTabs.Frame previous) {
        for (int i = 0; i < 40; i++) if (previous == null || !previous.slots().get(i).equals(next.slots().get(i)))
            registered.get(i).updateValue(player, next.slots().get(i));
    }

    void remove(UUID playerId) {
        if (frames.containsKey(playerId)) {
            Map<UUID, MatchTabs.Frame> remaining = new HashMap<>(frames);
            remaining.remove(playerId);
            frames = Map.copyOf(remaining);
        }
        removeApplied(playerId);
    }

    private void removeApplied(UUID playerId) {
        Applied previous = applied.get(playerId);
        if (previous == null) return;
        boolean restored = true;
        try {
            // TAB reload/disable clears its own temporary values. Never touch a new login's object.
            if (api != null && Bukkit.getPluginManager().isPluginEnabled("TAB")
                && api.getPlayer(playerId) == previous.player && previous.player.isLoaded()) {
                if (layouts != null && api.getLayoutManager() == layouts) {
                    try { layouts.resetLayout(previous.player); }
                    catch (RuntimeException | LinkageError error) { restored = false; }
                }
                if (headers != null && api.getHeaderFooterManager() == headers) {
                    try { headers.setHeaderAndFooter(previous.player, null, null); }
                    catch (RuntimeException | LinkageError error) { restored = false; }
                }
                // Clear per-player TAB caches after detaching our layout, including external references.
                if (placeholders != null && api.getPlaceholderManager() == placeholders)
                    for (PlayerPlaceholder placeholder : registered) {
                        try { placeholder.updateValue(previous.player, " "); }
                        catch (RuntimeException | LinkageError error) { restored = false; }
                    }
            }
        } catch (RuntimeException | LinkageError error) { restored = false; }
        if (restored) { applied.remove(playerId, previous); resetWarnings.remove(playerId); }
        else if (resetWarnings.add(playerId)) plugin.getLogger().warning("TAB could not restore the normal tab for "
            + playerId + "; retrying while the match tab integration remains active.");
    }

    @Subscribe public void onTabLoad(TabLoadEvent event) { reloaded.set(true); requestOnServerThread(); }
    @Subscribe public void onPlayerLoad(PlayerLoadEvent event) { requestOnServerThread(); }

    private void requestOnServerThread() {
        if (closed || !plugin.isEnabled() || !eventRefreshScheduled.compareAndSet(false, true)) return;
        // TAB fires its events from its own executor. Match membership stays on the server thread.
        try { Bukkit.getScheduler().runTask(plugin, () -> {
            eventRefreshScheduled.set(false);
            if (!closed) requestRefresh.run();
        }); }
        catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { eventRefreshScheduled.set(false); }
    }

    private boolean unbind() {
        frames = Map.of();
        for (UUID id : new HashSet<>(applied.keySet())) removeApplied(id);
        if (events != null) {
            try { events.unregister(this); } catch (RuntimeException | LinkageError ignored) {}
            events = null;
        }
        // Keep the manager/player identities and placeholders until resets actually succeed.
        // MatchTabs retries a closing bridge before applying any newer design or match frame.
        if (!applied.isEmpty()) return false;
        if (placeholders != null) for (PlayerPlaceholder placeholder : registered) {
            try { placeholders.unregisterPlaceholder(placeholder); } catch (RuntimeException | LinkageError ignored) {}
        }
        registered.clear();
        applied.clear(); resetWarnings.clear();
        events = null; placeholders = null; layouts = null; headers = null; layout = null;
        return true;
    }

    @Override public void close() { closed = true; unbind(); }
    boolean isClosing() { return closed; }
    boolean hasPendingResets() { return !applied.isEmpty(); }

    /** No callbacks may retain this plugin after shutdown, even if TAB itself rejected a reset. */
    void disposeAtShutdown() {
        close();
        if (!applied.isEmpty()) plugin.getLogger().warning("TAB rejected final match tab cleanup for " + applied.size()
            + " player(s); reload TAB to restore its configured display.");
        applied.clear(); resetWarnings.clear();
        unbind();
    }
    private record Applied(TabPlayer player, MatchTabs.Frame frame) {}
}
