package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordMask;
import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordsConfig;

import io.papermc.paper.event.player.AsyncChatEvent;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Chat callbacks use an immutable rule snapshot and perform no storage or server-thread work. */
public final class ChatFilterModule implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final BlacklistWordsConfig blacklist;
    private volatile BlacklistWordMask mask;

    public ChatFilterModule(JavaPlugin plugin, BlacklistWordsConfig blacklist) {
        this.plugin = plugin;
        this.blacklist = blacklist;
        reload();
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void reload() {
        mask =
                plugin.getConfig().getBoolean("modules.chat-filter.enabled", true)
                        ? new BlacklistWordMask(blacklist.names())
                        : null;
    }

    public String filter(String message) {
        BlacklistWordMask current = mask;
        return current == null ? message : current.mask(message);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void legacyChat(AsyncPlayerChatEvent event) {
        event.setMessage(filter(event.getMessage()));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void paperChat(AsyncChatEvent event) {
        String original = PlainTextComponentSerializer.plainText().serialize(event.message());
        String filtered = filter(original);
        if (!original.equals(filtered)) event.message(Component.text(filtered));
    }

    @Override
    public void close() {
        mask = null;
        HandlerList.unregisterAll(this);
    }
}
