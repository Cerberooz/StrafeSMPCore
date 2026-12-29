package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsStore;
import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.mockito.MockedStatic;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real SQLite transactions with controlled main-thread and Vault boundaries. */
public final class TeamRankVerification {
    public static void run() throws Exception {
        defaultsAndStorage();
        successfulPurchaseAndRetry();
        refusedPurchases();
        ambiguousPayment();
        administrativeTierChanges();
        administrativeMembershipChanges();
        anvilIsolation();
        System.out.println("Team ranks verified: limits, variable storage, single charge, SQL retry, refusals, ambiguous payment and anvil isolation");
    }

    private static void defaultsAndStorage() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        int[] members = {6,7,8,9,10}, warps = {0,1,2,3,4}, rows = {3,4,5,6,6};
        double[] prices = {0,5000,10000,100000,500000};
        for (TeamRank rank : TeamRank.values()) {
            require(rank.members(config) == members[rank.ordinal()] && rank.warps(config) == warps[rank.ordinal()]
                && rank.rows(config) == rows[rank.ordinal()] && rank.price(config) == prices[rank.ordinal()], "Exact rank defaults");
            require(rank.icon().name().endsWith("NAUTILUS_ARMOR"), "Native armor icon exists");
        }
        var bundled = YamlConfiguration.loadConfiguration(new java.io.File("src/main/resources/config.yml"));
        for (TeamRank rank : TeamRank.values()) require(rank.rows(bundled) == rows[rank.ordinal()], "Bundled storage capacity matches the tier defaults");
        var yaml = new org.yaml.snakeyaml.Yaml();
        String template = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/config.yml"));
        var source = (org.yaml.snakeyaml.nodes.MappingNode) yaml.compose(new java.io.StringReader(template));
        var upgrade = cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.class.getDeclaredMethod("upgradeTeamStorageDefaults",
                org.yaml.snakeyaml.nodes.MappingNode.class, org.yaml.snakeyaml.nodes.MappingNode.class);
        upgrade.setAccessible(true);
        YamlConfiguration legacy = new YamlConfiguration();
        for (TeamRank rank : TeamRank.values()) legacy.set("teams.ranks." + rank.key() + ".enderchest-rows", rank.ordinal() + 1);
        var old = (org.yaml.snakeyaml.nodes.MappingNode) yaml.compose(new java.io.StringReader(legacy.saveToString()));
        require((int) upgrade.invoke(null, old, source) == 5, "Existing default chest capacities are upgraded");
        var upgradedText = new java.io.StringWriter(); yaml.serialize(old, upgradedText);
        var upgraded = new YamlConfiguration(); upgraded.loadFromString(upgradedText.toString());
        for (TeamRank rank : TeamRank.values()) require(rank.rows(upgraded) == rows[rank.ordinal()], "Updated capacity applies to " + rank.display());
        require((int) upgrade.invoke(null, old, source) == 0, "Storage default upgrade is idempotent");
        legacy.set("teams.ranks.iron.enderchest-rows", 6);
        var custom = (org.yaml.snakeyaml.nodes.MappingNode) yaml.compose(new java.io.StringReader(legacy.saveToString()));
        require((int) upgrade.invoke(null, custom, source) == 0, "Custom capacity progressions are preserved");
        config.set("teams.ranks.copper.members", 12); config.set("teams.ranks.copper.warps", 3);
        config.set("teams.ranks.copper.enderchest-rows", 2);
        require(TeamRank.COPPER.members(config) == 12 && TeamRank.COPPER.warps(config) == 3 && TeamRank.COPPER.rows(config) == 2, "Configurable per-rank capacities");
        config.set("teams.ranks.iron.cost", Double.NaN);
        require(TeamRank.IRON.price(config) == 5000, "Invalid price cannot permit a NaN payment");
        try (Fixture f = new Fixture()) {
            ItemStack valuable = mock(ItemStack.class);
            when(valuable.clone()).thenReturn(valuable); when(valuable.getType()).thenReturn(mock(Material.class));
            ItemStack[] contents = new ItemStack[27]; contents[26] = valuable;
            f.team.setStorage(contents);
            Method resize = TeamService.class.getDeclaredMethod("resizeStorage", Team.class); resize.setAccessible(true);
            resize.invoke(f.service, f.team);
            require(f.team.storage().length == 27 && f.team.storage()[26] == valuable, "Lower rank/config must never truncate occupied slots");
            f.team.setStorage(new ItemStack[27]); resize.invoke(f.service, f.team);
            require(f.team.storage().length == 27, "Empty base-tier chest starts at three rows");
            f.team.setRank(TeamRank.NETHERITE); resize.invoke(f.service, f.team);
            require(f.team.storage().length == 54, "Top tier is capped at six rows");
            Method encode = TeamService.class.getDeclaredMethod("encodeItems", ItemStack[].class); encode.setAccessible(true);
            Method decode = TeamService.class.getDeclaredMethod("decodeItems", String.class); decode.setAccessible(true);
            for (int size : new int[] {9,18,27,36,45,54}) {
                String saved = (String) encode.invoke(null, (Object) new ItemStack[size]);
                require(((ItemStack[]) decode.invoke(null, saved)).length == size, "Storage/recovery format preserves " + size + " slots");
            }
        }
    }

    private static void successfulPurchaseAndRetry() throws Exception {
        try (Fixture f = new Fixture()) {
            CompletableFuture<Void> purchase = f.service.upgradeRank(f.buyer, f.team, TeamRank.IRON);
            fails(f.service.upgradeRank(f.buyer, f.team, TeamRank.IRON), "pending");
            require(f.jobs.size() == 1, "Double click cannot enqueue a second purchase");
            f.sql();
            verify(f.economy, times(1)).withdraw(f.buyer, 5000);
            require(f.status().equals("CHARGING") && f.team.rank() == TeamRank.COPPER, "Journal is durable before rank grant");
            f.results.removeFirst().completeExceptionally(new SQLException("offline")); f.jobs.removeFirst(); f.main();
            require(!purchase.isDone() && f.delayed.size() == 1, "Paid SQL failure retries without discarding the purchase");
            f.delayed.removeFirst().run(); f.sql(); purchase.join();
            require(f.team.rank() == TeamRank.IRON && f.team.storage().length == 36 && f.status().equals("COMPLETED"), "Payment atomically unlocks rank then expands chest");
            verify(f.economy, times(1)).withdraw(f.buyer, 5000);
            require(!f.service.rosterChangePending(f.team), "Successful purchase releases its guard");
        }
    }

    private static void refusedPurchases() throws Exception {
        try (Fixture f = new Fixture()) {
            Player outsider = mock(Player.class); when(outsider.getUniqueId()).thenReturn(UUID.randomUUID());
            fails(f.service.upgradeRank(outsider, f.team, TeamRank.IRON), "owner");
            fails(f.service.upgradeRank(f.buyer, f.team, TeamRank.GOLD), "previous");
            when(f.economy.balance(f.buyer)).thenReturn(1d);
            fails(f.service.upgradeRank(f.buyer, f.team, TeamRank.IRON), "money");
            require(f.jobs.isEmpty(), "Permission/sequence/balance failures never enqueue SQL");
            when(f.economy.balance(f.buyer)).thenReturn(5_000_000d);
            when(f.economy.withdraw(f.buyer, 5000)).thenReturn(false);
            var declined = f.service.upgradeRank(f.buyer, f.team, TeamRank.IRON); f.sql();
            fails(declined, "declined"); f.sql();
            require(f.team.rank() == TeamRank.COPPER && f.status().equals("CANCELLED"), "Declined payment never grants a rank");
        }
        try (Fixture f = new Fixture()) {
            var offline = f.service.upgradeRank(f.buyer, f.team, TeamRank.IRON);
            when(f.buyer.isOnline()).thenReturn(false); f.sql(); fails(offline, "cancelled"); f.sql();
            verify(f.economy, never()).withdraw(any(), anyDouble());
            require(f.status().equals("CANCELLED"), "Disconnect before charging cancels safely");
        }
    }

    private static void ambiguousPayment() throws Exception {
        try (Fixture f = new Fixture()) {
            when(f.economy.withdraw(f.buyer, 5000)).thenThrow(new IllegalStateException("ambiguous"));
            var purchase = f.service.upgradeRank(f.buyer, f.team, TeamRank.IRON); f.sql();
            require(purchase.isCompletedExceptionally() && f.status().equals("CHARGING"), "Unknown economy result retains the durable guard");
            var retry = f.service.upgradeRank(f.buyer, f.team, TeamRank.IRON); f.sql(); fails(retry, "staff review");
            verify(f.economy, times(1)).withdraw(f.buyer, 5000);
            require(f.team.rank() == TeamRank.COPPER, "Ambiguous charge cannot silently grant or recharge");
        }
    }

    private static void administrativeTierChanges() throws Exception {
        try (Fixture f = new Fixture()) {
            var grant = f.service.adminSetTier(f.team, TeamRank.NETHERITE);
            fails(f.service.adminSetTier(f.team, TeamRank.GOLD), "change-pending");
            require(f.team.rank() == TeamRank.COPPER, "Admin grant waits for durable persistence");
            f.sql(); grant.join();
            require(f.team.rank() == TeamRank.NETHERITE && f.team.storage().length == 54, "Admin can skip tiers and expand storage");
            try (var query = f.connection.createStatement(); var rows = query.executeQuery("SELECT team_rank FROM teams")) {
                require(rows.next() && rows.getString(1).equals("NETHERITE"), "Admin tier survives reload");
            }
            ItemStack valuable = mock(ItemStack.class);
            when(valuable.clone()).thenReturn(valuable); when(valuable.getType()).thenReturn(mock(Material.class));
            ItemStack[] contents = new ItemStack[54]; contents[53] = valuable; f.team.setStorage(contents);
            var downgrade = f.service.adminSetTier(f.team, TeamRank.COPPER); f.sql(); downgrade.join();
            require(f.team.rank() == TeamRank.COPPER && f.team.storage()[53] == valuable, "Admin downgrade preserves occupied overflow");
            verifyNoInteractions(f.economy);
            require(!f.service.rosterChangePending(f.team), "Admin tier clears mutation guard");
            try (var sql = f.connection.createStatement()) {
                sql.execute("INSERT INTO team_rank_purchases(team_id,status) VALUES('" + f.team.id() + "','CHARGING')");
            }
            var blocked = f.service.adminSetTier(f.team, TeamRank.IRON); f.sql(); fails(blocked, "purchase-pending");
            require(f.team.rank() == TeamRank.COPPER && !f.service.rosterChangePending(f.team), "Unresolved purchase blocks admin grant and releases guard");
            try (var sql = f.connection.createStatement()) { sql.execute("UPDATE team_rank_purchases SET status='CANCELLED'"); }
            var retry = f.service.adminSetTier(f.team, TeamRank.IRON); f.sql(); retry.join();
            require(f.team.rank() == TeamRank.IRON, "Resolved purchase allows admin tier assignment");
        }
    }

    private static void administrativeMembershipChanges() throws Exception {
        try (Fixture f = new Fixture()) {
            f.plugin.getConfig().set("teams.ranks.copper.members", 1);
            UUID member = UUID.randomUUID();
            var add = f.service.forceJoin(member, f.team);
            fails(f.service.forceJoin(member, f.team), "already");
            require(f.service.byPlayer(member) == null, "Forced add waits for commit");
            f.sql(); require(add.join() == f.team, "Forced add returns selected team");
            require(f.service.byPlayer(member) == f.team && f.team.role(member) == Team.Role.MEMBER && f.team.members().size() == 2,
                "Forced add bypasses cap and invitations and updates live membership");
            fails(f.service.forceJoin(member, f.team), "already");
            var removeOwner = f.service.adminRemovePlayer(f.team.owner(), false);
            f.sql(); var outcome = removeOwner.join();
            require(outcome.ownershipTransferred() && !outcome.teamDeleted() && f.team.owner().equals(member)
                && f.team.role(member) == Team.Role.OWNER, "Admin owner removal transfers ownership instead of disbanding");
            var last = f.service.adminRemovePlayer(member, false); f.sql(); fails(last, "last-member");
            require(f.service.byPlayer(member) == f.team && f.team.members().size() == 1 && !f.service.membershipChangePending(member),
                "Last-member refusal rolls back and releases removal guard");
            var confirmed = f.service.adminRemovePlayer(member, true); f.sql();
            require(confirmed.join().teamDeleted() && f.service.byId(f.team.id()) == null && f.service.byPlayer(member) == null,
                "Explicit confirmation deletes empty team and live indexes");
            try (var sql = f.connection.createStatement(); var rows = sql.executeQuery("SELECT COUNT(*) FROM team_members")) {
                require(rows.next() && rows.getInt(1) == 0, "Disband cascades persisted memberships");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void anvilIsolation() throws Exception {
        try (Fixture f = new Fixture()) {
            TeamTextInput input = new TeamTextInput(f.plugin);
            AnvilView view = mock(AnvilView.class); AnvilInventory top = mock(AnvilInventory.class);
            when(view.getTopInventory()).thenReturn(top); when(view.getRenameText()).thenReturn("New Name");
            when(f.buyer.getOpenInventory()).thenReturn(view);
            List<String> submitted = new ArrayList<>();
            Class<?> type = Class.forName(TeamTextInput.class.getName() + "$Input");
            Constructor<?> ctor = type.getDeclaredConstructors()[0]; ctor.setAccessible(true);
            Object session = ctor.newInstance(f.buyer, view, (Consumer<String>) submitted::add, (Runnable) () -> {}, new AtomicBoolean());
            Field sessions = TeamTextInput.class.getDeclaredField("inputs"); sessions.setAccessible(true);
            ((Map<UUID,Object>) sessions.get(input)).put(f.buyer.getUniqueId(), session);
            for (int slot : new int[] {0,1,3,10,36,-999}) {
                InventoryClickEvent event = click(f.buyer, view, slot, true, false);
                input.click(event); verify(event).setCancelled(true);
            }
            InventoryClickEvent shift = click(f.buyer, view, 2, true, true);
            input.click(shift); verify(shift).setCancelled(true); require(f.main.isEmpty(), "Shift click cannot submit or extract paper");
            InventoryDragEvent drag = mock(InventoryDragEvent.class);
            when(drag.getWhoClicked()).thenReturn(f.buyer); when(drag.getView()).thenReturn(view);
            input.drag(drag); verify(drag).setCancelled(true);
            InventoryClickEvent first = click(f.buyer, view, 2, true, false);
            input.click(first); input.click(first);
            verify(first, times(2)).setCancelled(true);
            require(f.main.size() == 1 && submitted.isEmpty(), "Submission is deferred once; the session still blocks transfers");
            f.main();
            require(submitted.equals(List.of("New Name")), "Anvil returns text exactly once");
            verify(top).clear(); verify(f.buyer).closeInventory();
            require(((Map<?,?>) sessions.get(input)).isEmpty(), "Anvil session cannot linger after submission");
        }
    }

    private static InventoryClickEvent click(Player player, InventoryView view, int slot, boolean left, boolean shift) {
        InventoryClickEvent event = mock(InventoryClickEvent.class);
        when(event.getWhoClicked()).thenReturn(player); when(event.getView()).thenReturn(view);
        when(event.getRawSlot()).thenReturn(slot); when(event.isLeftClick()).thenReturn(left); when(event.isShiftClick()).thenReturn(shift);
        return event;
    }
    private static void fails(CompletableFuture<?> future, String text) {
        try { future.join(); throw new AssertionError("Expected failure: " + text); }
        catch (CompletionException error) {
            Throwable root = error; while (root.getCause() != null) root = root.getCause();
            require(root.getMessage().contains(text), "Expected " + text + ", got " + root);
        }
    }
    private static void require(boolean success, String reason) { if (!success) throw new AssertionError(reason); }

    private static final class Fixture implements AutoCloseable {
        final StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        final Database database = mock(Database.class);
        final TeamEconomy economy = mock(TeamEconomy.class);
        final MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
        final MockedStatic<TeamEconomy> economies = mockStatic(TeamEconomy.class);
        final Team team = new Team(UUID.randomUUID(), "Alpha", "ALP", UUID.randomUUID(), 1000, 0, 0, false);
        final Player buyer = mock(Player.class);
        final List<Database.SqlTask<?>> jobs = new ArrayList<>();
        final List<CompletableFuture<Object>> results = new ArrayList<>();
        final List<Runnable> main = new ArrayList<>(), delayed = new ArrayList<>();
        final Connection connection;
        final TeamService service;
        @SuppressWarnings("unchecked") Fixture() throws Exception {
            connection = DriverManager.getConnection("jdbc:sqlite::memory:");
            try (Statement sql = connection.createStatement()) {
                sql.execute("PRAGMA foreign_keys=ON");
                sql.execute("CREATE TABLE teams(id TEXT PRIMARY KEY,name TEXT,owner_uuid TEXT,team_rank TEXT)");
                sql.execute("CREATE TABLE team_members(player_uuid TEXT PRIMARY KEY,team_id TEXT REFERENCES teams(id) ON DELETE CASCADE,role TEXT,joined_at BIGINT)");
                sql.execute("CREATE TABLE team_rank_purchases(team_id TEXT PRIMARY KEY,purchase_id TEXT UNIQUE,actor_uuid TEXT,rank_from TEXT,rank_to TEXT,amount REAL,provider TEXT,status TEXT,created_at BIGINT)");
                sql.execute("INSERT INTO teams VALUES('" + team.id() + "','Alpha','" + team.owner() + "','COPPER')");
                sql.execute("INSERT INTO team_members VALUES('" + team.owner() + "','" + team.id() + "','OWNER',0)");
            }
            YamlConfiguration config = new YamlConfiguration();
            when(plugin.getConfig()).thenReturn(config); when(plugin.getLogger()).thenReturn(mock(Logger.class)); when(plugin.isEnabled()).thenReturn(true);
            when(database.points()).thenReturn(mock(PointsStore.class));
            when(database.submit(any())).thenAnswer(invocation -> {
                jobs.add(invocation.getArgument(0)); CompletableFuture<Object> result = new CompletableFuture<>(); results.add(result); return result;
            });
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> { main.add(invocation.getArgument(1)); return null; });
            when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), anyLong())).thenAnswer(invocation -> { delayed.add(invocation.getArgument(1)); return null; });
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler); bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            economies.when(() -> TeamEconomy.resolve(config)).thenReturn(economy);
            when(economy.name()).thenReturn("Essentials"); when(economy.balance(buyer)).thenReturn(5_000_000d); when(economy.withdraw(buyer, 5000)).thenReturn(true);
            when(buyer.getUniqueId()).thenReturn(team.owner()); when(buyer.isOnline()).thenReturn(true);
            service = new TeamService(plugin, database, mock(BlacklistWordsConfig.class));
            Field teams = TeamService.class.getDeclaredField("teams"); teams.setAccessible(true);
            ((Map<UUID,Team>) teams.get(service)).put(team.id(), team);
            Field members = TeamService.class.getDeclaredField("byPlayer"); members.setAccessible(true);
            ((Map<UUID,Team>) members.get(service)).put(team.owner(), team);
        }
        void sql() throws Exception {
            var job = jobs.removeFirst(); var result = results.removeFirst();
            Object value = null; Throwable failure = null;
            try { value = job.run(connection); } catch (Throwable error) { failure = error; }
            connection.setAutoCommit(true);
            if (failure == null) result.complete(value); else result.completeExceptionally(failure);
            main();
        }
        void main() { while (!main.isEmpty()) main.removeFirst().run(); }
        String status() throws Exception { try (var sql = connection.createStatement(); var rows = sql.executeQuery("SELECT status FROM team_rank_purchases")) { return rows.next() ? rows.getString(1) : "none"; } }
        @Override public void close() throws Exception { economies.close(); bukkit.close(); connection.close(); }
    }
}
