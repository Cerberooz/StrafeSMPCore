package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordsConfig;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Owns public chat controls and custom death messages. Chat callbacks never perform storage I/O. */
public final class ChatFunctionsModule implements Listener, TabExecutor, AutoCloseable {
    private final JavaPlugin plugin;
    private final Database database;
    private final Messages messages;
    private final DeathMessageModule deathMessages;
    private final Map<UUID, Preference> preferences = new ConcurrentHashMap<>();
    private final AtomicBoolean muted = new AtomicBoolean();
    private volatile boolean enabled;
    private volatile boolean closed;
    private static final Component CLEAR_LINE = Component.text(" ");
    private int clearLines;
    private long lastGlobalClear;
    private AutoCloseable discordHook;

    private static final class Preference {
        // Unknown preferences hide chat until the asynchronous read completes.
        volatile boolean ready;
        volatile boolean disabled = true;
        final AtomicLong lastNotice = new AtomicLong();
        boolean saving; // Only accessed on the server thread.
        long lastClear;
    }

    public ChatFunctionsModule(JavaPlugin plugin, Database database, Messages messages,
                               BlacklistWordsConfig blacklist) throws Exception {
        this.plugin = plugin;
        this.database = database;
        this.messages = messages;
        deathMessages = new DeathMessageModule(plugin, blacklist);
        reload();
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getPluginManager().registerEvents(deathMessages, plugin);
        for (String name : List.of("mutechat", "clearchat", "chat")) {
            var command = java.util.Objects.requireNonNull(plugin.getCommand(name), name);
            command.setExecutor(this);
            command.setTabCompleter(this);
        }
        Bukkit.getOnlinePlayers().forEach(this::loadPreference);
        attachDiscord();
    }

    public void reload() throws Exception {
        enabled = plugin.getConfig().getBoolean("modules.chat-functions.enabled", true);
        clearLines = Math.max(20, Math.min(200, plugin.getConfig().getInt("modules.chat-functions.clear-lines", 100)));
        if (!enabled) muted.set(false);
        deathMessages.reload();
    }

    public boolean isMuted() { return enabled && !closed && muted.get(); }

    public boolean hidesChat(Player player) {
        if (!enabled || closed) return false;
        Preference preference = preferences.get(player.getUniqueId());
        return preference == null || !preference.ready || preference.disabled;
    }

    public boolean blocksSender(Player player) {
        return hidesChat(player) || (isMuted() && !isAdmin(player));
    }
    public boolean isPrivateTeamChat(Player player, org.bukkit.event.Event event) {
        var chat = plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core ? core.getTeamChat() : null;
        return chat != null && chat.privateChat(player, event);
    }

