package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** Optional Oraxen pack delivery with a per-player reconnect preference. */
public final class ResourcePackMenu implements TabExecutor, Listener {
    private static final int DIALOG_PROTOCOL = 771; // Java 1.21.6
    private static final int STACK_PROTOCOL = 765; // Java 1.20.3
    private static final long OFFER_WINDOW = TimeUnit.MINUTES.toNanos(1);
    private static final long OFFER_TIMEOUT_TICKS = 3 * 60 * 20L;
    private static final long RETRY_DELAY = TimeUnit.SECONDS.toNanos(2);
    private static final List<String> OPTIONS = List.of("on", "off", "download", "status", "preferences", "remember");
    private static final List<String> TOGGLES = List.of("on", "off");
    private static final Component BRAND = Component.text("Strafe", NamedTextColor.WHITE)
            .append(Component.text("MC", NamedTextColor.AQUA)).decorate(TextDecoration.BOLD);
    private static final Component PREFIX = BRAND.append(Component.text(" » ", NamedTextColor.DARK_GRAY)
            .decoration(TextDecoration.BOLD, false));
    private static final Component PROMPT = PREFIX.append(Component.text("Apply the optional resource pack?", NamedTextColor.WHITE)
            .decoration(TextDecoration.BOLD, false));
    private static final String REMEMBER_TOOLTIP = "If the pack is applied, it will be applied automatically when you rejoin.";
    private static final String DOWNLOAD_TOOLTIP = "Sends a link to download the pack file.";
    private static final Component CHAT_PACK_ACTIONS = Component.empty()
            .append(link("Apply Pack", NamedTextColor.GREEN, ClickEvent.runCommand("/pack on"))
                    .hoverEvent(Component.text("Download and apply in Minecraft")))
            .append(Component.text("    "))
            .append(link("Remove Pack", NamedTextColor.RED, ClickEvent.runCommand("/pack off"))
                    .hoverEvent(Component.text("Unload the StrafeMC pack")));
    private static final ActionButton APPLY = button("Apply Pack", NamedTextColor.GREEN, "Download and apply in Minecraft", "on", 130);
    private static final ActionButton REMOVE = button("Remove Pack", NamedTextColor.RED, "Unload the StrafeMC pack", "off", 130);
    private static final ActionButton CLOSE = ActionButton.create(Component.text("Close", NamedTextColor.WHITE), null, 130, null);
    private static final ActionButton DOWNLOAD = button("Download Zip", NamedTextColor.AQUA, DOWNLOAD_TOOLTIP, "download", 130);

    private final JavaPlugin plugin;
    private final CommandPortals portals;
    private final OraxenHostedPack oraxen;
    private final Database database;
    private final Map<UUID, Session> sessions = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean closed;
    private boolean reportedBlissError;

    public ResourcePackMenu(JavaPlugin plugin, CommandPortals portals, Database database) {
        this.plugin = plugin;
        this.portals = portals;
        this.database = database;
        this.oraxen = new OraxenHostedPack(plugin);
    }

