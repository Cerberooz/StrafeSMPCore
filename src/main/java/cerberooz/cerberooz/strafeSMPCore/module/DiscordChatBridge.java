package cerberooz.cerberooz.strafeSMPCore.module;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.api.ListenerPriority;
import github.scarsz.discordsrv.api.Subscribe;
import github.scarsz.discordsrv.api.events.DiscordGuildMessagePreBroadcastEvent;
import github.scarsz.discordsrv.api.events.DiscordGuildMessagePreProcessEvent;
import github.scarsz.discordsrv.api.events.GameChatMessagePreProcessEvent;
import org.bukkit.entity.Player;

/** Loaded only when the optional DiscordSRV plugin is enabled. */
public final class DiscordChatBridge implements AutoCloseable {
    private final ChatFunctionsModule chat;

    public DiscordChatBridge(ChatFunctionsModule chat) {
        this.chat = chat;
        DiscordSRV.api.subscribe(this);
    }

    @Subscribe(priority = ListenerPriority.HIGHEST)
    public void onDiscordChat(DiscordGuildMessagePreProcessEvent event) {
        if (chat.isMuted()) event.setCancelled(true);
    }

    @Subscribe(priority = ListenerPriority.HIGHEST)
    public void onDiscordBroadcast(DiscordGuildMessagePreBroadcastEvent event) {
        // Also covers a mute toggled while DiscordSRV was formatting the message.
        event.getRecipients().removeIf(recipient -> recipient instanceof Player player
            && (chat.isMuted() || chat.hidesChat(player)));
    }

    @Subscribe(priority = ListenerPriority.HIGHEST)
    public void onMinecraftToDiscord(GameChatMessagePreProcessEvent event) {
        // Paper creates a second, cancelled event after legacy chat. Honour that cancellation
        // even if the sender switched channels before DiscordSRV processed the second event.
        if (event.getTriggeringBukkitEvent() instanceof org.bukkit.event.Cancellable source && source.isCancelled()
                || chat.isPrivateTeamChat(event.getPlayer(), event.getTriggeringBukkitEvent()) || chat.blocksSender(event.getPlayer()))
            event.setCancelled(true);
    }

    @Override
    public void close() { DiscordSRV.api.unsubscribe(this); }
}
