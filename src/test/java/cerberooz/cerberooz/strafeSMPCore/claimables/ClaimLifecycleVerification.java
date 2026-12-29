package cerberooz.cerberooz.strafeSMPCore.claimables;

import static org.mockito.Mockito.*;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.*;

import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.logging.*;

final class ClaimLifecycleVerification {
    private static int checks;

    private static void check(boolean result, String text) {
        if (!result) throw new AssertionError(text);
        checks++;
    }

    static int run() throws Exception {
        budgets();
        journalFences();
        rejection();
        timeoutAndReconnect(false);
        timeoutAndReconnect(true);
        timeoutAndReconnect(null);
        rankSettlement(null, true, false);
        rankSettlement(null, true, true);
        rankSettlement(false, true, false);
        rankSettlement(true, true, false);
        return checks;
    }

    private static void budgets() {
        ClaimWorkQueue queue = new ClaimWorkQueue();
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 100; i++)
            check(queue.add(calls::incrementAndGet, 100), "bounded queue accepts its capacity");
        check(!queue.add(calls::incrementAndGet, 100), "over-capacity dispatch rejected");
        queue.tick(2, 2_000_000, clock::get);
        check(calls.get() == 2 && queue.size() == 98, "two rewards maximum per tick");
        queue.clear();
        calls.set(0);
        queue.add(
                () -> {
                    calls.incrementAndGet();
                    clock.addAndGet(3_000_000);
                },
                10);
        queue.add(calls::incrementAndGet, 10);
        queue.tick(10, 2_000_000, clock::get);
        check(calls.get() == 1 && queue.size() == 1, "stop dispatch after elapsed budget");
        queue.tick(2, 2_000_000, clock::get);
        check(calls.get() == 2, "remaining reward runs next tick");
    }

    private static void stop(ClaimJournal journal) throws Exception {
        journal.close();
        var f = ClaimJournal.class.getDeclaredField("worker");
        f.setAccessible(true);
        check(
                ((ExecutorService) f.get(journal)).awaitTermination(5, TimeUnit.SECONDS),
                "journal terminates without stale worker");
    }

    private static void journalFences() throws Exception {
        Path file =
                Path.of(
                        "build/verification/claimables-lifecycle/"
                                + UUID.randomUUID()
                                + "/claims.db");
        ClaimJournal journal = new ClaimJournal();
        journal.open(file).get();
        UUID serial = UUID.randomUUID(), owner = UUID.randomUUID();
        check(journal.reserve(serial, owner).get() == null, "initial reservation");
        journal.start(serial, owner).get();
        check(!journal.resolve(serial, true).get(), "running operation cannot be retried");
        journal.complete(serial, owner, "UNKNOWN").get();
        journal.release(serial, owner).get();
        check(
                journal.status(serial).get().state().equals("UNKNOWN"),
                "ordinary release cannot erase an unknown receipt");
        UUID unused = UUID.randomUUID();
        journal.reserve(unused, owner).get();
        journal.start(unused, owner).get();
        journal.complete(unused, owner, "UNKNOWN").get();
        journal.releaseAfterNoEffect(unused, owner).get();
        check(
                journal.status(unused).get() == null,
                "confirmed no-effect provider can release its unused voucher");

        check(
                !journal.resolve(serial, true).get(),
                "timeout cannot release original provider fence");
        check(
                !journal.resolve(serial, false).get()
                        || journal.status(serial).get().state().equals("SPENT"),
                "explicit spent resolution never enables a replay");
        UUID late = UUID.randomUUID();
        journal.reserve(late, owner).get();
        journal.start(late, owner).get();
        journal.complete(late, owner, "UNKNOWN").get();
        check(!journal.resolve(late, true).get(), "unknown still blocked before late settlement");
        journal.complete(late, owner, "SPENT").get();
        check(
                journal.reserve(late, owner).get().state().equals("SPENT"),
                "late successful provider settles to spent");
        check(!journal.resolve(late, true).get(), "settled success cannot retry");
        UUID crash = UUID.randomUUID(), settled = UUID.randomUUID();
        journal.reserve(crash, owner).get();
        journal.start(crash, owner).get();
        journal.reserve(settled, owner).get();
        journal.start(settled, owner).get();
        journal.complete(settled, owner, "REVIEW").get();
        stop(journal);
        journal = new ClaimJournal();
        journal.open(file).get();
        check(
                journal.status(crash).get().state().equals("UNKNOWN"),
                "restart fences interrupted provider");
        check(
                !journal.resolve(crash, true).get(),
                "restart cannot make unknown operation retryable");
        check(journal.resolve(settled, true).get(), "settled review can be explicitly retried");
        check(
                journal.spent(List.of(serial, late, crash)).get().contains(late),
                "join cleanup reads spent identities");
        stop(journal);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement sql = db.createStatement()) {
            sql.execute("PRAGMA user_version=0");
            sql.execute("UPDATE claims SET state='REVIEW' WHERE serial='" + crash + "'");
        }
        journal = new ClaimJournal();
        journal.open(file).get();
        check(
                journal.status(crash).get().state().equals("UNKNOWN"),
                "legacy ambiguous review migrates safely");
        check(!journal.resolve(crash, true).get(), "legacy timeout cannot be blindly retried");
        stop(journal);
    }

    private static void rejection() throws Exception {
        ClaimJournal journal = new ClaimJournal();
        journal.open(
                        Path.of(
                                "build/verification/claimables-lifecycle/"
                                        + UUID.randomUUID()
                                        + ".db"))
                .get();
        var f = ClaimJournal.class.getDeclaredField("worker");
        f.setAccessible(true);
        ExecutorService worker = (ExecutorService) f.get(journal);
        CountDownLatch release = new CountDownLatch(1), started = new CountDownLatch(1);
        worker.execute(
                () -> {
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        check(started.await(1, TimeUnit.SECONDS), "controlled queue saturation started");
        List<CompletableFuture<?>> accepted = new ArrayList<>();
        UUID owner = UUID.randomUUID(), rejected = UUID.randomUUID();
        try {
            for (int i = 0; i < 128; i++) accepted.add(journal.reserve(UUID.randomUUID(), owner));
            try {
                journal.reserve(rejected, owner).join();
                throw new AssertionError("overflow accepted");
            } catch (CompletionException error) {
                check(
                        ClaimJournal.rejected(error),
                        "pre-accept rejection distinguished from unknown result");
            }
        } finally {
            release.countDown();
        }
        CompletableFuture.allOf(accepted.toArray(CompletableFuture[]::new))
                .get(5, TimeUnit.SECONDS);
        check(
                journal.status(rejected).get() == null,
                "rejected reservation created no ambiguous receipt");
        stop(journal);
    }

    private static void set(Object object, String name, Object value) throws Exception {
        Field f = Claimables.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(object, value);
    }

    private static Object call(Object target, String name, Class<?> parameter, Object value)
            throws Exception {
        Method method = Claimables.class.getDeclaredMethod(name, parameter);
        method.setAccessible(true);
        try {
            return method.invoke(target, value);
        } catch (InvocationTargetException error) {
            throw new AssertionError(name, error.getCause());
        }
    }

    private static void timeoutAndReconnect(Boolean exceptional) throws Exception {
        rankSettlement(exceptional, false, true);
    }

    private static void rankSettlement(Boolean exceptional, boolean noFallback, boolean expire) throws Exception {
        StrafeSMPCore core = mock(StrafeSMPCore.class);
        when(core.isEnabled()).thenReturn(true);
        Logger logger = Logger.getAnonymousLogger();
        logger.setLevel(Level.OFF);
        when(core.getLogger()).thenReturn(logger);
        Claimables claims = mock(Claimables.class, CALLS_REAL_METHODS);
        ClaimJournal journal = mock(ClaimJournal.class);
        ClaimItems codec = mock(ClaimItems.class);
        when(journal.complete(any(), any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(journal.releaseAfterNoEffect(any(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        Player old = mock(Player.class), current = mock(Player.class);
        UUID owner = UUID.randomUUID();
        when(old.getUniqueId()).thenReturn(owner);
        when(current.getUniqueId()).thenReturn(owner);
        when(current.isOnline()).thenReturn(true);
        PlayerInventory oldInventory = mock(PlayerInventory.class),
                inventory = mock(PlayerInventory.class);
        when(old.getInventory()).thenReturn(oldInventory);
        when(current.getInventory()).thenReturn(inventory);
        when(inventory.getSize()).thenReturn(41);
        ItemStack voucher = mock(ItemStack.class);
        when(voucher.clone()).thenReturn(voucher);
        when(inventory.getItem(5)).thenReturn(voucher);
        String trial = noFallback ? "enderchest" : "strafe";
        ClaimToken token =
                new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.RANK, trial, 604800);
        when(codec.read(voucher)).thenReturn(token);
        var appearance = new ClaimSettings.Appearance(Material.PAPER, 0, "Trial", List.of());
        var rank = new ClaimSettings.Rank(trial,
                noFallback ? ClaimSettings.GrantType.PERMISSION : ClaimSettings.GrantType.RANK,
                noFallback ? "essentials.enderchest" : trial,
                noFallback ? "Enderchest Access" : "STRAFE", noFallback ? "" : "strafe", appearance, null, TrialMessage.DEFAULT);
        ClaimSettings settings =
                new ClaimSettings(
                        true,
                        "vault",
                        "",
                        1000000,
                        1000000,
                        appearance,
                        Map.of(),
                        Map.of(trial, rank),
                        64,
                        2,
                        2_000_000,
                        500);
        Class<?> type = Class.forName(Claimables.class.getName() + "$Session");
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object session = constructor.newInstance(old, EquipmentSlot.HAND, token, voucher, settings);
        Map<UUID, Object> pending = new HashMap<>(), active = new HashMap<>();
        Set<UUID> busy = new HashSet<>();
        ClaimWorkQueue queue = new ClaimWorkQueue();
        pending.put(owner, session);
        active.put(token.serial(), session);
        busy.add(token.serial());
        ScheduledThreadPoolExecutor timers = mock(ScheduledThreadPoolExecutor.class);
        ScheduledFuture<?> timer = mock(ScheduledFuture.class);
        AtomicReference<Runnable> timeout = new AtomicReference<>();
        doAnswer(
                        invocation -> {
                            timeout.set(invocation.getArgument(0));
                            return timer;
                        })
                .when(timers)
                .schedule(any(Runnable.class), eq(15L), eq(TimeUnit.SECONDS));
        set(claims, "plugin", core);
        set(claims, "journal", journal);
        set(claims, "items", codec);
        set(claims, "settings", settings);
        set(claims, "pending", pending);
        set(claims, "active", active);
        set(claims, "busySerials", busy);
        set(claims, "work", queue);
        set(claims, "timers", timers);
        CompletableFuture<RankClaims.Grant> provider = new CompletableFuture<>();
        ConsoleCommandSender console = mock(ConsoleCommandSender.class);
        when(console.isOp()).thenReturn(true);
        try (var bukkit = mockStatic(Bukkit.class);
                var ranks = mockStatic(RankClaims.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(() -> Bukkit.getPlayer(owner)).thenReturn(current);
            var manager = mock(org.bukkit.plugin.PluginManager.class);
            when(manager.isPluginEnabled("LuckPerms")).thenReturn(true);
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            if (noFallback) ranks.when(() -> RankClaims.grantPermission(owner, "essentials.enderchest", 604800)).thenReturn(provider);
            else ranks.when(() -> RankClaims.grant(owner, trial, 604800)).thenReturn(provider);
            call(claims, "startRank", type, session);
            if (expire) {
                timeout.get().run();
                check(!provider.isDone(), "response timeout leaves original provider operation intact");
                check(
                        pending.isEmpty()
                                && busy.contains(token.serial())
                                && active.containsKey(token.serial()),
                        "timeout releases inventory lock but retains provider serial gate");
                set(claims, "ready", true);
                claims.command(
                        console,
                        new String[] {"claimables", "resolve", token.serial().toString(), "retry"});
                verify(console)
                        .sendMessage(Component.text("Claim still in progress.", NamedTextColor.RED));
                verify(journal, never()).resolve(any(), anyBoolean());
                checks++;
            }
            if (Boolean.TRUE.equals(exceptional))
                provider.completeExceptionally(new IllegalStateException("Provider save failed"));
            else if (exceptional == null) {
                if (!noFallback) bukkit.when(() -> Bukkit.getPlayer(owner)).thenReturn(null);
                provider.complete(new RankClaims.Grant(true, null, null));
            } else provider.complete(new RankClaims.Grant(false, null, java.time.Instant.parse("2026-11-19T12:00:00Z")));
            queue.tick(2, 2_000_000, System::nanoTime);
            if (exceptional == null) {
                verify(inventory, never()).setItem(anyInt(), any());
                verify(journal).releaseAfterNoEffect(token.serial(), owner);
                verify(journal, never()).complete(token.serial(), owner, "SPENT");
                if (noFallback) {
                    verify(current).sendMessage(Component.text("You already have permanent access.", NamedTextColor.RED));
                    check(inventory.getItem(5) == voucher, "Permanent permission owner keeps the same voucher");
                }
                check(
                        provider.join().permanent(),
                        "permanent owner confirms no rank mutation before releasing timed-out"
                            + " voucher");
            } else if (exceptional) {
                verify(inventory, never()).setItem(anyInt(), any());
                verify(journal).complete(token.serial(), owner, "REVIEW");
                verify(journal, never()).complete(token.serial(), owner, "SPENT");
                check(
                        provider.isCompletedExceptionally(),
                        "provider exception stays exceptional, not auto-retried");
            } else {
                verify(inventory).setItem(5, (ItemStack) null);
                verify(journal).complete(token.serial(), owner, "SPENT");
                check(!provider.join().permanent(), "original provider settled once");
                String title = noFallback ? "Enderchest Access Trial" : "STRAFE Rank Trial";
                String expected = title + " redeemed!\nExpires: ";
                verify(current).sendMessage(org.mockito.ArgumentMatchers.<Component>argThat(message ->
                        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                                .serialize(message).matches(java.util.regex.Pattern.quote(expected)
                                        + "[0-9]+(?:w|d|hrs?|mins?|s)(?: [0-9]+(?:w|d|hrs?|mins?|s)){0,2}")));
                checks++;
            }
            verify(oldInventory, never()).setItem(anyInt(), any());
            verify(journal, never()).reserve(any(), any());
            check(
                    active.isEmpty() && busy.isEmpty(),
                    "settled completion clears active state without automatic retry");
        }
    }
}
