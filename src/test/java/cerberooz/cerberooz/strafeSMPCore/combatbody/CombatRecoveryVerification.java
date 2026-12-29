package cerberooz.cerberooz.strafeSMPCore.combatbody;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import static org.mockito.Mockito.*;

/** Exercises reconnect settlement without a live server or real player inventory. */
final class CombatRecoveryVerification {
    private static int checks;

    static int run() throws Exception {
        for (String phase : List.of("DEAD", "APPLIED_DEAD")) confirmedDeath(phase);
        failedCheckpoint();
        for (String phase : List.of("REVIEW", "DROP_STARTED")) uncertainDeath(phase);
        survivingInventoryMismatch();
        inventoryChangesDuringCheckpoint();
        alreadySettled();
        return checks;
    }

    private static final class Fixture implements AutoCloseable {
        final CombatBodies bodies = mock(CombatBodies.class, CALLS_REAL_METHODS);
        final StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        final CombatBodyStore store = mock(CombatBodyStore.class);
        final Player player = mock(Player.class);
        final PlayerInventory inventory = mock(PlayerInventory.class);
        final PersistentDataContainer data = mock(PersistentDataContainer.class);
        final CombatBodyRecord record = new CombatBodyRecord();
        final NamespacedKey generation = new NamespacedKey("strafesmpcore", "combat_body_generation");
        final NamespacedKey settled = new NamespacedKey("strafesmpcore", "combat_body_settled");
        final Map<UUID, CombatBodyRecord> records = new HashMap<>();
        final CompletableFuture<Void> checkpoint = new CompletableFuture<>();
        final org.mockito.MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);

        Fixture(String phase) throws Exception {
            record.player = UUID.randomUUID();
            record.generation = UUID.randomUUID();
            record.world = UUID.randomUUID();
            record.phase = phase;
            record.originalFingerprint = "different-inventory";
            records.put(record.player, record);
            set("plugin", plugin);
            set("store", store);
            set("ready", true);
            set("records", records);
            set("active", new HashMap<>());
            set("restoring", new HashMap<>());
            set("waiting", new HashMap<>());
            set("suppressDeaths", new HashSet<>());
            set("generationKey", generation);
            set("settledKey", settled);
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(mock(Logger.class));
            when(player.getUniqueId()).thenReturn(record.player);
            when(player.isOnline()).thenReturn(true);
            when(player.getInventory()).thenReturn(inventory);
            when(player.getPersistentDataContainer()).thenReturn(data);
            when(inventory.getContents()).thenReturn(new ItemStack[41]);
            when(store.save(any())).thenReturn(checkpoint);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(() -> Bukkit.getPlayer(record.player)).thenReturn(player);
        }

        void set(String name, Object value) throws Exception {
            var field = CombatBodies.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(bodies, value);
        }

        void restore() throws Exception {
            var method = CombatBodies.class.getDeclaredMethod("restorePlayer", Player.class);
            method.setAccessible(true);
            method.invoke(bodies, player);
        }

        public void close() { bukkit.close(); }
    }

    private static void confirmedDeath(String phase) throws Exception {
        try (var f = new Fixture(phase)) {
            // Neither an already emptied inventory nor plugin-mutated item metadata
            // needs to deserialize the old snapshot after loot delivery was confirmed.
            f.record.originalItems = "invalid-old-snapshot";
            f.restore();
            verify(f.inventory, never()).clear();
            verify(f.player, never()).setHealth(anyDouble());
            check(f.record.phase.equals("APPLIED_DEAD"), phase + " checkpoints before touching inventory");
            f.checkpoint.complete(null);
            verify(f.inventory).clear();
            verify(f.inventory, never()).getContents();
            verify(f.inventory, never()).setArmorContents(any());
            verify(f.player).setLevel(0);
            verify(f.player).setExp(0);
            verify(f.player).setTotalExperience(0);
            verify(f.player).setHealth(0);
            verify(f.player, never()).kick(any(net.kyori.adventure.text.Component.class));
            verify(f.data).set(f.settled, PersistentDataType.STRING, f.record.generation.toString());
            verify(f.plugin).resumeAfterCombatRecovery(f.player);
            check(true, phase + " consumes remaining inventory and XP, applies death and marks the receipt settled");
        }
    }

    private static void failedCheckpoint() throws Exception {
        try (var f = new Fixture("DEAD")) {
            f.restore();
            f.checkpoint.completeExceptionally(new IllegalStateException("storage unavailable"));
            verify(f.inventory, never()).clear();
            verify(f.player, never()).setHealth(anyDouble());
            verify(f.data, never()).set(eq(f.settled), eq(PersistentDataType.STRING), anyString());
            check(f.record.phase.equals("DEAD"), "failed death checkpoint retains inventory and the original receipt");
        }
    }

    private static void uncertainDeath(String phase) throws Exception {
        try (var f = new Fixture(phase)) {
            f.restore();
            verify(f.player).kick(any(net.kyori.adventure.text.Component.class));
            verifyNoInteractions(f.store, f.inventory);
            check(true, phase + " remains blocked for staff rather than assuming loot was delivered");
        }
    }

    private static void survivingInventoryMismatch() throws Exception {
        for (String phase : List.of("ACTIVE", "EXPIRED", "APPLIED_ALIVE")) {
            try (var f = new Fixture(phase); var items = mockStatic(ItemStack.class)) {
                items.when(() -> ItemStack.serializeItemsAsBytes(any(ItemStack[].class))).thenReturn(new byte[]{1});
                f.restore();
                verify(f.player).kick(any(net.kyori.adventure.text.Component.class));
                verifyNoInteractions(f.store);
                verify(f.inventory, never()).clear();
                check(true, phase + " still requires the original inventory before restoring survival state");
            }
        }
    }

    private static void inventoryChangesDuringCheckpoint() throws Exception {
        try (var f = new Fixture("EXPIRED"); var items = mockStatic(ItemStack.class)) {
            byte[] original = new byte[]{1};
            f.record.originalFingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
            items.when(() -> ItemStack.serializeItemsAsBytes(any(ItemStack[].class)))
                    .thenReturn(original, new byte[]{2});
            f.restore();
            verify(f.player, never()).kick(any(net.kyori.adventure.text.Component.class));
            f.checkpoint.complete(null);
            verify(f.player).kick(any(net.kyori.adventure.text.Component.class));
            verify(f.inventory, never()).setArmorContents(any());
            verify(f.inventory, never()).clear();
            check(true, "survival rechecks inventory after the asynchronous checkpoint");
        }
    }

    private static void alreadySettled() throws Exception {
        try (var f = new Fixture("APPLIED_DEAD")) {
            when(f.data.get(f.settled, PersistentDataType.STRING)).thenReturn(f.record.generation.toString());
            f.restore();
            verifyNoInteractions(f.inventory);
            verify(f.player, never()).setHealth(anyDouble());
            check(f.records.isEmpty() && f.record.phase.equals("COMPLETE"),
                    "an already settled death is retired without killing or clearing the player again");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
