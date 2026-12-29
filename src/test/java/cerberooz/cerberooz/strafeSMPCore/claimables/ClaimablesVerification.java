package cerberooz.cerberooz.strafeSMPCore.claimables;

import static org.mockito.Mockito.*;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.context.ImmutableContextSet;
import net.luckperms.api.model.data.NodeMap;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.group.GroupManager;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.types.InheritanceNode;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

public final class ClaimablesVerification {
    private static int checks;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Invalid input accepted");
        } catch (IllegalArgumentException | ArithmeticException expected) {
            checks++;
        }
    }

    public static void main(String[] args) throws Exception {
        missingVoucherDefaults();
        permissionTrials();
        rankDurationPlaceholders();
        var appearance = new org.bukkit.configuration.file.YamlConfiguration();
        check(ClaimSettings.modelData(appearance) == 0, "Absent model data keeps vanilla appearance");
        for (int value : List.of(0, 10, 100000, 16777215)) {
            appearance.set("custom-model-data", value);
            check(ClaimSettings.modelData(appearance) == value, "Configured model ID stays exact");
        }
        appearance.set("custom-model-data", "12345");
        check(ClaimSettings.modelData(appearance) == 12345, "Quoted integer model data is accepted");
        for (Object invalid : List.of(-1, 16777216, 2147483648L, 1.5, true, "invalid")) {
            appearance.set("custom-model-data", invalid);
            rejects(() -> ClaimSettings.modelData(appearance));
        }
        check(ClaimToken.cents("1k") == 100000, "k suffix");
        check(ClaimToken.cents("1.25M") == 125000000, "exact scaled decimal");
        check(ClaimToken.cents("0.01") == 1, "one cent");
        check(ClaimToken.money(105).equals("1.05"), "decimal display");
        check(ClaimToken.shortMoney(100000).equals("1k"), "compact name");
        check(ClaimToken.shortMoney(123456).equals("1234.56"), "no rounded misleading name");
        for (String invalid :
                List.of(
                        "0",
                        "-5",
                        "NaN",
                        "Infinity",
                        "1.001",
                        "1e5",
                        "1|100",
                        "99999999999999999999999b")) rejects(() -> ClaimToken.cents(invalid));
        check(ClaimToken.seconds("1w2d3h4m5s") == 788645, "compound duration");
        check(ClaimToken.duration(90061).equals("1d1h1m1s"), "duration display");
        for (String invalid : List.of("0s", "-1d", "7", "1day", "1d x", "9999999999999999999w"))
            rejects(() -> ClaimToken.seconds(invalid));
        for (ClaimToken token :
                List.of(
                        new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.CASH, "cashnote", 100000),
                        new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.KIT, "strafeplus", 0),
                        new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.RANK, "supreme", 604800)))
            check(token.equals(ClaimToken.parse(token.payload())), "signed payload round trip");
        rejects(() -> new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.CASH, "cashnote", -1));
        rejects(() -> new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.KIT, "../file", 0));
        rejects(() -> new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.KIT, "safe", 1));
        rejects(() -> ClaimToken.parse("2|" + UUID.randomUUID() + "|CASH|cashnote|100"));
        CommandSender sender = mock(CommandSender.class);
        check(!Claimables.admin(sender), "admin commands deny by default");
        when(sender.hasPermission("strafesmpcore.claimables.admin")).thenReturn(true);
        check(Claimables.admin(sender), "specific permission grants commands");
        journal();
        slots();
        inheritance();
        trialMessages();
        checks += ClaimLifecycleVerification.run();
        checks += ConversionVerification.run();
        System.out.println("Claimables verification passed: " + checks + " assertions");
    }

    private static void trialMessages() {
        var now = java.time.Instant.parse("2026-11-13T12:00:00Z");
        var rank = new ClaimSettings.Rank("strafeplus", ClaimSettings.GrantType.RANK, "strafe+",
                "<gold>STRAFE+</gold>", "", null, null, TrialMessage.DEFAULT);
        var previous = now.plus(java.time.Duration.ofDays(38).plusHours(2));
        var expiry = now.plus(java.time.Duration.ofDays(59).plusHours(1));
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        check(plain.serialize(TrialMessage.converted(rank,
                        net.kyori.adventure.text.Component.text("STRAFE+ Voucher")))
                        .equals("STRAFE+ Rank Trial has been converted to STRAFE+ Voucher"),
                "Permanent rank conversion names the trial and actual voucher");
        for (String id : List.of("strafeplus", "strafe", "supreme", "stride")) {
            var yaml = new org.bukkit.configuration.file.YamlConfiguration();
            yaml.set("name", ClaimSettings.legacyKitName(id));
            yaml.set("kit", "live-kit-name");
            check(ClaimSettings.migrateKitName(id, yaml)
                            && yaml.getString("name").contains("<gradient:")
                            && yaml.getString("kit").equals("live-kit-name")
                            && !ClaimSettings.migrateKitName(id, yaml),
                    "Stock kit name gains its rank theme once, preserving the kit binding: " + id);
            yaml.set("name", "<blue>Custom Voucher");
            check(!ClaimSettings.migrateKitName(id, yaml), "Custom voucher names remain configurable: " + id);
        }
        check(plain.serialize(TrialMessage.render(rank, new RankClaims.Grant(false, previous, expiry), now))
                        .equals("STRAFE+ Rank Trial redeemed!\nExpires: 5w 3d 2hrs → 8w 3d 1hr"),
                "Trial extension shows old and new remaining time without a date or timezone");
        check(plain.serialize(TrialMessage.render(rank, new RankClaims.Grant(false, null,
                        now.plusSeconds(604800)), now.plusMillis(100)))
                        .endsWith("Expires: 1w"),
                "An immediate new grant rounds partial seconds and omits the extension arrow");
        check(plain.serialize(TrialMessage.render(rank, new RankClaims.Grant(false,
                        now.minusSeconds(1), now.plusSeconds(90)), now))
                        .endsWith("Expires: 0s → 1min 30s"),
                "Expired and short trial durations remain readable and never go negative");
        check(plain.serialize(TrialMessage.render(rank, new RankClaims.Grant(false, null,
                        expiry.plusSeconds(3599)), now))
                        .endsWith("Expires: 8w 3d 1hr"),
                "Long remaining times are limited to three units");
    }

    private static void missingVoucherDefaults() throws Exception {
        Path folder = Files.createTempDirectory("strafe-voucher-defaults-");
        Path trials = Files.createDirectories(folder.resolve("vouchers/ranktrials"));
        Files.createDirectories(folder.resolve("vouchers/kits"));
        Files.writeString(trials.resolve("enderchest.yml"), "grant-type: permission\n");
        Files.writeString(trials.resolve("Strafe.yml"), "enabled: false\n");
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        doAnswer(call -> {
            String resource = call.getArgument(0);
            try (var input = ClaimablesVerification.class.getClassLoader().getResourceAsStream(resource)) {
                if (input == null) throw new AssertionError("Missing bundled voucher " + resource);
                Files.copy(input, folder.resolve(resource));
            }
            return null;
        }).when(plugin).saveResource(anyString(), eq(false));

        ClaimSettings.installVoucherDefaults(plugin);
        for (String id : List.of("strafeplus", "supreme", "stride")) {
            check(Files.isRegularFile(trials.resolve(id + ".yml")), "Missing rank trial restored: " + id);
        }
        for (String id : List.of("strafeplus", "strafe", "supreme", "stride")) {
            check(Files.isRegularFile(folder.resolve("vouchers/kits/" + id + ".yml")),
                    "Missing fallback kit restored: " + id);
        }
        check(Files.readString(trials.resolve("Strafe.yml")).equals("enabled: false\n"),
                "Existing disabled trial remains untouched");
        check(Files.readString(trials.resolve("enderchest.yml")).equals("grant-type: permission\n"),
                "Existing permission trial remains untouched");
        verify(plugin, never()).saveResource("vouchers/ranktrials/strafe.yml", false);
        clearInvocations(plugin);
        ClaimSettings.installVoucherDefaults(plugin);
        verify(plugin, never()).saveResource(anyString(), anyBoolean());
    }

    private static void stop(ClaimJournal journal) throws Exception {
        journal.close();
        var field = ClaimJournal.class.getDeclaredField("worker");
        field.setAccessible(true);
        check(
                ((ExecutorService) field.get(journal)).awaitTermination(5, TimeUnit.SECONDS),
                "journal worker closes");
    }

    private static void journal() throws Exception {
        Path file = Path.of("build/verification/claimables/" + UUID.randomUUID() + "/claims.db");
        ClaimJournal journal = new ClaimJournal();
        journal.open(file).get(5, TimeUnit.SECONDS);
        UUID serial = UUID.randomUUID(), owner = UUID.randomUUID(), other = UUID.randomUUID();
        List<CompletableFuture<ClaimJournal.Receipt>> requests = new ArrayList<>();
        for (int i = 0; i < 32; i++) requests.add(journal.reserve(serial, owner));
        CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new))
                .get(5, TimeUnit.SECONDS);
        check(
                requests.stream().filter(f -> f.join() == null).count() == 1,
                "concurrent claim has exactly one reservation");
        journal.complete(serial, owner, "SPENT").get(5, TimeUnit.SECONDS);
        check(
                journal.reserve(serial, other).get().state().equals("SPENT"),
                "different owner cannot replay");
        check(!journal.resolve(serial, true).get(), "spent serial cannot be retried");
        UUID review = UUID.randomUUID(),
                interrupted = UUID.randomUUID(),
                failed = UUID.randomUUID();
        journal.reserve(review, owner).get();
        journal.complete(review, owner, "REVIEW").get();
        journal.reserve(interrupted, owner).get();
        journal.reserve(failed, owner).get();
        journal.release(failed, other).get();
        check(journal.status(failed).get() != null, "wrong owner cannot release");
        journal.release(failed, owner).get();
        check(journal.status(failed).get() == null, "known failure permits retry");
        UUID prompt = UUID.randomUUID(), confirmed = UUID.randomUUID();
        for (UUID id : List.of(prompt, confirmed)) {
            journal.reserve(id, owner).get();
            journal.start(id, owner).get();
            journal.conversion(id, owner, true).get();
        }
        check(journal.status(prompt).get().state().equals("CONFIRMING"), "Pending conversion is durably proven to have no effects");
        journal.conversion(confirmed, owner, false).get();
        check(journal.status(confirmed).get().state().equals("RUNNING"), "Confirmation fences inventory effects before delivery");
        stop(journal);
        check(journal.status(serial).isCompletedExceptionally(), "closed journal fails promptly");
        journal = new ClaimJournal();
        journal.open(file).get(5, TimeUnit.SECONDS);
        check(journal.status(prompt).get() == null, "Unanswered conversion does not lock the trial after a crash");
        check(journal.status(confirmed).get().state().equals("UNKNOWN"), "A crash after confirmation never authorizes automatic replay");
        check(
                journal.reserve(serial, owner).get().state().equals("SPENT"),
                "spent survives restart");
        check(
                journal.reserve(review, owner).get().state().equals("REVIEW"),
                "ambiguous failure survives restart");
        check(
                journal.reserve(interrupted, owner).get().state().equals("UNKNOWN"),
                "crash cannot automatically replay grant");
        check(journal.resolve(review, true).get(), "explicit staff review unlocks retry");
        check(journal.reserve(review, owner).get() == null, "reviewed serial can be claimed");
        check(journal.resolve(interrupted, false).get(), "staff can mark interrupted claim spent");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement statement = db.createStatement();
                ResultSet columns = statement.executeQuery("PRAGMA table_info(claims)")) {
            Set<String> names = new HashSet<>();
            while (columns.next()) names.add(columns.getString("name"));
            check(
                    names.equals(Set.of("serial", "owner", "state", "updated_at")),
                    "reward amounts stay exclusively in items");
        }
        stop(journal);
    }

    public record FakeItem(String id, boolean offhand) {
        public ItemStack getOriginalItem() {
            return null;
        }

        public String getId() {
            return id;
        }

        public boolean isOffhand() {
            return offhand;
        }
    }

    public record FakeAction(boolean count) {
        public boolean isCountAsItem() {
            return count;
        }
    }

    public record FakeKit(
            boolean clear, boolean armor, List<FakeItem> items, List<FakeAction> actions) {
        public boolean isClearInventory() {
            return clear;
        }

        public boolean isAutoArmor() {
            return armor;
        }

        public List<FakeItem> getItems() {
            return items;
        }

        public List<FakeAction> getClaimActions() {
            return actions;
        }
    }

    private static ItemStack output(int amount, int maximum) {
        ItemStack item = mock(ItemStack.class);
        when(item.isEmpty()).thenReturn(false);
        when(item.getAmount()).thenReturn(amount);
        when(item.getMaxStackSize()).thenReturn(maximum);
        return item;
    }

    private static void slots() throws Exception {
        Player player = mock(Player.class);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getMaxStackSize()).thenReturn(64);
        ItemStack filled = output(64, 64), one = output(1, 64), armor = output(1, 1);
        ItemStack[] storage = new ItemStack[36];
        Arrays.fill(storage, filled);
        when(inventory.getStorageContents()).thenReturn(storage);
        FakeItem diamond = new FakeItem("DIAMOND", false),
                helmet = new FakeItem("IRON_HELMET", false);
        check(
                !KitClaims.hasSpace(
                        player, new FakeKit(false, false, List.of(diamond), null), List.of(one), 0),
                "full storage rejects kit");
        storage[0] = null;
        check(
                KitClaims.hasSpace(
                        player, new FakeKit(false, false, List.of(diamond), null), List.of(one), 0),
                "consumed voucher slot accepts one item");
        check(
                !KitClaims.hasSpace(
                        player,
                        new FakeKit(false, false, List.of(diamond), null),
                        List.of(output(128, 64)),
                        0),
                "overstacked item needs two free slots");
        check(
                !KitClaims.hasSpace(
                        player,
                        new FakeKit(false, false, List.of(diamond, diamond), List.of()),
                        List.of(one, one),
                        0),
                "multiple outputs require capacity");
        check(
                KitClaims.hasSpace(
                        player,
                        new FakeKit(false, true, List.of(helmet, diamond), List.of()),
                        List.of(armor, one),
                        0),
                "empty armor saves storage");
        when(inventory.getHelmet()).thenReturn(filled);
        check(
                !KitClaims.hasSpace(
                        player,
                        new FakeKit(false, true, List.of(helmet, diamond), List.of()),
                        List.of(armor, one),
                        0),
                "occupied armor consumes storage");
        check(
                KitClaims.hasSpace(
                        player,
                        new FakeKit(
                                false,
                                true,
                                List.of(new FakeItem("IRON_HELMET", true), diamond),
                                null),
                        List.of(armor, one),
                        0),
                "occupied armor falls back to empty offhand");
        when(inventory.getItemInOffHand()).thenReturn(filled);
        check(
                !KitClaims.hasSpace(
                        player,
                        new FakeKit(
                                false,
                                true,
                                List.of(new FakeItem("IRON_HELMET", true), diamond),
                                null),
                        List.of(armor, one),
                        0),
                "occupied offhand consumes storage");
        check(
                !KitClaims.hasSpace(
                        player, new FakeKit(false, false, List.of(diamond), null), List.of(one), 1),
                "deferred mint reserves an extra slot");
        check(
                KitClaims.hasSpace(
                        player,
                        new FakeKit(true, false, List.of(diamond, diamond), List.of()),
                        List.of(one, one),
                        0),
                "clear-inventory uses empty post-clear storage");
        check(
                !KitClaims.hasSpace(
                        player,
                        new FakeKit(true, false, Collections.nCopies(40, diamond), List.of()),
                        Collections.nCopies(40, armor),
                        0),
                "clear-inventory rejects forty unstackable outputs");
        check(
                !KitClaims.hasSpace(
                        player,
                        new FakeKit(true, true, List.of(helmet), List.of()),
                        List.of(output(2, 1)),
                        0),
                "cannot create an invalid armor stack");
        check(
                KitClaims.slotsFor(128, 64) == 2
                        && KitClaims.slotsFor(65, 64) == 2
                        && KitClaims.slotsFor(40, 1) == 40,
                "exact stack splitting");
    }

    private static void inheritance() {
        LuckPerms api = mock(LuckPerms.class);
        GroupManager groups = mock(GroupManager.class);
        when(api.getGroupManager()).thenReturn(groups);
        User user = mock(User.class);
        NodeMap data = mock(NodeMap.class);
        when(user.data()).thenReturn(data);
        Group high = mock(Group.class);
        NodeMap highData = mock(NodeMap.class);
        when(high.data()).thenReturn(highData);
        when(groups.getGroup("higher")).thenReturn(high);
        try (var provider = mockStatic(LuckPermsProvider.class)) {
            provider.when(LuckPermsProvider::get).thenReturn(api);
            // Mocking inheritance nodes keeps this test independent of LuckPerms' builder registry.
            InheritanceNode own = node("strafe", false),
                    temp = node("strafe", true),
                    parent = node("higher", false);
            var context = mock(ImmutableContextSet.class);
            when(data.toCollection()).thenReturn(List.of(own));
            check(
                    RankClaims.permanent(user, "strafe", context),
                    "permanent direct rank receives fallback");
            when(data.toCollection()).thenReturn(List.of(temp));
            check(
                    !RankClaims.permanent(user, "strafe", context),
                    "temporary direct rank extends time");
            when(data.toCollection()).thenReturn(List.of(parent));
            when(highData.toCollection()).thenReturn(List.of(own));
            check(
                    RankClaims.permanent(user, "strafe", context),
                    "permanent higher rank qualifies for fallback");
            when(parent.hasExpiry()).thenReturn(true);
            check(
                    !RankClaims.permanent(user, "strafe", context),
                    "temporary higher rank is not permanent ownership");
            when(parent.hasExpiry()).thenReturn(false);
            when(highData.toCollection()).thenReturn(List.of(parent));
            check(!RankClaims.permanent(user, "strafe", context), "inheritance cycle terminates");
            when(data.toCollection()).thenReturn(List.of(own));
            when(own.getValue()).thenReturn(false);
            check(
                    !RankClaims.permanent(user, "strafe", context),
                    "negative group node does not qualify");
        }
    }

    private static void rankDurationPlaceholders() {
        var now = java.time.Instant.parse("2026-11-15T00:00:00Z");
        check(RankDurationPlaceholder.render(java.time.Instant.MAX, now).equals("§a✔ Owned"), "Permanent rank shows green ownership");
        check(RankDurationPlaceholder.render(null, now).equals("§7Not Owned"), "Missing rank has an explicit status");
        check(RankDurationPlaceholder.render(now, now).equals("§7Not Owned"), "Expired rank is not owned");
        for (var entry : Map.of(7, "§a1w", 5, "§e5d", 3, "§63d", 2, "§c2d").entrySet()) {
            check(RankDurationPlaceholder.render(now.plus(java.time.Duration.ofDays(entry.getKey())), now).equals(entry.getValue()),
                    "Duration color at " + entry.getKey() + " days");
        }
        check(RankDurationPlaceholder.render(now.plusSeconds(90061), now).equals("§c1d 1hr 1min"),
                "Countdown reuses redemption formatting with three units");
        check(RankDurationPlaceholder.render(now.plusMillis(1), now).equals("§c1s"), "Partial seconds round up");

        LuckPerms api = mock(LuckPerms.class, RETURNS_DEEP_STUBS);
        User user = mock(User.class);
        NodeMap data = mock(NodeMap.class);
        when(user.data()).thenReturn(data);
        Group higher = mock(Group.class);
        NodeMap higherData = mock(NodeMap.class);
        when(higher.data()).thenReturn(higherData);
        when(api.getGroupManager().getGroup("higher")).thenReturn(higher);
        var contexts = mock(ImmutableContextSet.class);
        var own = node("strafe+", false);
        var temporary = node("strafe+", true);
        when(temporary.getExpiry()).thenReturn(now.plusSeconds(86400));
        var parent = node("higher", true);
        when(parent.getExpiry()).thenReturn(now.plusSeconds(5 * 86400));
        try (var provider = mockStatic(LuckPermsProvider.class)) {
            provider.when(LuckPermsProvider::get).thenReturn(api);
            when(data.toCollection()).thenReturn(List.of(temporary));
            check(RankClaims.groupExpiry(user, "strafe+", contexts, now, true).equals(temporary.getExpiry()),
                    "Direct temporary rank returns its expiry");
            when(data.toCollection()).thenReturn(List.of(temporary, own));
            check(RankClaims.groupExpiry(user, "strafe+", contexts, now, true).equals(java.time.Instant.MAX),
                    "Permanent access takes precedence over temporary access");
            when(data.toCollection()).thenReturn(List.of(temporary, parent));
            when(higherData.toCollection()).thenReturn(List.of(own));
            check(RankClaims.groupExpiry(user, "strafe+", contexts, now, true).equals(parent.getExpiry()),
                    "Temporary higher rank extends access to the longest valid inheritance path");
            when(higherData.toCollection()).thenReturn(List.of(temporary));
            check(RankClaims.groupExpiry(user, "strafe+", contexts, now, true).equals(temporary.getExpiry()),
                    "Inheritance duration is limited by the earliest expiring link");
            when(data.toCollection()).thenReturn(List.of(parent));
            when(higherData.toCollection()).thenReturn(List.of(parent));
            check(RankClaims.groupExpiry(user, "strafe+", contexts, now, true) == null, "Cycles terminate without inventing ownership");
            when(data.toCollection()).thenReturn(List.of(own));
            when(own.getContexts().isSatisfiedBy(contexts)).thenReturn(false);
            check(RankClaims.groupExpiry(user, "strafe+", contexts, now, true) == null, "Other contexts do not grant ownership");
            when(data.toCollection()).thenReturn(List.of(temporary));
            when(temporary.getExpiry()).thenReturn(now);
            check(RankClaims.groupExpiry(user, "strafe+", contexts, now, true) == null, "Expired temporary nodes are ignored");
        }

        Player player = mock(Player.class);
        var teams = mock(cerberooz.cerberooz.strafeSMPCore.team.TeamService.class);
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        var expansion = new cerberooz.cerberooz.strafeSMPCore.placeholder.TeamPlaceholderExpansion(plugin, teams, null);
        try (var duration = mockStatic(RankDurationPlaceholder.class)) {
            duration.when(() -> RankDurationPlaceholder.resolve(player, "booster_plus")).thenReturn("§a✔ Owned");
            check("§a✔ Owned".equals(expansion.onRequest(player, "rank_duration_booster_plus")),
                    "Placeholder entry point preserves underscores in group names");
            duration.when(() -> RankDurationPlaceholder.resolve(player, "strafe+")).thenReturn("§e5d");
            check("§e5d".equals(expansion.onRequest(player, "rank_duration_strafe+")),
                    "Placeholder entry point supports actual plus-sign group names");
        }
    }

    private static InheritanceNode node(String group, boolean temporary) {
        InheritanceNode node = mock(InheritanceNode.class);
        when(node.getGroupName()).thenReturn(group);
        when(node.getValue()).thenReturn(true);
        when(node.hasExpiry()).thenReturn(temporary);
        var context = mock(ImmutableContextSet.class);
        when(context.isSatisfiedBy(any())).thenReturn(true);
        when(node.getContexts()).thenReturn(context);
        return node;
    }

    private static void permissionTrials() {
        var config = new org.bukkit.configuration.file.YamlConfiguration();
        check(ClaimSettings.grantType(config) == ClaimSettings.GrantType.RANK, "Old rank configurations keep group grants");
        config.set("grant-type", "permission");
        check(ClaimSettings.grantType(config) == ClaimSettings.GrantType.PERMISSION, "Permission grant mode loads");
        config.set("grant-type", "invalid");
        rejects(() -> ClaimSettings.grantType(config));
        config.set("grant-type", null);
        config.set("group", "enderchest");
        config.set("material", "PAPER");
        config.set("custom-model-data", 30);
        config.set("name", "Custom title");
        check(ClaimSettings.migrateEnderchest("enderchest", config), "Legacy Enderchest trial migrates");
        check(config.getString("permission").equals("essentials.enderchest") && !config.contains("group"), "Migration changes grant to essentials.enderchest");
        check(config.getInt("custom-model-data") == 30 && config.getString("material").equals("PAPER") && config.getString("name").equals("Custom title"), "Migration preserves customized appearance");
        check(!ClaimSettings.migrateEnderchest("enderchest", config), "Migration is idempotent");
        config.set("grant-type", "rank");
        config.set("group", "enderchest");
        check(!ClaimSettings.migrateEnderchest("enderchest", config), "Explicit group grant selection is preserved");

        var user = mock(User.class, RETURNS_DEEP_STUBS);
        var options = mock(net.luckperms.api.query.QueryOptions.class);
        var context = mock(ImmutableContextSet.class);
        when(options.context()).thenReturn(context);
        var permissions = mock(net.luckperms.api.cacheddata.CachedPermissionData.class);
        when(user.getCachedData().getPermissionData(options)).thenReturn(permissions);
        var result = mock(net.luckperms.api.cacheddata.Result.class);
        when(permissions.queryPermission("essentials.enderchest")).thenReturn(result);
        var permission = mock(net.luckperms.api.node.types.PermissionNode.class);
        when(result.node()).thenReturn(permission);
        when(result.result()).thenReturn(net.luckperms.api.util.Tristate.TRUE);
        when(permission.getValue()).thenReturn(true);
        var origin = mock(net.luckperms.api.node.metadata.types.InheritanceOriginMetadata.class);
        when(permission.getMetadata(net.luckperms.api.node.metadata.types.InheritanceOriginMetadata.KEY)).thenReturn(Optional.of(origin));
        when(origin.getDataType()).thenReturn(net.luckperms.api.model.data.DataType.NORMAL);
        var userId = user.getIdentifier();
        when(origin.getOrigin()).thenReturn(userId);
        check(RankClaims.permanentPermission(user, "essentials.enderchest", options), "Permanent direct permission keeps its voucher");
        var now = java.time.Instant.parse("2026-11-15T00:00:00Z");
        var expiry = now.plusSeconds(5 * 86400L);
        when(permission.hasExpiry()).thenReturn(true);
        when(permission.getExpiry()).thenReturn(expiry);
        check(expiry.equals(RankClaims.permissionExpiry(user, "essentials.enderchest", options, now, true)),
                "Permission countdown uses the expiry of the effective LuckPerms grant");
        check(RankClaims.permissionExpiry(user, "essentials.enderchest", options, expiry, true) == null,
                "Expired cached permissions do not display a countdown");
        check(!RankClaims.permanentPermission(user, "essentials.enderchest", options), "Temporary permission can gain more time");
        when(permission.hasExpiry()).thenReturn(false);
        when(result.result()).thenReturn(net.luckperms.api.util.Tristate.FALSE);
        check(!RankClaims.permanentPermission(user, "essentials.enderchest", options), "Denied permission is not permanent access");
        when(result.result()).thenReturn(net.luckperms.api.util.Tristate.TRUE);
        when(origin.getDataType()).thenReturn(net.luckperms.api.model.data.DataType.TRANSIENT);
        check(!RankClaims.permanentPermission(user, "essentials.enderchest", options), "Session-only grants are not permanent");
        when(origin.getDataType()).thenReturn(net.luckperms.api.model.data.DataType.NORMAL);
        var groupId = mock(net.luckperms.api.model.PermissionHolder.Identifier.class);
        when(groupId.getName()).thenReturn("higher");
        when(origin.getOrigin()).thenReturn(groupId);
        var parent = node("higher", false);
        when(user.data().toCollection()).thenReturn(List.of(parent));
        var api = mock(LuckPerms.class);
        try (var provider = mockStatic(LuckPermsProvider.class)) {
            provider.when(LuckPermsProvider::get).thenReturn(api);
            check(RankClaims.permanentPermission(user, "essentials.enderchest", options), "Permanent inherited access keeps its voucher");
            when(parent.hasExpiry()).thenReturn(true);
            when(parent.getExpiry()).thenReturn(expiry);
            check(!RankClaims.permanentPermission(user, "essentials.enderchest", options), "A permanent permission through a temporary rank is temporary access");
            check(expiry.equals(RankClaims.permissionExpiry(user, "essentials.enderchest", options, now, true)),
                    "A permanent permission from a temporary group shows the group's expiry");
            when(permission.hasExpiry()).thenReturn(true);
            var shorterExpiry = expiry.minusSeconds(86400);
            when(permission.getExpiry()).thenReturn(shorterExpiry);
            check(shorterExpiry.equals(RankClaims.permissionExpiry(user, "essentials.enderchest", options, now, true)),
                    "An inherited countdown stops when the permission itself expires sooner");
            when(permission.hasExpiry()).thenReturn(false);
            when(parent.hasExpiry()).thenReturn(false);
            when(parent.getContexts().isSatisfiedBy(context)).thenReturn(false);
            check(!RankClaims.permanentPermission(user, "essentials.enderchest", options), "Wrong-context inheritance cannot prove permanent access");
        }

        Player player = mock(Player.class);
        UUID playerId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(playerId);
        when(user.getQueryOptions()).thenReturn(options);
        when(origin.getOrigin()).thenReturn(userId);
        var providerApi = mock(LuckPerms.class, RETURNS_DEEP_STUBS);
        when(providerApi.getUserManager().getUser(playerId)).thenReturn(user);
        var plugins = mock(org.bukkit.plugin.PluginManager.class);
        var luckPermsPlugin = mock(org.bukkit.plugin.Plugin.class);
        when(plugins.getPlugin("LuckPerms")).thenReturn(luckPermsPlugin);
        when(luckPermsPlugin.isEnabled()).thenReturn(true);
        var expansion = new cerberooz.cerberooz.strafeSMPCore.placeholder.TeamPlaceholderExpansion(null, null, null);
        String placeholder = "permission_duration_essentials.enderchest";
        try (var provider = mockStatic(LuckPermsProvider.class); var bukkit = mockStatic(org.bukkit.Bukkit.class)) {
            provider.when(LuckPermsProvider::get).thenReturn(providerApi);
            bukkit.when(org.bukkit.Bukkit::getPluginManager).thenReturn(plugins);
            check("§a✔ Owned".equals(expansion.onRequest(player, placeholder)), "Permission node with dots resolves to permanent ownership");
            when(permission.hasExpiry()).thenReturn(true);
            when(permission.getExpiry()).thenReturn(java.time.Instant.now().plusSeconds(2 * 3600 + 40));
            check(expansion.onRequest(player, placeholder).startsWith("§c2hrs"), "Effective temporary permissions show the colored redemption countdown");
            when(result.result()).thenReturn(net.luckperms.api.util.Tristate.FALSE);
            check("§7Not Owned".equals(expansion.onRequest(player, placeholder)), "A LuckPerms denial takes precedence in the placeholder");
        }
    }
}
