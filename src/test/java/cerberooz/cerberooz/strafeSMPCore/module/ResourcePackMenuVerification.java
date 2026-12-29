package cerberooz.cerberooz.strafeSMPCore.module;

import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

/** Exercises the real command and client status handlers without a running Minecraft client. */
public final class ResourcePackMenuVerification {
    private static int checks;

    public static void main(String[] args) throws Exception {
        // Dialog factories are supplied by the live Paper server; these checks exercise
        // the command shared by the dialog's Apply button without constructing its UI.
        try (var actions = mockStatic(io.papermc.paper.registry.data.dialog.action.DialogAction.class);
             var buttons = mockStatic(io.papermc.paper.registry.data.dialog.ActionButton.class)) {
            run();
        }
    }

    private static void run() throws Exception {
        try (Fixture f = new Fixture()) {
            f.command("on");
            check(f.status().equals("OFFERED"), "Manual application waits for a client result");
            check(!f.menu.isLoaded(f.player.getUniqueId()), "Offering the pack does not enable GUI font rendering");
            var sent = ArgumentCaptor.forClass(ResourcePackRequest.class);
            verify(f.player).sendResourcePacks(sent.capture());
            check(!sent.getValue().required() && !sent.getValue().replace()
                    && sent.getValue().packs().getFirst().id().equals(f.pack.id()),
                    "Manual application offers the hosted pack without replacing unrelated packs");
            f.emit(Status.ACCEPTED);
            check(f.status().equals("DOWNLOADING"), "Accepted means downloading rather than applying");
            f.command("on");
            verify(f.player, times(1)).sendResourcePacks(any(ResourcePackRequest.class));
            checks++;
            f.emit(Status.DOWNLOADED);
            check(f.status().equals("APPLYING"), "Downloaded means Minecraft is applying the pack");
            f.emit(Status.SUCCESSFULLY_LOADED);
            check(f.status().equals("LOADED"), "Successful completion marks the pack loaded");
            check(f.menu.isLoaded(f.player.getUniqueId()), "GUI title fonts become available only after the pack is confirmed loaded");
            f.tasks.getFirst().action().run();
            verify(f.player, never()).removeResourcePack(any(UUID.class));
            checks++;
            f.command("on");
            verify(f.player, times(1)).sendResourcePacks(any(ResourcePackRequest.class));
            check(f.status().equals("LOADED"), "Applying an already loaded pack does not resend it");
            f.command("off");
            check(f.status().equals("OFF"), "Explicit removal clears the tracked pack");
            check(!f.menu.isLoaded(f.player.getUniqueId()), "Removing the pack restores plain GUI titles");
            f.emit(Status.SUCCESSFULLY_LOADED);
            verify(f.player, times(2)).removeResourcePack(f.pack.id());
            checks++;
        }
        try (Fixture f = new Fixture()) {
            f.command("on");
            f.emit(Status.SUCCESSFULLY_LOADED);
            check(f.status().equals("LOADED") && get(f.session, "timeout") == null,
                    "Cached success without a prior acceptance is accepted and cancels the timeout");
            f.emit(Status.ACCEPTED);
            f.emit(Status.DOWNLOADED);
            check(f.status().equals("LOADED"), "Late progress events do not regress a successful load");
        }
        try (Fixture f = new Fixture()) {
            f.emit(Status.SUCCESSFULLY_LOADED);
            check(f.status().equals("LOADED"), "A successful pack sent automatically by Oraxen is tracked");
            f.command("on");
            verify(f.player, never()).sendResourcePacks(any(ResourcePackRequest.class));
            checks++;
            ResourcePackInfo next = ResourcePackInfo.resourcePackInfo(UUID.randomUUID(), URI.create("https://packs.example/next.zip"), "b".repeat(40));
            when(f.hosted.resolve(773)).thenReturn(next);
            f.emit(next.id(), Status.SUCCESSFULLY_LOADED);
            check(get(f.session, "pack") == next && f.status().equals("LOADED"), "An automatic Oraxen rebuild replaces the tracked pack metadata");
            verify(f.player).removeResourcePack(f.pack.id());
            checks++;
        }
        try (Fixture f = new Fixture()) {
            f.emit(Status.ACCEPTED);
            check(f.status().equals("DOWNLOADING"), "An automatic Oraxen send is tracked while downloading");
            f.emit(Status.DOWNLOADED);
            f.emit(Status.SUCCESSFULLY_LOADED);
            check(f.status().equals("LOADED"), "Automatic sends complete through the same status handler");
        }
        try (Fixture f = new Fixture()) {
            f.emit(UUID.randomUUID(), Status.SUCCESSFULLY_LOADED);
            check(f.status().equals("OFF") && get(f.session, "pack") == null, "An unrelated plugin's pack does not mark the Strafe pack loaded");
            f.command("off");
            f.emit(Status.SUCCESSFULLY_LOADED);
            verify(f.player).removeResourcePack(f.pack.id());
            check(f.status().equals("OFF"), "Automatic sending respects an explicit off choice");
        }
        try (Fixture f = new Fixture()) {
            set(f.session, "preference", enumValue("Preference", "REMEMBER_OFF"));
            f.emit(Status.SUCCESSFULLY_LOADED);
            verify(f.player).removeResourcePack(f.pack.id());
            check(f.status().equals("OFF"), "Automatic sending respects a remembered off preference");
        }
        for (Status reason : List.of(Status.FAILED_DOWNLOAD, Status.FAILED_RELOAD, Status.INVALID_URL)) {
            try (Fixture f = new Fixture()) {
                f.command("on");
                f.emit(reason);
                String expected = switch (reason) {
                    case FAILED_DOWNLOAD -> "DOWNLOAD_FAILED";
                    case FAILED_RELOAD -> "RELOAD_FAILED";
                    default -> "INVALID_URL";
                };
                check(f.status().equals(expected) && get(f.session, "pack") == null && get(f.session, "timeout") == null,
                        "Client failure has a distinct status and clears its request: " + reason);
                var log = ArgumentCaptor.forClass(String.class);
                verify(f.logger).warning(log.capture());
                check(log.getValue().contains(reason.name()) && log.getValue().contains("packs.example")
                                && !log.getValue().contains("private-token"),
                        "Failure diagnostic records its phase without leaking the full signed URL: " + reason);
            }
        }
        try (Fixture f = new Fixture()) {
            var preference = new java.util.concurrent.CompletableFuture<Object>();
            var database = mock(cerberooz.cerberooz.strafeSMPCore.storage.Database.class);
            doReturn(preference).when(database).submit(any());
            set(f.menu, "database", database);
            var sessions = (java.util.Map<?, ?>) get(f.menu, "sessions");
            sessions.clear();
            f.bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            f.menu.onJoin(new org.bukkit.event.player.PlayerJoinEvent(f.player, Component.empty()));
            Object joining = sessions.get(f.player.getUniqueId());
            f.emit(Status.SUCCESSFULLY_LOADED);
            check(get(joining, "status").toString().equals("LOADED"), "An automatic load can arrive before the saved preference");
            preference.complete(enumValue("Preference", "REMEMBER_OFF"));
            check(get(joining, "status").toString().equals("OFF") && get(joining, "pack") == null,
                    "A delayed remembered-off preference removes the automatically applied pack");
            verify(f.player).removeResourcePack(f.pack.id());
        }
        try (Fixture f = new Fixture()) {
            f.command("on");
            Runnable staleTimeout = f.tasks.getLast().action();
            f.emit(Status.FAILED_DOWNLOAD);
            ((ArrayDeque<?>) get(f.session, "offers")).clear();
            set(f.session, "removedAt", 0L);
            f.command("on");
            staleTimeout.run();
            check(f.status().equals("OFFERED"), "An old timeout cannot cancel a newer retry of the same pack");
            f.emit(Status.SUCCESSFULLY_LOADED);
            check(f.status().equals("LOADED"), "The retry can complete successfully");
        }
        try (Fixture f = new Fixture()) {
            f.command("on");
            f.tasks.getLast().action().run();
            check(f.status().equals("TIMED_OUT") && get(f.session, "pack") == null, "An actually unanswered request times out and unloads its own pack");
            verify(f.player).removeResourcePack(f.pack.id());
            f.tasks.getLast().action().run();
            verify(f.player, times(1)).removeResourcePack(f.pack.id());
            checks++;
        }
        try (Fixture f = new Fixture()) {
            doThrow(new IllegalStateException("test send failure")).when(f.player).sendResourcePacks(any(ResourcePackRequest.class));
            f.command("on");
            check(f.status().equals("FAILED") && get(f.session, "timeout") == null, "A synchronous send failure cancels the request timeout");
            verify(f.logger).log(eq(Level.WARNING), anyString(), any(RuntimeException.class));
        }
        System.out.println("Resource pack menu verification passed: " + checks + " checks");
    }

