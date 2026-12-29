package cerberooz.cerberooz.strafeSMPCore.claimables;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.scheduler.BukkitTask;

import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;

/** Background durable receipts; bounded, main-thread provider/inventory dispatch. */
public final class Claimables implements Listener, AutoCloseable {
    private final StrafeSMPCore plugin;
    private final ClaimItems items;
    private final ClaimJournal journal = new ClaimJournal();
    private final Map<UUID, Session> pending = new HashMap<>();
    private final Map<UUID, Session> active = new HashMap<>();
    private final Set<UUID> busySerials = new HashSet<>();
    private final Map<UUID, Long> attempts = new HashMap<>();
    private final ClaimWorkQueue work = new ClaimWorkQueue();
    private final ScheduledThreadPoolExecutor timers =
            new ScheduledThreadPoolExecutor(
                    1,
                    task -> {
                        Thread thread = new Thread(task, "Strafe-claimable-deadlines");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final BukkitTask dispatcher;
    private ClaimSettings settings;
    private boolean ready;
    private volatile boolean closed;
    private long lastDiagnostic;
    private KitContext kitContext;

    record Issue(UUID owner, ClaimToken.Kind kind, String id, long value, int count) {}

    private static final class Session {
        final UUID owner;
        final WeakReference<Player> source;
        final EquipmentSlot hand;
        final ClaimToken token;
        final ItemStack original;
        final ClaimSettings settings;
        boolean removed, effectsStarted, providerSettled, timedOut, confirmedNoEffect;
        boolean awaitingConversion;
        ItemStack conversionVoucher;
        int plannedMints;
        ScheduledFuture<?> deadline;

        Session(
                Player player,
                EquipmentSlot hand,
                ClaimToken token,
                ItemStack original,
                ClaimSettings settings) {
            owner = player.getUniqueId();
            source = new WeakReference<>(player);
            this.hand = hand;
            this.token = token;
            this.original = original.clone();
            this.settings = settings;
        }

        Player online() {
            return Bukkit.getPlayer(owner);
        }
    }

    private static final class KitContext {
        final Session session;
        final ArrayDeque<KitClaims.Mint> expected;
        boolean rejected;

        KitContext(Session session, List<KitClaims.Mint> mints) {
            this.session = session;
            expected = new ArrayDeque<>(mints);
        }

        boolean capture(Issue issue) {
            if (expected.isEmpty() || !expected.peekFirst().issue().equals(issue)) {
                rejected = true;
                return false;
            }
            expected.removeFirst();
            return true;
        }
    }

    public Claimables(StrafeSMPCore plugin) throws Exception {
        this.plugin = plugin;
        settings = ClaimSettings.load(plugin);
        items = new ClaimItems(plugin);
        timers.setRemoveOnCancelPolicy(true);
        journal.open(plugin.getDataFolder().toPath().resolve("claimables.db"))
                .whenComplete(
                        (ignored, error) ->
                                main(
                                        () -> {
                                            if (error == null) ready = true;
                                            else
                                                diagnostic(
                                                        "Claimables journal unavailable;"
                                                                + " redemptions disabled",
                                                        error);
                                        }));
        dispatcher =
                Bukkit.getScheduler()
                        .runTaskTimer(
                                plugin,
                                () ->
                                        work.tick(
                                                settings.grantsPerTick(),
                                                settings.budgetNanos(),
                                                System::nanoTime),
                                1,
                                1);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void reload() throws Exception {
        settings = ClaimSettings.load(plugin);
    }

    public boolean busy(UUID player) {
        return pending.containsKey(player);
    }

    public static boolean admin(CommandSender sender) {
        return sender.isOp()
                || sender.hasPermission("strafesmpcore.admin")
                || sender.hasPermission("strafesmpcore.claimables.admin");
    }

    public static boolean commandName(String command) {
        return Set.of("cashnote", "kitvoucher", "ranktrials", "claimables")
                .contains(command.toLowerCase(Locale.ROOT));
    }

    public boolean command(CommandSender sender, String[] args) {
        if (!admin(sender)) {
            error(sender, "No permission.");
            return true;
        }
        if (args[0].equalsIgnoreCase("claimables")) return manage(sender, args);
        if (!ready || closed || !settings.enabled()) {
            error(sender, "Claimables unavailable.");
            return true;
        }
        try {
            Issue issue = parseIssue(sender, args);
            Player target = Bukkit.getPlayer(issue.owner());
            if (target == null || target.isDead())
                throw new IllegalArgumentException("Specify an online player.");
            // Only a synchronous, preflighted kit action can capture a nested mint. No inventory
            // mutation here.
            if (kitContext != null
                    && sender instanceof ConsoleCommandSender
                    && issue.owner().equals(kitContext.session.owner)) {
                if (!kitContext.capture(issue))
                    throw new IllegalArgumentException("Kit reward did not match its preview.");
                return true;
            }
            if (pending.containsKey(issue.owner()) || plugin.combatRecoveryPending(target))
                throw new IllegalArgumentException("That player is busy.");
            List<ItemStack> created = create(issue, settings);
            if (free(target) < created.size()) throw new IllegalArgumentException(KitClaims.SPACE);
            give(target, created);
            success(
                    sender,
                    "Created "
                            + issue.count()
                            + (issue.count() == 1 ? " claimable." : " claimables."));
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            if (kitContext != null) kitContext.rejected = true;
            error(
                    sender,
                    invalid.getMessage() == null
                            ? "Invalid amount, duration or count."
                            : invalid.getMessage());
        }
        return true;
    }

    private Issue parseIssue(CommandSender sender, String[] args) {
        String root = args[0].toLowerCase(Locale.ROOT);
        int required = root.equals("ranktrials") ? 3 : 2;
        if (args.length < required || args.length > required + 2)
            throw new IllegalArgumentException(
                    switch (root) {
                        case "cashnote" -> "/strafe cashnote <amount> [player] [count]";
                        case "kitvoucher" -> "/strafe kitvoucher <id> [player] [count]";
                        default -> "/strafe ranktrials <id> <duration> [player] [count]";
                    });
        Player target =
                args.length > required
                        ? Bukkit.getPlayerExact(args[required])
                        : sender instanceof Player p ? p : null;
        if (target == null) throw new IllegalArgumentException("Specify an online player.");
        int count = args.length > required + 1 ? Integer.parseInt(args[required + 1]) : 1;
        if (count < 1 || count > 64) throw new IllegalArgumentException("Count must be 1–64.");
        ClaimToken.Kind kind =
                switch (root) {
                    case "cashnote" -> ClaimToken.Kind.CASH;
                    case "kitvoucher" -> ClaimToken.Kind.KIT;
                    case "ranktrials" -> ClaimToken.Kind.RANK;
                    default -> throw new IllegalArgumentException("Unsupported kit reward.");
                };
        String id = kind == ClaimToken.Kind.CASH ? "cashnote" : args[1].toLowerCase(Locale.ROOT);
        long value =
                kind == ClaimToken.Kind.CASH
                        ? ClaimToken.cents(args[1])
                        : kind == ClaimToken.Kind.RANK ? ClaimToken.seconds(args[2]) : 0;
        return new Issue(target.getUniqueId(), kind, id, value, count);
    }

    private List<ItemStack> create(Issue issue, ClaimSettings snapshot) {
        List<ItemStack> result = new ArrayList<>();
        for (int i = 0; i < issue.count(); i++)
            result.add(
                    create(
                            new ClaimToken(
                                    UUID.randomUUID(), issue.kind(), issue.id(), issue.value()),
                            snapshot));
        return List.copyOf(result);
    }

    private ItemStack create(ClaimToken token, ClaimSettings snapshot) {
        validate(token, snapshot);
        ClaimSettings.Appearance appearance;
        Map<String, String> text = new HashMap<>();
        switch (token.kind()) {
            case CASH -> {
                appearance = snapshot.cash();
                text.put("amount", ClaimToken.money(token.value()));
                text.put("amount-short", ClaimToken.shortMoney(token.value()));
            }
            case KIT -> {
                var kit = snapshot.kits().get(token.id());
                appearance = kit.appearance();
                text.put("kit", kit.kit());
            }
            default -> {
                var rank = snapshot.ranks().get(token.id());
                appearance = rank.appearance();
                text.put("rank-name", rank.rankName());
                text.put("duration", ClaimToken.duration(token.value()));
            }
        }
        return items.create(token, appearance, text);
    }

    private static void validate(ClaimToken token, ClaimSettings snapshot) {
        switch (token.kind()) {
            case CASH -> {
                if (token.value() > snapshot.maximumCents())
                    throw new IllegalArgumentException("Cash note amount is too large.");
            }
            case KIT -> {
                if (!snapshot.kits().containsKey(token.id()))
                    throw new IllegalArgumentException("Kit voucher unavailable.");
            }
            case RANK -> {
                if (!snapshot.ranks().containsKey(token.id()))
                    throw new IllegalArgumentException("Rank trial unavailable.");
                if (token.value() > snapshot.maximumSeconds())
                    throw new IllegalArgumentException("Trial duration is too long.");
            }
        }
    }

    private static int free(Player player) {
        int count = 0;
        for (ItemStack item : player.getInventory().getStorageContents())
            if (item == null || item.isEmpty()) count++;
        return count;
    }

    private static void give(Player player, List<ItemStack> output) {
        for (ItemStack item : output)
            if (!player.getInventory().addItem(item.clone()).isEmpty())
                throw new IllegalStateException("Inventory changed during reward delivery");
    }

    private KitClaims.Mint mint(String command, Session session) {
        String[] words = command.trim().replaceFirst("^/", "").split("\\s+");
        if (words.length < 2
                || !Set.of("strafe", "strafesmpcore:strafe")
                        .contains(words[0].toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("Kit contains unsupported command rewards.");
        Issue issue =
                parseIssue(Bukkit.getConsoleSender(), Arrays.copyOfRange(words, 1, words.length));
        if (!issue.owner().equals(session.owner))
            throw new IllegalArgumentException("Kit rewards must target the claimant.");
        if (session.plannedMints + issue.count() > 36)
            throw new IllegalArgumentException(KitClaims.SPACE);
        session.plannedMints += issue.count();
        return new KitClaims.Mint(issue, create(issue, session.settings));
    }

    private boolean redeem(Player player, EquipmentSlot hand) {
        if (hand != EquipmentSlot.HAND && hand != EquipmentSlot.OFF_HAND) return false;
        ItemStack item = player.getInventory().getItem(hand);
        if (!items.tagged(item)) return false;
        UUID id = player.getUniqueId();
        if (pending.containsKey(id)) return true;
        long now = System.currentTimeMillis();
        if (now < attempts.getOrDefault(id, 0L)) return true;
        attempts.put(id, now + settings.attemptMillis());
        try {
            if (!ready || closed || !settings.enabled())
                throw new IllegalArgumentException("Claimables unavailable.");
            if (!player.hasPermission("strafesmpcore.claimables.redeem"))
                throw new IllegalArgumentException("No permission.");
            if (active.size() >= settings.maximumPending())
                throw new IllegalArgumentException("Busy. Try again shortly.");
            if (!plugin.getBattles().canClaimInventory(player)
                    || plugin.combatRecoveryPending(player))
                throw new IllegalArgumentException("You cannot claim this right now.");
            if (item.getAmount() != 1)
                throw new IllegalArgumentException("Separate these vouchers before claiming.");
            if (item.getItemMeta() instanceof BundleMeta bundle && bundle.hasItems())
                throw new IllegalArgumentException("Empty this voucher before claiming.");
            ClaimToken token = items.read(item);
            validate(token, settings);
            if (!busySerials.add(token.serial()))
                throw new IllegalArgumentException("This voucher is already being claimed.");
            Session session = new Session(player, hand, token, item, settings);
            pending.put(id, session);
            active.put(token.serial(), session);
            journal.reserve(token.serial(), id)
                    .whenComplete(
                            (receipt, failure) ->
                                    main(
                                            () -> {
                                                if (failure != null) {
                                                    if (ClaimJournal.rejected(failure)) {
                                                        error(session, "Busy. Try again shortly.");
                                                        finish(session);
                                                    } else unknown(session, failure);
                                                    return;
                                                }
                                                if (receipt != null) {
                                                    if (receipt.state().equals("SPENT")) {
                                                        consume(session);
                                                        error(session, "This voucher has expired.");
                                                    } else
                                                        error(
                                                                session,
                                                                "This voucher needs staff review.");
                                                    finish(session);
                                                    return;
                                                }
                                                if (!valid(session)) {
                                                    release(session, null);
                                                    return;
                                                }
                                                journal.start(token.serial(), id)
                                                        .whenComplete(
                                                                (ignored, error) ->
                                                                        main(
                                                                                () -> {
                                                                                    if (error
                                                                                            != null) {
                                                                                        if (ClaimJournal
                                                                                                .rejected(
                                                                                                        error))
                                                                                            release(
                                                                                                    session,
                                                                                                    "Busy."
                                                                                                        + " Try again"
                                                                                                        + " shortly.");
                                                                                        else
                                                                                            unknown(
                                                                                                    session,
                                                                                                    error);
                                                                                    } else
                                                                                        enqueue(
                                                                                                session,
                                                                                                () -> {
                                                                                                    if (valid(
                                                                                                            session))
                                                                                                        deliver(
                                                                                                                session);
                                                                                                    else
                                                                                                        release(
                                                                                                                session,
                                                                                                                null);
                                                                                                });
                                                                                }));
                                            }));
        } catch (IllegalArgumentException invalid) {
            error(player, invalid.getMessage());
        }
        return true;
    }

    private boolean valid(Session session) {
        Player player = session.online();
        if (!settings.enabled()
                || player == null
                || player != session.source.get()
                || !player.isOnline()
                || !plugin.getBattles().canClaimInventory(player)
                || plugin.combatRecoveryPending(player)) return false;
        try {
            ItemStack held = player.getInventory().getItem(session.hand);
            return held != null && held.getAmount() == 1 && session.token.equals(items.read(held));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void enqueue(Session session, Runnable action) {
        if (!work.add(
                () -> {
                    if (active.get(session.token.serial()) != session) return;
                    try {
                        action.run();
                    } catch (Throwable failure) {
                        review(session, failure);
                    }
                },
                96)) {
            if (session.effectsStarted)
                unknown(session, new RejectedExecutionException("Reward queue full"));
            else release(session, "Busy. Try again shortly.");
        }
    }

    private void deliver(Session session) {
        Player player = session.online();
        try {
            switch (session.token.kind()) {
                case CASH -> {
                    // Reflection wraps provider-side exceptions; explicit validation failures are
                    // known no-effect failures.
                    session.effectsStarted = true;
                    if (!EconomyClaims.deposit(player, session.token.value(), session.settings)) {
                        release(session, "Payment failed. Try again.");
                        return;
                    }
                    consumed(session, "Redeemed $" + ClaimToken.money(session.token.value()) + ".");
                }
                case KIT -> {
                    consume(session);
                    KitClaims.Plan plan =
                            KitClaims.prepare(
                                    player,
                                    session.settings.kits().get(session.token.id()).kit(),
                                    command -> mint(command, session));
                    KitContext context = new KitContext(session, plan.mints());
                    kitContext = context;
                    try {
                        session.effectsStarted = true;
                        KitClaims.give(player, plan);
                        if (context.rejected || !context.expected.isEmpty())
                            throw new IllegalStateException(
                                    "Kit mint actions changed during delivery");
                        List<ItemStack> output =
                                plan.mints().stream()
                                        .flatMap(mint -> mint.items().stream())
                                        .toList();
                        give(player, output);
                    } finally {
                        kitContext = null;
                    }
                    consumed(session, "Kit redeemed.");
                }
                case RANK -> startRank(session);
            }
        } catch (IllegalArgumentException denied) {
            if (session.effectsStarted && session.token.kind() != ClaimToken.Kind.CASH)
                review(session, denied);
            else {
                restore(session);
                release(session, denied.getMessage());
            }
        } catch (Throwable failure) {
            if (session.effectsStarted) review(session, failure);
            else {
                restore(session);
                diagnostic("Claim provider preflight failed", failure);
                release(session, "Claim unavailable. Try again.");
            }
        }
    }

    private void startRank(Session session) {
        if (!Bukkit.getPluginManager().isPluginEnabled("LuckPerms"))
            throw new IllegalArgumentException("Ranks unavailable.");
        var rank = session.settings.ranks().get(session.token.id());
        CompletableFuture<RankClaims.Grant> original =
                rank.grantType() == ClaimSettings.GrantType.PERMISSION
                        ? RankClaims.grantPermission(session.owner, rank.target(), session.token.value())
                        : RankClaims.grant(session.owner, rank.target(), session.token.value());
        session.effectsStarted = true;
        // Observe the original operation. A response deadline must never cancel/replace its
        // settlement signal.
        session.deadline =
                timers.schedule(
                        () ->
                                main(
                                        () -> {
                                            if (active.get(session.token.serial()) != session
                                                    || session.providerSettled) return;
                                            session.timedOut = true;
                                            pending.remove(session.owner, session);
                                            session.source.clear();
                                            error(
                                                    session,
                                                    "Claim delayed. Do not retry this voucher.");
                                            markUnknown(
                                                    session,
                                                    new TimeoutException(
                                                            "LuckPerms operation still running"));
                                        }),
                        15,
                        TimeUnit.SECONDS);
        original.whenComplete(
                (grant, failure) ->
                        main(
                                () -> {
                                    session.providerSettled = true;
                                    if (session.deadline != null) session.deadline.cancel(false);
                                    enqueue(
                                            session,
                                            () -> {
                                                if (failure != null) {
                                                    review(session, failure);
                                                    return;
                                                }
                                                if (!grant.permanent()) {
                                                    Component message = TrialMessage.render(rank, grant);
                                                    consume(session);
                                                    complete(session, message, rank.claimSound());
                                                    return;
                                                }
                                                session.confirmedNoEffect = true;
                                                if (rank.fallback().isEmpty()) {
                                                    release(session, "You already have permanent access.");
                                                    return;
                                                }
                                                Player player = session.online();
                                                int slot = find(player, session.token);
                                                if (player == null
                                                        || slot < 0
                                                        || !plugin.getBattles()
                                                                .canClaimInventory(player)
                                                        || plugin.combatRecoveryPending(player)) {
                                                    release(session, null);
                                                    return;
                                                }
                                                confirmConversion(session, rank, player);
                                            });
                                }));
    }

    private void confirmConversion(Session session, ClaimSettings.Rank rank, Player player) {
        if (!valid(session)) { release(session, null); return; }
        session.conversionVoucher = create(new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.KIT,
                rank.fallback(), 0), session.settings);
        journal.conversion(session.token.serial(), session.owner, true).whenComplete((ignored, error) -> main(() -> {
            if (active.get(session.token.serial()) != session) return;
            if (error != null) { unknown(session, error); return; }
            if (!valid(session)) { release(session, null); return; }
            session.awaitingConversion = true;
            try {
                session.deadline = timers.schedule(() -> main(() -> {
                    if (!session.awaitingConversion || active.get(session.token.serial()) != session) return;
                    session.awaitingConversion = false;
                    Player current = session.online();
                    if (current != null && current == session.source.get()) current.closeDialog();
                    release(session, null);
                }), 60, TimeUnit.SECONDS);
                ConversionDialog.show(player, player.getInventory().getItem(session.hand).effectiveName(),
                        session.conversionVoucher.effectiveName(),
                        (actor, accepted) -> main(() -> decideConversion(session, actor, accepted)));
            } catch (Throwable failure) {
                session.awaitingConversion = false;
                release(session, null);
                diagnostic("Could not open trial conversion dialog", failure);
            }
        }));
    }

    private void decideConversion(Session session, Player actor, boolean accepted) {
        if (!session.awaitingConversion || active.get(session.token.serial()) != session
                || actor != session.source.get() || !actor.getUniqueId().equals(session.owner)
                || session.online() != actor) return;
        session.awaitingConversion = false;
        if (session.deadline != null) session.deadline.cancel(false);
        if (!accepted || !valid(session) || !actor.hasPermission("strafesmpcore.claimables.redeem")) {
            release(session, null);
            return;
        }
        journal.conversion(session.token.serial(), session.owner, false).whenComplete((ignored, error) -> main(() -> {
            if (active.get(session.token.serial()) != session) return;
            if (error != null) { unknown(session, error); return; }
            enqueue(session, () -> {
                if (!valid(session) || !actor.hasPermission("strafesmpcore.claimables.redeem")) {
                    release(session, null);
                    return;
                }
                int slot = find(actor, session.token);
                if (slot < 0) { release(session, null); return; }
                ItemStack voucher = session.conversionVoucher;
                Component message = TrialMessage.converted(session.settings.ranks().get(session.token.id()), voucher.effectiveName());
                session.confirmedNoEffect = false;
                actor.getInventory().setItem(slot, voucher);
                session.removed = true;
                complete(session, message, null);
            });
        }));
    }

    private int find(Player player, ClaimToken token) {
        if (player == null || !player.isOnline()) return -1;
        for (int slot = 0; slot < player.getInventory().getSize(); slot++) {
            try {
                if (token.equals(items.read(player.getInventory().getItem(slot)))) return slot;
            } catch (IllegalArgumentException invalid) {
                /* An invalid, unrelated item is never removed. */
            }
        }
        return -1;
    }

    private void consume(Session session) {
        if (session.removed) return;
        Player player = session.online();
        int slot = find(player, session.token);
        if (slot >= 0) {
            player.getInventory().setItem(slot, null);
            session.removed = true;
        }
    }

    private void restore(Session session) {
        if (!session.removed) return;
        Player player = session.online();
        if (player == null || find(player, session.token) >= 0) return;
        ItemStack held = player.getInventory().getItem(session.hand);
        if (held == null || held.isEmpty())
            player.getInventory().setItem(session.hand, session.original.clone());
        else
            player.getInventory()
                    .addItem(session.original.clone())
                    .values()
                    .forEach(
                            item ->
                                    player.getWorld()
                                            .dropItemNaturally(player.getLocation(), item));
        session.removed = false;
    }

    private void consumed(Session session, String message) {
        consume(session);
        complete(session, message);
    }

    private void complete(Session session, String message) {
        complete(session, Component.text(message, NamedTextColor.GREEN), null);
    }

    private void complete(Session session, Component message, org.bukkit.NamespacedKey sound) {
        journal.complete(session.token.serial(), session.owner, "SPENT")
                .whenComplete(
                        (ignored, failure) ->
                                main(
                                        () -> {
                                            if (failure != null) {
                                                diagnostic(
                                                        "Claim final receipt failed; serial="
                                                                + session.token.serial(),
                                                        failure);
                                                error(session, "This claim needs staff review.");
                                            } else {
                                                Player player = session.online();
                                                if (player != null) {
                                                    if (message != null) player.sendMessage(message);
                                                    if (sound != null) player.playSound(player.getLocation(), sound.toString(), 1f, 1f);
                                                }
                                            }
                                            finish(session);
                                        }));
    }

    private void release(Session session, String message) {
        (session.confirmedNoEffect
            ? journal.releaseAfterNoEffect(session.token.serial(), session.owner)
            : journal.release(session.token.serial(), session.owner))
                .whenComplete(
                        (ignored, failure) ->
                                main(
                                        () -> {
                                            if (failure != null) {
                                                unknown(session, failure);
                                                return;
                                            }
                                            if (message != null) error(session, message);
                                            finish(session);
                                        }));
    }

    /** Only call for a settled provider or a synchronous operation that has returned. */
    private void review(Session session, Throwable failure) {
        restore(session);
        journal.complete(session.token.serial(), session.owner, "REVIEW")
                .whenComplete(
                        (ignored, error) ->
                                main(
                                        () -> {
                                            if (error != null)
                                                diagnostic(
                                                        "Could not save settled claim review;"
                                                                + " serial="
                                                                + session.token.serial(),
                                                        error);
                                            finish(session);
                                        }));
        diagnostic(
                "Claim requires review; serial="
                        + session.token.serial()
                        + ", player="
                        + session.owner,
                failure);
        error(session, "This claim needs staff review.");
    }

    private void markUnknown(Session session, Throwable failure) {
        journal.complete(session.token.serial(), session.owner, "UNKNOWN")
                .whenComplete(
                        (ignored, error) ->
                                main(
                                        () -> {
                                            if (error != null)
                                                diagnostic(
                                                        "Could not save unknown claim; serial="
                                                                + session.token.serial(),
                                                        error);
                                        }));
        diagnostic(
                "Claim outcome unknown; serial="
                        + session.token.serial()
                        + ", player="
                        + session.owner,
                failure);
    }

    private void unknown(Session session, Throwable failure) {
        restore(session);
        markUnknown(session, failure);
        error(session, "This claim needs staff review.");
        finish(session);
    }

    private void finish(Session session) {
        pending.remove(session.owner, session);
        if (active.remove(session.token.serial(), session))
            busySerials.remove(session.token.serial());
        if (session.deadline != null) session.deadline.cancel(false);
        session.source.clear();
        session.conversionVoucher = null;
    }

    private void diagnostic(String text, Throwable error) {
        long now = System.currentTimeMillis();
        if (now - lastDiagnostic >= 60_000) {
            lastDiagnostic = now;
            plugin.getLogger().log(Level.WARNING, text, error);
        } else if (text.contains("serial=")) plugin.getLogger().warning(text);
    }

    private void cleanup(Player player) {
        if (!ready || pending.containsKey(player.getUniqueId())) return;
        Set<UUID> candidates = new HashSet<>();
        for (ItemStack item : player.getInventory().getContents())
            try {
                ClaimToken token = items.read(item);
                if (token != null) candidates.add(token.serial());
            } catch (IllegalArgumentException ignored) {
            }
        if (candidates.isEmpty()) return;
        journal.spent(candidates)
                .whenComplete(
                        (spent, failure) ->
                                main(
                                        () -> {
                                            if (failure != null
                                                    || Bukkit.getPlayer(player.getUniqueId())
                                                            != player
                                                    || !player.isOnline()
                                                    || pending.containsKey(player.getUniqueId())
                                                    || !plugin.getBattles().canClaimInventory(player)
                                                    || plugin.combatRecoveryPending(player))
                                                return;
                                            for (int slot = 0;
                                                    slot < player.getInventory().getSize();
                                                    slot++)
                                                try {
                                                    ItemStack item = player.getInventory().getItem(slot);
                                                    ClaimToken token = items.read(item);
                                                    if (token == null) continue;
                                                    if (spent.contains(token.serial())) {
                                                        player.getInventory().setItem(slot, null);
                                                    } else if (items.refreshAppearance(item, token, settings)) {
                                                        player.getInventory().setItem(slot, item);
                                                    }
                                                } catch (IllegalArgumentException ignored) {
                                                }
                                        }));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void interact(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR
                && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (redeem(event.getPlayer(), event.getHand())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void interactEntity(PlayerInteractEntityEvent event) {
        if (redeem(event.getPlayer(), event.getHand())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void interactAt(PlayerInteractAtEntityEvent event) {
        interactEntity(event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (pending.containsKey(event.getWhoClicked().getUniqueId())) {
            event.setCancelled(true);
            return;
        }
        boolean voucher = items.tagged(event.getCurrentItem()) || items.tagged(event.getCursor());
        if (voucher
                && (event.getAction().name().contains("BUNDLE")
                        || event.isRightClick()
                                && event.getCurrentItem() != null
                                && !event.getCurrentItem().isEmpty()
                                && event.getCursor() != null
                                && !event.getCursor().isEmpty())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drag(InventoryDragEvent event) {
        if (pending.containsKey(event.getWhoClicked().getUniqueId())
                || items.tagged(event.getOldCursor())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (pending.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) {
        if (pending.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        attempts.remove(event.getPlayer().getUniqueId());
        Session session = pending.get(event.getPlayer().getUniqueId());
        if (session != null && session.awaitingConversion && session.source.get() == event.getPlayer()) {
            session.awaitingConversion = false;
            if (session.deadline != null) session.deadline.cancel(false);
            release(session, null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        Bukkit.getScheduler()
                .runTaskLater(
                        plugin,
                        () -> {
                            if (!closed) cleanup(event.getPlayer());
                        },
                        20);
    }

    private boolean manage(CommandSender sender, String[] args) {
        try {
            if (args.length == 2 && args[1].equalsIgnoreCase("reload")) {
                reload();
                success(sender, "Claimables reloaded.");
                return true;
            }
            if (args.length == 3 && args[1].equalsIgnoreCase("status")) {
                UUID serial = UUID.fromString(args[2]);
                journal.status(serial)
                        .whenComplete(
                                (receipt, failure) ->
                                        main(
                                                () -> {
                                                    if (failure != null) {
                                                        error(sender, "Status unavailable.");
                                                        return;
                                                    }
                                                    Session session = active.get(serial);
                                                    String state =
                                                            session != null
                                                                            && session.effectsStarted
                                                                            && !session.providerSettled
                                                                            && session.token.kind()
                                                                                    == ClaimToken
                                                                                            .Kind
                                                                                            .RANK
                                                                    ? "Provider still running."
                                                                    : receipt == null
                                                                            ? "Not redeemed."
                                                                            : receipt.state()
                                                                                    + " • "
                                                                                    + receipt
                                                                                            .owner();
                                                    success(sender, state);
                                                }));
                return true;
            }
            if (args.length == 4
                    && args[1].equalsIgnoreCase("resolve")
                    && Set.of("retry", "spent").contains(args[3])) {
                UUID serial = UUID.fromString(args[2]);
                if (!busySerials.add(serial)) {
                    error(sender, "Claim still in progress.");
                    return true;
                }
                journal.resolve(serial, args[3].equals("retry"))
                        .whenComplete(
                                (changed, failure) ->
                                        main(
                                                () -> {
                                                    busySerials.remove(serial);
                                                    if (failure != null)
                                                        error(sender, "Could not resolve claim.");
                                                    else {
                                                        success(
                                                                sender,
                                                                changed
                                                                        ? "Claim resolved."
                                                                        : "No safely retryable"
                                                                              + " claim. Check its"
                                                                              + " status.");
                                                        if (changed)
                                                            plugin.getLogger()
                                                                    .warning(
                                                                            "Claimable resolution:"
                                                                                    + " serial="
                                                                                    + serial
                                                                                    + ", action="
                                                                                    + args[3]
                                                                                    + ", admin="
                                                                                    + sender
                                                                                            .getName());
                                                    }
                                                }));
                return true;
            }
            error(
                    sender,
                    "/strafe claimables <reload|status <serial>|resolve <serial> <retry|spent>>");
        } catch (Exception invalid) {
            error(sender, "Could not load claimables. Check the configuration.");
            diagnostic("Claimables administration failed", invalid);
        }
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!admin(sender)) return List.of();
        List<String> values = List.of();
        String root = args[0].toLowerCase(Locale.ROOT);
        if (root.equals("claimables") && args.length == 2)
            values = List.of("reload", "status", "resolve");
        else if (root.equals("kitvoucher") && args.length == 2)
            values = new ArrayList<>(settings.kits().keySet());
        else if (root.equals("ranktrials") && args.length == 2)
            values = new ArrayList<>(settings.ranks().keySet());
        else if (root.equals("ranktrials") && args.length == 3) values = List.of("1d", "7d", "30d");
        else if (args.length == (root.equals("ranktrials") ? 4 : 3))
            values = Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        return values.stream()
                .filter(value -> value.toLowerCase(Locale.ROOT).startsWith(typed))
                .sorted()
                .toList();
    }

    private void main(Runnable action) {
        if (closed || !plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) action.run();
        else
            try {
                Bukkit.getScheduler()
                        .runTask(
                                plugin,
                                () -> {
                                    if (!closed) action.run();
                                });
            } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) {
            }
    }

    private void error(Session session, String text) {
        Player player = session.online();
        if (player != null) error(player, text);
    }

    private static void error(CommandSender sender, String text) {
        sender.sendMessage(Component.text(text, NamedTextColor.RED));
    }

    private static void success(CommandSender sender, String text) {
        sender.sendMessage(Component.text(text, NamedTextColor.GREEN));
    }

    public void close() {
        closed = true;
        HandlerList.unregisterAll(this);
        dispatcher.cancel();
        timers.shutdownNow();
        work.clear();
        for (Session session : active.values()) {
            if (session.awaitingConversion) journal.releaseAfterNoEffect(session.token.serial(), session.owner);
            session.source.clear();
            session.conversionVoucher = null;
        }
        pending.clear();
        active.clear();
        busySerials.clear();
        attempts.clear();
        journal.close();
    }
}