    /** Safe for asynchronous placeholders; only a confirmed Strafe pack load enables GUI glyphs. */
    public boolean isLoaded(UUID playerId) {
        Session session = sessions.get(playerId);
        return !closed && session != null && session.status == Status.LOADED;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Players only.");
            return true;
        }
        if (args.length > 2) return false;
        String action = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        if (!action.isEmpty() && !OPTIONS.contains(action)) return false;
        Boolean remember = args.length == 2 ? toggle(args[1]) : null;
        if (args.length == 2 && (remember == null || action.equals("status") || action.equals("preferences"))) return false;
        if (action.equals("remember") && remember == null) return false;
        if (action.equals("status")) {
            tell(player, status(sessions.get(player.getUniqueId())));
            return true;
        }
        Session session = session(player);
        if ((action.isEmpty() || action.equals("preferences") || remember != null) && session.preference == null) {
            tell(player, "Loading your pack preference…", NamedTextColor.YELLOW);
            return true;
        }
        switch (action) {
            case "", "preferences" -> show(player, session);
            case "on" -> {
                choose(player, session, true, remember);
                apply(player, session);
            }
            case "off" -> {
                choose(player, session, false, remember);
                if (session.pack == null) tell(player, Status.OFF);
                else {
                    remove(player, session, Status.OFF);
                    tell(player, "Pack removed.", NamedTextColor.WHITE);
                }
            }
            case "download" -> {
                if (remember != null) remember(player, session, remember);
                download(player);
            }
            case "remember" -> {
                remember(player, session, remember);
                show(player, session);
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return matching(OPTIONS, args[0]);
        if (args.length == 2 && args[0].equalsIgnoreCase("remember")) return matching(TOGGLES, args[1]);
        return List.of();
    }

    private void show(Player player, Session session) {
        Status status = session.status;
        boolean remembers = session.preference != Preference.SESSION_ONLY;
        Integer protocol = oraxen.protocol(player);
        if (protocol != null && protocol < DIALOG_PROTOCOL) {
            tell(player, status);
            player.sendMessage(Component.empty().append(CHAT_PACK_ACTIONS).append(Component.newline())
                    .append(link(remembers ? "Forget pack choice" : "Remember pack choice",
                            NamedTextColor.WHITE, rememberClick(remembers))
                            .hoverEvent(Component.text(REMEMBER_TOOLTIP)))
                    .append(Component.newline())
                    .append(link("Download Zip", NamedTextColor.AQUA, ClickEvent.runCommand("/pack download"))
                            .hoverEvent(Component.text(DOWNLOAD_TOOLTIP))));
            return;
        }
        Component title = BRAND.append(Component.text(" Resource Pack", NamedTextColor.WHITE)
                .decoration(TextDecoration.BOLD, false));
        Component remember = Component.text((remembers ? "[✓]" : "[ ]") + " Remember my pack choice on relog", NamedTextColor.AQUA)
                .clickEvent(rememberClick(remembers)).hoverEvent(Component.text(REMEMBER_TOOLTIP));
        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(title).body(List.of(
                        DialogBody.plainMessage(Component.text("Pack Status", NamedTextColor.AQUA).decorate(TextDecoration.BOLD)
                                .append(Component.newline()).append(status.text().decoration(TextDecoration.BOLD, false)), 300),
                        DialogBody.plainMessage(Component.text("Optional textures and models for StrafeMC", NamedTextColor.WHITE)
                                .append(Component.newline()).append(Component.text("Use pack for best experience", NamedTextColor.GRAY)), 300),
                        DialogBody.plainMessage(remember, 300)))
                        .build())
                .type(DialogType.multiAction(List.of(APPLY, REMOVE, DOWNLOAD), CLOSE, 2)));
        player.showDialog(dialog);
    }

    private static ClickEvent rememberClick(boolean remembers) {
        return ClickEvent.runCommand(remembers ? "/pack remember off" : "/pack remember on");
    }

    private Session session(Player player) {
        UUID id = player.getUniqueId();
        Session existing = sessions.get(id);
        if (existing != null) return existing;

        Session session = new Session();
        sessions.put(id, session);
        database.submit(connection -> {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT pack_enabled FROM player_pack_preferences WHERE player_uuid=?")) {
                query.setString(1, id.toString());
                try (ResultSet result = query.executeQuery()) {
                    return result.next() ? Preference.remember(result.getBoolean(1)) : Preference.SESSION_ONLY;
                }
            }
        }).whenComplete((saved, error) -> onMain(() -> {
            if (sessions.get(id) != session) return;
            session.preference = error == null ? saved : Preference.SESSION_ONLY;
            session.preferenceReadFailed = error != null;
            if (session.choice != null) {
                if (session.preference != Preference.SESSION_ONLY) {
                    setPreference(player, session, Preference.remember(session.choice));
                }
            } else if (session.preference == Preference.REMEMBER_OFF && session.pack != null) {
                remove(player, session, Status.OFF);
            } else if (session.preference == Preference.REMEMBER_ON) {
                apply(player, session);
            }
        }));
        return session;
    }

    private void choose(Player player, Session session, boolean enabled, Boolean remember) {
        session.choice = enabled;
        if (session.preference == null) return;
        if (remember != null) {
            remember(player, session, remember);
        } else if (session.preference != Preference.SESSION_ONLY) {
            setPreference(player, session, Preference.remember(enabled));
        }
    }

    private void remember(Player player, Session session, boolean remember) {
        boolean enabled = session.choice == null ? session.preference == Preference.REMEMBER_ON : session.choice;
        setPreference(player, session, remember ? Preference.remember(enabled) : Preference.SESSION_ONLY);
    }

    private void setPreference(Player player, Session session, Preference preference) {
        if (session.preference == preference && !session.preferenceDirty && !session.preferenceReadFailed) return;
        session.preference = preference;
        session.preferenceDirty = true;
        session.preferenceReadFailed = false;
        // Coalesce rapid changes. Quit and shutdown submit the latest value immediately.
        if (session.preferenceSave == null) {
            session.preferenceSave = Bukkit.getScheduler().runTaskLater(plugin, () -> flushPreference(player, session), 10L);
        }
    }

    private void flushPreference(Player player, Session session) {
        if (session.preferenceSave != null) {
            session.preferenceSave.cancel();
            session.preferenceSave = null;
        }
        if (!session.preferenceDirty) return;
        session.preferenceDirty = false;
        Preference preference = session.preference;
        long write = ++session.preferenceWrite;
        UUID id = player.getUniqueId();
        boolean mysql = database.isMysql();
        database.submit(connection -> {
            String sql = switch (preference) {
                case SESSION_ONLY -> "DELETE FROM player_pack_preferences WHERE player_uuid=?";
                case REMEMBER_OFF, REMEMBER_ON -> mysql
                        ? "INSERT INTO player_pack_preferences (player_uuid,pack_enabled) VALUES (?,?) ON DUPLICATE KEY UPDATE pack_enabled=?"
                        : "INSERT INTO player_pack_preferences (player_uuid,pack_enabled) VALUES (?,?) ON CONFLICT(player_uuid) DO UPDATE SET pack_enabled=?";
            };
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, id.toString());
                if (preference != Preference.SESSION_ONLY) {
                    boolean enabled = preference == Preference.REMEMBER_ON;
                    statement.setBoolean(2, enabled);
                    statement.setBoolean(3, enabled);
                }
                statement.executeUpdate();
            }
            return null;
        }).whenComplete((unused, error) -> {
            if (error == null) return;
            onMain(() -> {
                if (sessions.get(id) != session || session.preferenceWrite != write || session.preferenceDirty) return;
                session.preferenceDirty = true;
                tell(player, "Could not save your pack preference. Try again.", NamedTextColor.RED);
            });
        });
    }

    private void onMain(Runnable task) {
        if (closed || !plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) task.run();
        else {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> { if (!closed) task.run(); });
            } catch (IllegalPluginAccessException ignored) {
                // The plugin stopped before the callback could be scheduled.
            }
        }
    }

    private static Boolean toggle(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "on" -> true;
            case "off" -> false;
            default -> null;
        };
    }

    private static List<String> matching(List<String> options, String input) {
        String prefix = input.toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.startsWith(prefix)).toList();
    }

    private void apply(Player player, Session session) {
        if (session.status.pending) {
            tell(player, session.status);
            return;
        }
        Integer protocol = oraxen.protocol(player);
        if ((protocol != null && protocol < STACK_PROTOCOL) || !oraxen.canSend(player)) {
            tell(player, "This pack is unavailable for your client.", NamedTextColor.RED);
            return;
        }
        ResourcePackInfo pack = oraxen.resolve(protocol);
        if (pack == null) {
            tell(player, Status.UNAVAILABLE);
            return;
        }
        if (session.status == Status.LOADED && session.pack.id().equals(pack.id())
                && session.pack.hash().equals(pack.hash())) {
            tell(player, Status.LOADED);
            return;
        }
        long now = System.nanoTime();
        while (!session.offers.isEmpty() && now - session.offers.getFirst() >= OFFER_WINDOW) session.offers.removeFirst();
        if (session.offers.size() >= 3) {
            long remaining = OFFER_WINDOW - (now - session.offers.getFirst());
            tell(player, "Try again in " + TimeUnit.NANOSECONDS.toSeconds(remaining + TimeUnit.SECONDS.toNanos(1) - 1) + "s.", NamedTextColor.YELLOW);
            return;
        }
        if ((session.removed.contains(pack.id()) && now - session.removedAt < RETRY_DELAY)
                || (!session.offers.isEmpty() && now - session.offers.getLast() < RETRY_DELAY)) {
            tell(player, "Wait a moment before applying again.", NamedTextColor.YELLOW);
            return;
        }
        if (session.pack != null) remove(player, session, Status.OFF);
        session.removed.remove(pack.id());
        session.pack = pack;
        session.status = Status.OFFERED;
        session.offers.addLast(now);
        watchOffer(player, session, pack);
        try {
            player.sendResourcePacks(ResourcePackRequest.resourcePackRequest().packs(pack)
                    .prompt(oraxen.prompt(PROMPT)).required(false).replace(false).build());
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not send the StrafeMC resource pack.", exception);
            finish(player, session, Status.FAILED);
            return;
        }
        tell(player, session.status);
    }

    private void watchOffer(Player player, Session session, ResourcePackInfo pack) {
        cancelTimeout(session);
        long request = ++session.request;
        session.timeout = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (sessions.get(player.getUniqueId()) != session || session.request != request
                    || session.pack != pack || !session.status.pending) return;
            session.timeout = null;
            logFailure(player, pack, "TIMED_OUT while " + session.status.name());
            remove(player, session, Status.TIMED_OUT);
            tell(player, Status.TIMED_OUT);
        }, OFFER_TIMEOUT_TICKS);
    }

    private void download(Player player) {
        ResourcePackInfo pack = oraxen.resolve(oraxen.protocol(player));
        if (pack == null) {
            tell(player, Status.UNAVAILABLE);
            return;
        }
        player.sendMessage(PREFIX.append(link("Download StrafeMC Pack", NamedTextColor.AQUA, ClickEvent.openUrl(pack.uri().toString()))
                .hoverEvent(Component.text("Open the pack ZIP in your browser."))));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        Player player = event.getPlayer();
        Session session = sessions.get(player.getUniqueId());
        if (session == null) return;
        UUID id = event.getID();
        if (session.pack == null || !session.pack.id().equals(id)) {
            if (event.getStatus() == PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED && session.removed.contains(id)) {
                player.removeResourcePack(id);
                updateVisibility(player, id, false);
                return;
            }
            // Oraxen may send automatically after login or a rebuild. Track its actual
            // pack instead of resending the same UUID and waiting for a second load.
            switch (event.getStatus()) {
                case ACCEPTED, DOWNLOADED, SUCCESSFULLY_LOADED -> { }
                default -> { return; }
            }
            ResourcePackInfo pack = oraxen.resolve(oraxen.protocol(player));
            if (pack == null || !pack.id().equals(id) || session.removed.contains(id)) return;
            if (session.pack != null) remove(player, session, Status.OFF);
            session.pack = pack;
            if (Boolean.FALSE.equals(session.choice) || session.choice == null && session.preference == Preference.REMEMBER_OFF) {
                remove(player, session, Status.OFF);
                return;
            }
            session.status = Status.OFFERED;
            watchOffer(player, session, pack);
        }
        Status before = session.status;
        switch (event.getStatus()) {
            case ACCEPTED -> {
                if (before == Status.OFFERED) session.status = Status.DOWNLOADING;
            }
            case DOWNLOADED -> {
                if (before.pending) session.status = Status.APPLYING;
            }
            case SUCCESSFULLY_LOADED -> {
                // A successful client result is authoritative, including cached packs
                // and packs sent by Oraxen before this menu observed an acceptance.
                cancelTimeout(session);
                session.status = Status.LOADED;
                updateVisibility(player, id, true);
                if (before != Status.LOADED) tell(player, session.status);
            }
            case DECLINED -> finish(player, session, Status.DECLINED);
            case FAILED_DOWNLOAD -> clientFailure(player, session, Status.DOWNLOAD_FAILED, event.getStatus());
            case FAILED_RELOAD -> clientFailure(player, session, Status.RELOAD_FAILED, event.getStatus());
            case INVALID_URL -> clientFailure(player, session, Status.INVALID_URL, event.getStatus());
            case DISCARDED -> {
                if (before != Status.OFFERED) finish(player, session, Status.OFF);
            }
        }
    }

    private void clientFailure(Player player, Session session, Status status, PlayerResourcePackStatusEvent.Status reported) {
        logFailure(player, session.pack, reported.name());
        finish(player, session, status);
    }

    private void logFailure(Player player, ResourcePackInfo pack, String reason) {
        plugin.getLogger().warning("Resource pack request failed (player=" + player.getUniqueId()
                + ", pack=" + pack.id() + ", host=" + pack.uri().getHost() + ", reason=" + reason + ").");
    }

    private void finish(Player player, Session session, Status status) {
        forget(player, session, status);
        tell(player, status);
    }

    private void remove(Player player, Session session, Status status) {
        UUID id = session.pack.id();
        forget(player, session, status);
        player.removeResourcePack(id);
    }

    private void forget(Player player, Session session, Status status) {
        cancelTimeout(session);
        UUID id = session.pack.id();
        session.pack = null;
        session.status = status;
        session.removed.add(id);
        session.removedAt = System.nanoTime();
        while (session.removed.size() > 8) session.removed.removeFirst();
        updateVisibility(player, id, false);
    }

    private static void cancelTimeout(Session session) {
        if (session.timeout == null) return;
        session.timeout.cancel();
        session.timeout = null;
    }

    private void updateVisibility(Player player, UUID id, boolean loaded) {
        if (!loaded) portals.forgetPack(player, id);
        Plugin bliss = Bukkit.getPluginManager().getPlugin("BlissUltimate");
        if (bliss == null || !bliss.isEnabled()) return;
        try {
            bliss.getClass().getMethod("setOraxenPackLoaded", Player.class, UUID.class, boolean.class)
                    .invoke(bliss, player, id, loaded);
        } catch (ReflectiveOperationException | LinkageError exception) {
            if (!reportedBlissError) {
                plugin.getLogger().warning("Bliss pack visibility integration is unavailable. Install the updated BlissUltimate JAR.");
                reportedBlissError = true;
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        session(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Session session = sessions.remove(event.getPlayer().getUniqueId());
        if (session != null) {
            cancelTimeout(session);
            flushPreference(event.getPlayer(), session);
        }
    }

    public void close() {
        closed = true;
        for (Player player : Bukkit.getOnlinePlayers()) {
            Session session = sessions.get(player.getUniqueId());
            if (session == null) continue;
            flushPreference(player, session);
            if (session.pack != null) remove(player, session, Status.OFF);
        }
        sessions.clear();
    }

    private static ActionButton button(String label, NamedTextColor color, String tooltip, String action, int width) {
        return ActionButton.create(Component.text(label, color), Component.text(tooltip), width,
                DialogAction.staticAction(ClickEvent.runCommand("/pack " + action)));
    }

    private static Component link(String label, NamedTextColor color, ClickEvent click) {
        return Component.text("[" + label + "]", color).decoration(TextDecoration.BOLD, false).clickEvent(click);
    }

    private static Status status(Session session) {
        return session == null ? Status.OFF : session.status;
    }

    private static void tell(Player player, Status status) {
        player.sendMessage(PREFIX.append(status.text()));
    }

    private static void tell(Player player, String text, NamedTextColor color) {
        player.sendMessage(PREFIX.append(Component.text(text, color).decoration(TextDecoration.BOLD, false)));
    }

    private static final class Session {
        final ArrayDeque<Long> offers = new ArrayDeque<>();
        final LinkedHashSet<UUID> removed = new LinkedHashSet<>();
        ResourcePackInfo pack;
        volatile Status status = Status.OFF;
        BukkitTask timeout;
        long request;
        long removedAt;
        Preference preference;
        Boolean choice;
        boolean preferenceReadFailed;
        boolean preferenceDirty;
        BukkitTask preferenceSave;
        long preferenceWrite;
    }

    private enum Preference {
        SESSION_ONLY, REMEMBER_OFF, REMEMBER_ON;

        static Preference remember(boolean enabled) {
            return enabled ? REMEMBER_ON : REMEMBER_OFF;
        }
    }

    private enum Status {
        OFF("Not Applied.", NamedTextColor.GRAY, false),
        OFFERED("Waiting for Minecraft to accept the pack.", NamedTextColor.YELLOW, true),
        DOWNLOADING("Downloading pack…", NamedTextColor.YELLOW, true),
        APPLYING("Applying pack…", NamedTextColor.YELLOW, true),
        LOADED("Loaded successfully.", NamedTextColor.GREEN, false),
        DECLINED("Pack declined.", NamedTextColor.YELLOW, false),
        FAILED("Pack failed to load.", NamedTextColor.RED, false),
        DOWNLOAD_FAILED("Pack download failed. Check the link with /pack download.", NamedTextColor.RED, false),
        RELOAD_FAILED("Minecraft could not apply the downloaded pack.", NamedTextColor.RED, false),
        INVALID_URL("The pack download URL is invalid.", NamedTextColor.RED, false),
        TIMED_OUT("Pack request timed out.", NamedTextColor.RED, false),
        UNAVAILABLE("Pack is unavailable. Try again shortly.", NamedTextColor.RED, false);

        private final String label;
        private final NamedTextColor color;
        private final boolean pending;

        Status(String label, NamedTextColor color, boolean pending) {
            this.label = label;
            this.color = color;
            this.pending = pending;
        }

        Component text() {
            return Component.text(label, color).decoration(TextDecoration.BOLD, false);
        }
    }
}
