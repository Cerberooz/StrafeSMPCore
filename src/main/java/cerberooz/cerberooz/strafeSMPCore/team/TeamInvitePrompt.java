package cerberooz.cerberooz.strafeSMPCore.team;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.conversations.Conversation;
import org.bukkit.conversations.ConversationContext;
import org.bukkit.conversations.ConversationFactory;
import org.bukkit.conversations.Prompt;
import org.bukkit.conversations.StringPrompt;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Bukkit's modal conversation captures the reply before ordinary chat is dispatched. */
@SuppressWarnings("removal") // Chat input is requested here; dialogs cannot replace this interaction.
public final class TeamInvitePrompt implements Listener {
    static final String PROMPT_TEXT = "§bType a player name in chat, or §ccancel§b.";
    private final JavaPlugin plugin;
    private final Map<UUID, Conversation> active = new ConcurrentHashMap<>();
    private volatile boolean stopped;

    public TeamInvitePrompt(JavaPlugin plugin) {
        this.plugin = plugin;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void open(Player player, Consumer<String> submit, Runnable back) {
        if (stopped || !plugin.isEnabled() || !player.isOnline()) return;
        if (player.isConversing()) {
            player.sendMessage("§cFinish your current chat prompt first."); return;
        }
        AtomicBoolean answered = new AtomicBoolean();
        Conversation conversation = new ConversationFactory(plugin)
            .withModality(true).withLocalEcho(false).withTimeout(60).withEscapeSequence("cancel")
            .withFirstPrompt(new StringPrompt() {
                @Override public String getPromptText(ConversationContext context) {
                    return PROMPT_TEXT;
                }
                @Override public Prompt acceptInput(ConversationContext context, String input) {
                    String value = input == null ? "" : input.trim();
                    if (value.isBlank() || value.length() > 64 || value.chars().anyMatch(Character::isWhitespace)) return this;
                    if (answered.compareAndSet(false, true))
                        defer(player, value.equalsIgnoreCase("cancel") ? back : () -> submit.accept(value));
                    return END_OF_CONVERSATION;
                }
            }).addConversationAbandonedListener(event -> {
                if (active.remove(player.getUniqueId(), event.getSource()) && !answered.get()) defer(player, back);
            }).buildConversation(player);
        player.closeInventory();
        active.put(player.getUniqueId(), conversation);
        conversation.begin();
    }

    private void defer(Player player, Runnable action) {
        if (stopped || !plugin.isEnabled()) return;
        // Wait until the conversation ends, then use current team permissions on the server thread.
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!stopped && plugin.isEnabled() && player.isOnline()
                    && Bukkit.getPlayer(player.getUniqueId()) == player && !player.isConversing()) action.run();
            });
        } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { }
    }

    public void cancel(Player player) {
        Conversation conversation = active.remove(player.getUniqueId());
        if (conversation != null) conversation.abandon();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) { cancel(event.getPlayer()); }

    @EventHandler(priority = EventPriority.LOWEST)
    public void disable(PluginDisableEvent event) {
        if (event.getPlugin() != plugin) return;
        stopped = true;
        List<Conversation> conversations = List.copyOf(active.values());
        active.clear();
        conversations.forEach(Conversation::abandon);
    }
}
