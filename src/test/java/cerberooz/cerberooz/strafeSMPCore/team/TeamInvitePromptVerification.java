package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.conversations.Conversation;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Uses Bukkit's real conversation implementation with controlled player/scheduler boundaries. */
@SuppressWarnings({"removal", "deprecation"})
public final class TeamInvitePromptVerification {
    public static void run() {
        try (var bukkit = mockStatic(Bukkit.class)) {
            StrafeSMPCore plugin = mock(StrafeSMPCore.class);
            Server server = mock(Server.class); BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(plugin.isEnabled()).thenReturn(true); when(plugin.getServer()).thenReturn(server); when(server.getScheduler()).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            Player player = mock(Player.class); UUID id = UUID.randomUUID();
            when(player.getUniqueId()).thenReturn(id); when(player.isOnline()).thenReturn(true);
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(player);
            AtomicReference<Conversation> current = new AtomicReference<>();
            List<Runnable> callbacks = new ArrayList<>(), timeouts = new ArrayList<>();
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> { callbacks.add(call.getArgument(1)); return null; });
            when(scheduler.scheduleSyncDelayedTask(eq(plugin), any(Runnable.class), anyLong())).thenAnswer(call -> {
                timeouts.add(call.getArgument(1)); return timeouts.size();
            });
            when(player.isConversing()).thenAnswer(call -> current.get() != null);
            when(player.beginConversation(any())).thenAnswer(call -> {
                Conversation conversation = call.getArgument(0); current.set(conversation); conversation.outputNextPrompt(); return true;
            });
            doAnswer(call -> { current.compareAndSet(call.getArgument(0),null); return null; }).when(player).abandonConversation(any());
            TeamInvitePrompt prompt = new TeamInvitePrompt(plugin);
            List<String> submitted = new ArrayList<>(); List<Boolean> returned = new ArrayList<>();
            Runnable back = () -> returned.add(true);

            prompt.open(player,submitted::add,back);
            Conversation conversation = current.get();
            require(conversation != null && conversation.isModal() && !conversation.isLocalEchoEnabled(), "Prompt captures input privately");
            conversation.acceptInput("bad name");
            require(current.get()==conversation && callbacks.isEmpty(), "Spaces cannot become an invite or normal chat");
            conversation.acceptInput("  BreezeVik  "); conversation.acceptInput("Duplicate");
            require(current.get()==null && submitted.isEmpty() && callbacks.size()==1, "A reply ends the prompt and defers once");
            callbacks.removeFirst().run();
            require(submitted.equals(List.of("BreezeVik")) && returned.isEmpty(), "Submission trims the name and runs once");

            prompt.open(player,submitted::add,back); current.get().acceptInput("cancel"); callbacks.removeFirst().run();
            require(submitted.size()==1 && returned.size()==1, "Cancel returns without inviting anyone");
            prompt.open(player,submitted::add,back); current.get().acceptInput("CANCEL"); callbacks.removeFirst().run();
            require(submitted.size()==1 && returned.size()==2, "Cancel is case-insensitive");

            prompt.open(player,submitted::add,back);
            int timer = timeouts.size()-1; timeouts.get(timer).run();
            require(current.get()==null && callbacks.size()==1, "Inactivity closes the prompt");
            callbacks.removeFirst().run();
            require(returned.size()==3 && submitted.size()==1, "Timeout never submits an invite");

            prompt.open(player,submitted::add,back); prompt.cancel(player);
            require(current.get()==null && callbacks.isEmpty(), "Opening another menu cancels without reopening an old menu");
            prompt.open(player,submitted::add,back); Conversation existing = current.get();
            prompt.open(player,submitted::add,back);
            require(current.get()==existing, "An existing conversation is not replaced");
            PlayerQuitEvent quit = mock(PlayerQuitEvent.class); when(quit.getPlayer()).thenReturn(player); prompt.quit(quit);
            require(current.get()==null && callbacks.isEmpty(), "Disconnect clears the conversation");

            prompt.open(player,submitted::add,back); current.get().acceptInput("OldSession");
            when(player.isOnline()).thenReturn(false); callbacks.removeFirst().run();
            require(submitted.size()==1, "A queued reply cannot invite after disconnect");
            when(player.isOnline()).thenReturn(true);
            prompt.open(player,submitted::add,back);
            prompt.disable(new PluginDisableEvent(plugin));
            require(current.get()==null && callbacks.isEmpty(), "Plugin disable abandons prompts silently");
            System.out.println("Team invite prompt verified: private capture, validation, single submit, cancel, timeout, replacement and shutdown");
        }
    }
    private static void require(boolean success,String reason) { if (!success) throw new AssertionError(reason); }
}