    private record Scheduled(Runnable action, BukkitTask task) { }

    private static final class Fixture implements AutoCloseable {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final Player player = mock(Player.class);
        final Logger logger = mock(Logger.class);
        final OraxenHostedPack hosted = mock(OraxenHostedPack.class);
        final ResourcePackMenu menu = mock(ResourcePackMenu.class, CALLS_REAL_METHODS);
        final ResourcePackInfo pack = ResourcePackInfo.resourcePackInfo(UUID.randomUUID(), URI.create("https://packs.example/pack.zip?private-token=test"), "a".repeat(40));
        final Object session;
        final List<Scheduled> tasks = new ArrayList<>();
        final MockedStatic<Bukkit> bukkit;

        Fixture() throws Exception {
            var sessionType = nested("Session");
            var constructor = sessionType.getDeclaredConstructor(); constructor.setAccessible(true);
            session = constructor.newInstance();
            set(session, "preference", enumValue("Preference", "SESSION_ONLY"));
            UUID id = UUID.randomUUID();
            when(player.getUniqueId()).thenReturn(id);
            when(player.isOnline()).thenReturn(true);
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(logger);
            when(hosted.protocol(player)).thenReturn(773);
            when(hosted.canSend(player)).thenReturn(true);
            when(hosted.resolve(773)).thenReturn(pack);
            when(hosted.prompt(any(Component.class))).thenAnswer(call -> call.getArgument(0));
            set(menu, "plugin", plugin); set(menu, "oraxen", hosted);
            set(menu, "portals", mock(CommandPortals.class));
            set(menu, "sessions", new HashMap<>(java.util.Map.of(id, session)));
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), anyLong())).thenAnswer(call -> {
                BukkitTask task = mock(BukkitTask.class);
                tasks.add(new Scheduled(call.getArgument(1), task)); return task;
            });
            bukkit = mockStatic(Bukkit.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
        }
        void command(String action) { menu.onCommand(player, mock(Command.class), "pack", new String[]{action}); }
        void emit(Status status) { emit(pack.id(), status); }
        void emit(UUID id, Status status) { menu.onPackStatus(new PlayerResourcePackStatusEvent(player, id, status)); }
        String status() throws Exception { return get(session, "status").toString(); }
        @Override public void close() { bukkit.close(); }
    }
    private static Class<?> nested(String name) {
        return java.util.Arrays.stream(ResourcePackMenu.class.getDeclaredClasses()).filter(type -> type.getSimpleName().equals(name)).findFirst().orElseThrow();
    }
    private static Object enumValue(String type, String name) {
        return java.util.Arrays.stream(nested(type).getEnumConstants()).filter(value -> value.toString().equals(name)).findFirst().orElseThrow();
    }
    private static Object get(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }
    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }
    private static void check(boolean condition, String label) {
        checks++; if (!condition) throw new AssertionError(label);
    }
}
