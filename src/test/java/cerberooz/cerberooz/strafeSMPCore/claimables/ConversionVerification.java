package cerberooz.cerberooz.strafeSMPCore.claimables;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.*;
import static org.mockito.Mockito.*;

final class ConversionVerification {
    static int run() throws Exception {
        for (boolean accepted : List.of(false, true)) {
            Claimables claims = mock(Claimables.class, CALLS_REAL_METHODS);
            StrafeSMPCore plugin = mock(StrafeSMPCore.class);
            BattleService battles = mock(BattleService.class);
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getBattles()).thenReturn(battles);
            Player player = mock(Player.class), stranger = mock(Player.class);
            UUID owner = UUID.randomUUID();
            when(player.getUniqueId()).thenReturn(owner);
            when(player.isOnline()).thenReturn(true);
            when(player.hasPermission("strafesmpcore.claimables.redeem")).thenReturn(true);
            when(battles.canClaimInventory(player)).thenReturn(true);
            PlayerInventory inventory = mock(PlayerInventory.class);
            when(player.getInventory()).thenReturn(inventory);
            when(inventory.getSize()).thenReturn(9);
            ItemStack original = mock(ItemStack.class), voucher = mock(ItemStack.class);
            when(original.clone()).thenReturn(original);
            when(original.getAmount()).thenReturn(1);
            when(inventory.getItem(EquipmentSlot.HAND)).thenReturn(original);
            when(inventory.getItem(0)).thenReturn(original);
            when(voucher.effectiveName()).thenReturn(Component.text("STRAFE Voucher"));
            ClaimToken token = new ClaimToken(UUID.randomUUID(), ClaimToken.Kind.RANK, "strafe", 604800);
            ClaimItems items = mock(ClaimItems.class);
            when(items.read(original)).thenReturn(token);
            ClaimSettings settings = mock(ClaimSettings.class);
            when(settings.enabled()).thenReturn(true);
            when(settings.ranks()).thenReturn(Map.of("strafe", new ClaimSettings.Rank("strafe", ClaimSettings.GrantType.RANK,
                    "strafe", "<aqua>STRAFE", "strafe", null, null, TrialMessage.DEFAULT)));
            ClaimJournal journal = mock(ClaimJournal.class);
            CompletableFuture<Void> fence = new CompletableFuture<>();
            when(journal.conversion(token.serial(), owner, false)).thenReturn(fence);
            when(journal.complete(token.serial(), owner, "SPENT")).thenReturn(CompletableFuture.completedFuture(null));
            when(journal.releaseAfterNoEffect(token.serial(), owner)).thenReturn(CompletableFuture.completedFuture(null));
            Class<?> type = Class.forName(Claimables.class.getName() + "$Session");
            var constructor = type.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            Object session = constructor.newInstance(player, EquipmentSlot.HAND, token, original, settings);
            set(type, session, "awaitingConversion", true);
            set(type, session, "confirmedNoEffect", true);
            set(type, session, "conversionVoucher", voucher);
            ClaimWorkQueue work = new ClaimWorkQueue();
            set(Claimables.class, claims, "plugin", plugin);
            set(Claimables.class, claims, "items", items);
            set(Claimables.class, claims, "journal", journal);
            set(Claimables.class, claims, "settings", settings);
            set(Claimables.class, claims, "pending", new HashMap<>(Map.of(owner, session)));
            set(Claimables.class, claims, "active", new HashMap<>(Map.of(token.serial(), session)));
            set(Claimables.class, claims, "busySerials", new HashSet<>(Set.of(token.serial())));
            set(Claimables.class, claims, "work", work);
            var decide = Claimables.class.getDeclaredMethod("decideConversion", type, Player.class, boolean.class);
            decide.setAccessible(true);
            try (var bukkit = mockStatic(Bukkit.class)) {
                bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
                bukkit.when(() -> Bukkit.getPlayer(owner)).thenReturn(player);
                decide.invoke(claims, session, stranger, true);
                verifyNoInteractions(journal);
                decide.invoke(claims, session, player, accepted);
                decide.invoke(claims, session, player, !accepted);
                verify(inventory, never()).setItem(anyInt(), any());
                if (accepted) {
                    verify(journal, times(1)).conversion(token.serial(), owner, false);
                    fence.complete(null);
                    work.tick(8, 100_000_000L, System::nanoTime);
                    verify(inventory, times(1)).setItem(0, voucher);
                    verify(journal, times(1)).complete(token.serial(), owner, "SPENT");
                } else {
                    verify(journal).releaseAfterNoEffect(token.serial(), owner);
                    verify(journal, never()).complete(any(), any(), any());
                }
            }
        }
        Component trial = Component.text("STRAFE 1w Trial", net.kyori.adventure.text.format.NamedTextColor.AQUA);
        Component voucher = Component.text("STRAFE Voucher", net.kyori.adventure.text.format.NamedTextColor.BLUE);
        Component exchange = ConversionDialog.exchange(trial, voucher);
        if (!exchange.children().contains(trial) || !exchange.children().contains(voucher))
            throw new AssertionError("Dialog must retain the exact styled item names");
        return 7;
    }

    private static void set(Class<?> type, Object target, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