    private static boolean isAdmin(CommandSender sender) {
        return sender.isOp() || sender.hasPermission("strafesmpcore.admin");
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) { loadPreference(event.getPlayer()); }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) { preferences.remove(event.getPlayer().getUniqueId()); }

    private void loadPreference(Player player) {
        UUID id = player.getUniqueId();
        Preference preference = new Preference();
        preferences.put(id, preference);
        database.submit(connection -> {
            try (PreparedStatement query = connection.prepareStatement("SELECT chat_disabled FROM player_chat_settings WHERE player_uuid=?")) {
                query.setString(1, id.toString());
                try (ResultSet rows = query.executeQuery()) { return rows.next() && rows.getBoolean(1); }
            }
        }).whenComplete((disabled, error) -> onMain(() -> {
            if (preferences.get(id) != preference) return;
            if (error != null) {
                plugin.getLogger().warning("Could not load chat preference for " + id + "; public chat remains hidden until /chat on or /chat off succeeds.");
                messages.send(player, "chat-functions.preference-failed");
                return;
            }
            preference.disabled = disabled;
            preference.ready = true;
        }));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLegacyChat(AsyncPlayerChatEvent event) {
        if (blocksSender(event.getPlayer())) {
            event.setCancelled(true);
            notifyBlocked(event.getPlayer());
        } else if (enabled && !closed) {
            event.getRecipients().removeIf(this::hidesChat);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPaperChatEarly(AsyncChatEvent event) { filterChat(event); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPaperChatFinal(AsyncChatEvent event) { filterChat(event); }

    private void filterChat(AsyncChatEvent event) {
        if (blocksSender(event.getPlayer())) {
            event.setCancelled(true);
            notifyBlocked(event.getPlayer());
        } else if (enabled && !closed) {
            event.viewers().removeIf(viewer -> viewer instanceof Player player && hidesChat(player));
        }
    }

    private void notifyBlocked(Player player) {
        Preference preference = preferences.get(player.getUniqueId());
        if (preference == null) return;
        long now = System.nanoTime();
        long previous = preference.lastNotice.get();
        if (previous != 0 && now - previous < 1_000_000_000L) return;
        if (!preference.lastNotice.compareAndSet(previous, now)) return;
        onMain(() -> {
            if (preferences.get(player.getUniqueId()) != preference || !player.isOnline()) return;
            messages.send(player, !preference.ready ? "chat-functions.preference-loading"
                : preference.disabled ? "chat-functions.personal-blocked" : "chat-functions.muted-blocked");
        });
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        boolean personal = command.getName().equalsIgnoreCase("chat");
        if (personal ? !sender.hasPermission("plugin.chat.personal") : !isAdmin(sender)) {
            messages.send(sender, "no-permission");
            return true;
        }
        if (!enabled) { messages.send(sender, "module-disabled"); return true; }
        switch (command.getName().toLowerCase(Locale.ROOT)) {
            case "mutechat" -> {
                String action = args.length == 0 ? "toggle" : args[0].toLowerCase(Locale.ROOT);
                if (args.length > 1 || !List.of("toggle", "on", "off").contains(action)) {
                    messages.send(sender, "chat-functions.mute-usage");
                    return true;
                }
                boolean next = action.equals("toggle") ? !muted.get() : action.equals("on");
                boolean previous = muted.getAndSet(next);
                String key = next ? "chat-functions.muted" : "chat-functions.unmuted";
                if (previous != next) {
                    Bukkit.getOnlinePlayers().forEach(player -> messages.send(player, key));
                    if (sender instanceof Player) messages.send(Bukkit.getConsoleSender(), key);
                }
                if (!(sender instanceof Player) || previous == next) messages.send(sender, key);
            }
            case "clearchat" -> {
                if (args.length != 0) { messages.send(sender, "chat-functions.clear-usage"); return true; }
                long now = System.nanoTime();
                if (lastGlobalClear != 0 && now - lastGlobalClear < 3_000_000_000L) {
                    messages.send(sender, "chat-functions.clear-cooldown"); return true;
                }
                lastGlobalClear = now;
                Bukkit.getOnlinePlayers().forEach(player -> clearChat(player));
                if (!(sender instanceof Player)) messages.send(sender, "chat-functions.cleared");
            }
            case "chat" -> {
                if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return true; }
                if (args.length != 1 || !List.of("on", "off", "clear").contains(args[0].toLowerCase(Locale.ROOT))) {
                    messages.send(sender, "chat-functions.personal-usage"); return true;
                }
                Preference preference = preferences.get(player.getUniqueId());
                if (preference == null) { messages.send(sender, "chat-functions.preference-loading"); return true; }
                if (args[0].equalsIgnoreCase("clear")) {
                    long now = System.nanoTime();
                    if (preference.lastClear != 0 && now - preference.lastClear < 3_000_000_000L) {
                        messages.send(sender, "chat-functions.clear-cooldown"); return true;
                    }
                    preference.lastClear = now;
                    clearChat(player);
                } else {
                    savePreference(player, preference, args[0].equalsIgnoreCase("off"));
                }
            }
            default -> { return false; }
        }
        return true;
    }

    private void savePreference(Player player, Preference preference, boolean disabled) {
        if (preference.saving) { messages.send(player, "chat-functions.preference-saving"); return; }
        if (preference.ready && preference.disabled == disabled) {
            messages.send(player, disabled ? "chat-functions.personal-off" : "chat-functions.personal-on"); return;
        }
        preference.saving = true;
        UUID id = player.getUniqueId();
        database.submit(connection -> {
            boolean mysql = connection.getMetaData().getDatabaseProductName().equalsIgnoreCase("MySQL");
            String sql = mysql
                ? "INSERT INTO player_chat_settings(player_uuid,chat_disabled) VALUES(?,?) ON DUPLICATE KEY UPDATE chat_disabled=?"
                : "INSERT INTO player_chat_settings(player_uuid,chat_disabled) VALUES(?,?) ON CONFLICT(player_uuid) DO UPDATE SET chat_disabled=?";
            try (PreparedStatement update = connection.prepareStatement(sql)) {
                update.setString(1, id.toString()); update.setBoolean(2, disabled); update.setBoolean(3, disabled);
                update.executeUpdate();
            }
            return null;
        }).whenComplete((ignored, error) -> onMain(() -> {
            if (error != null) plugin.getLogger().warning("Could not save chat preference for " + id + ".");
            if (preferences.get(id) != preference || !player.isOnline()) return;
            preference.saving = false;
            if (error != null) { messages.send(player, "chat-functions.preference-failed"); return; }
            preference.disabled = disabled;
            preference.ready = true;
            messages.send(player, disabled ? "chat-functions.personal-off" : "chat-functions.personal-on");
        }));
    }

    private void clearChat(Player player) {
        // Client history is capped by message count, not by the lines in one message.
        for (int i = 0; i < clearLines; i++) player.sendMessage(CLEAR_LINE);
        messages.send(player, "chat-functions.cleared");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!enabled || args.length != 1) return List.of();
        List<String> options = command.getName().equalsIgnoreCase("chat")
            ? (sender instanceof Player && sender.hasPermission("plugin.chat.personal") ? List.of("off", "on", "clear") : List.of())
            : (command.getName().equalsIgnoreCase("mutechat") && isAdmin(sender) ? List.of("toggle", "on", "off") : List.of());
        String prefix = args[0].toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.startsWith(prefix)).toList();
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals("DiscordSRV")) attachDiscord();
    }

    @EventHandler
    public void onPluginDisable(PluginDisableEvent event) {
        if (event.getPlugin().getName().equals("DiscordSRV")) detachDiscord();
    }

    private void attachDiscord() {
        if (closed || discordHook != null || !Bukkit.getPluginManager().isPluginEnabled("DiscordSRV")) return;
        try {
            discordHook = new DiscordChatBridge(this);
            plugin.getLogger().info("Chat Functions connected to DiscordSRV chat events.");
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Could not connect Chat Functions to DiscordSRV; Discord chat mute/filtering is unavailable. Use DiscordSRV 1.30.1 or newer.", error);
        }
    }

    private void detachDiscord() {
        AutoCloseable hook = discordHook;
        discordHook = null;
        if (hook == null) return;
        try { hook.close(); }
        catch (Exception | LinkageError error) { plugin.getLogger().warning("Could not detach DiscordSRV chat events: " + error.getMessage()); }
    }

    private void onMain(Runnable task) {
        if (closed || !plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) task.run();
        else {
            try { Bukkit.getScheduler().runTask(plugin, () -> { if (!closed) task.run(); }); }
            catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { /* Plugin stopped after the check. */ }
        }
    }

    @Override
    public void close() {
        closed = true;
        detachDiscord();
        preferences.clear();
    }
}
