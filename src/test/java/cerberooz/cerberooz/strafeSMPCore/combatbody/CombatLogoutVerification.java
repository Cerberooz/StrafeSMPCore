package cerberooz.cerberooz.strafeSMPCore.combatbody;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.GameMode;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import static org.mockito.Mockito.*;

/** Logout ordering and the PvPManager 4.x adapter, without a live server. */
final class CombatLogoutVerification {
    private static int checks;

    static int run() throws Exception {
        adapter();
        handoff();
        bodyAttacks();
        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var attributes = org.bukkit.Registry.ATTRIBUTE;
            doReturn(null).when(attributes).getOrThrow(any(org.bukkit.NamespacedKey.class));
            doReturn(null).when(attributes).getOrThrow(any(net.kyori.adventure.key.Key.class));
            departingProtection();
        }
        return checks;
    }

    public enum Reason { LOGOUT }

    public static class FakeCombatPlayer {
        boolean tagged = true;
        long left = 30000;
        int untags;
        final UUID id = UUID.randomUUID();
        FakeCombatPlayer opponent, lastOpponent;
        boolean lastAttacker;
        long lastDuration;
        public long getTagTimeLeft() { return tagged ? left : 0; }
        public boolean isInCombat() { return tagged; }
        public void untag(Reason reason) { tagged = false; untags++; }
        public void tag(boolean attacker, FakeCombatPlayer enemy, long duration) {
            java.util.Objects.requireNonNull(enemy);
            lastAttacker = attacker;
            lastOpponent = enemy;
            lastDuration = duration;
            tagged = true;
            left = duration;
        }
        public FakeCombatPlayer getEnemy() { return opponent; }
        public UUID getUUID() { return id; }
        public boolean hasOverride() { return false; }
        public boolean hasPvPEnabled() { return true; }
        public boolean isNewbie() { return false; }
        public boolean hasRespawnProtection() { return false; }
    }

    public static class FakeManager {
        final Map<Player, FakeCombatPlayer> players = new HashMap<>();
        boolean unavailable;
        public FakeCombatPlayer getUnchecked(Player player) {
            if (unavailable) throw new IllegalStateException("Unavailable");
            return players.get(player);
        }
        public boolean getGlobalStatus() { return true; }
    }

    public static class FakePlugin extends JavaPlugin {
        public FakeManager getPlayerManager() { return null; }
    }

    private static void adapter() throws Exception {
        FakePlugin plugin = mock(FakePlugin.class);
        FakeManager manager = new FakeManager();
        when(plugin.getPlayerManager()).thenReturn(manager);
        when(plugin.isEnabled()).thenReturn(true);
        CombatTagAccess access = new CombatTagAccess(plugin);
        Player owner = mock(Player.class), attacker = mock(Player.class);
        FakeCombatPlayer departing = new FakeCombatPlayer(), opponent = new FakeCombatPlayer();
        manager.players.put(owner, departing);
        manager.players.put(attacker, opponent);
        check(access.remaining(owner) == 30000, "Handoff can capture the original deadline before detaching");
        check(access.finishLogout(owner) && !departing.tagged && departing.untags == 1,
                "Successful handoff clears the departing player's tag before PvPManager quit punishment");
        check(opponent.tagged && opponent.untags == 0, "Owner handoff never clears the opponent's combat tag");
        check(access.finishLogout(owner) && departing.untags == 1, "Repeated logout hooks detach only once");
        departing.tagged = true;
        departing.left = 1;
        check(!access.finishExpiredLogout(owner) && departing.tagged,
                "An unexpired tag cannot bypass punishment without a successful body handoff");
        departing.left = 0;
        check(access.finishExpiredLogout(owner) && !departing.tagged,
                "A zero deadline with stale isInCombat no longer kills the player");
        check(!access.finishExpiredLogout(owner), "Already cleared tags are not mistaken for stale combat");
        manager.unavailable = true;
        check(!access.finishExpiredLogout(owner) && !access.finishLogout(owner),
                "Reflection failures cannot masquerade as expired combat or successful detachment");
        manager.unavailable = false;
        manager.players.remove(owner);
        check(access.finishLogout(owner) && !access.finishExpiredLogout(owner),
                "Missing sessions are safe after a body handoff but do not grant an expired-tag bypass");
        opponent.tagged = false;
        check(access.attackBody(attacker, departing.id, 30000) && opponent.tagged
                        && opponent.lastAttacker && opponent.lastDuration == 30000
                        && opponent.lastOpponent == opponent,
                "A previously untagged attacker can enter combat against an offline body without a null opponent");
        opponent.opponent = departing;
        check(access.attackBody(attacker, departing.id, 30000) && opponent.lastOpponent == departing,
                "Existing offline enemy identity is reused when it matches the body owner");
        FakeCombatPlayer unrelated = new FakeCombatPlayer();
        opponent.opponent = unrelated;
        check(access.attackBody(attacker, departing.id, 30000) && opponent.lastOpponent == opponent,
                "A different previous opponent is never attributed as the body owner");
        manager.unavailable = true;
        check(!access.attackBody(attacker, departing.id, 30000), "Failed attacker tag updates are reported to the caller");
        manager.unavailable = false;
        check(!access.attackBody(owner, departing.id, 30000), "An absent attacker session is not recreated or retained");
    }

    private static void bodyAttacks() throws Exception {
        CombatBodies bodies = mock(CombatBodies.class, CALLS_REAL_METHODS);
        StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        BattleService battles = mock(BattleService.class);
        when(plugin.getBattles()).thenReturn(battles);
        CombatTagAccess tags = mock(CombatTagAccess.class);
        set(bodies, "plugin", plugin);
        set(bodies, "tags", tags);
        Player attacker = mock(Player.class);
        UUID attackerId = UUID.randomUUID(), ownerId = UUID.randomUUID(), entityId = UUID.randomUUID();
        when(attacker.getUniqueId()).thenReturn(attackerId);
        Mannequin mannequin = mock(Mannequin.class);
        when(mannequin.getUniqueId()).thenReturn(entityId);
        CombatBodyRecord record = new CombatBodyRecord();
        record.player = ownerId;
        record.fullTagMillis = 30000;
        record.expiresAt = System.currentTimeMillis() + 15000;
        var type = Class.forName(CombatBodies.class.getName() + "$Live");
        var constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object live = constructor.newInstance(record, mannequin);
        var durable = type.getDeclaredField("durable");
        durable.setAccessible(true);
        durable.setBoolean(live, true);
        set(bodies, "active", Map.of(ownerId, live));
        set(bodies, "entityOwners", Map.of(entityId, ownerId));
        when(tags.attackBody(attacker, ownerId, 30000)).thenReturn(true);
        var damage = mock(org.bukkit.event.entity.EntityDamageByEntityEvent.class);
        when(damage.getEntity()).thenReturn(mannequin);
        when(damage.getDamager()).thenReturn(attacker);
        when(damage.getDamage()).thenReturn(1.0);
        when(battles.combatOwner(attacker)).thenReturn(attackerId);
        try (var bukkit = mockStatic(org.bukkit.Bukkit.class)) {
            bukkit.when(() -> org.bukkit.Bukkit.getPlayer(attackerId)).thenReturn(attacker);
            long before = System.currentTimeMillis();
            bodies.attacked(damage);
            check(record.expiresAt >= before + 30000 && record.enemy.equals(attackerId),
                    "A valid melee hit refreshes the offline owner's timer and attacker attribution");
            verify(tags).attackBody(attacker, ownerId, 30000);
            check(true, "The same hit also refreshes the online attacker's PvPManager timer");
            bodies.attacked(damage);
            verify(mannequin, times(1)).setDescription(any());
            check(true, "Repeated hits within one segment do not resend unchanged timer metadata");
            var projectile = mock(org.bukkit.entity.Arrow.class);
            when(damage.getDamager()).thenReturn(projectile);
            when(battles.combatOwner(projectile)).thenReturn(attackerId);
            clearInvocations(tags);
            bodies.attacked(damage);
            verify(tags).attackBody(attacker, ownerId, 30000);
            check(true, "Projectile hits refresh the shooter's tag through the same ownership path");
            clearInvocations(tags);
            when(damage.getDamage()).thenReturn(0.0);
            bodies.attacked(damage);
            verifyNoInteractions(tags);
            check(true, "Zero-damage hits cannot refresh either timer");
            when(damage.getDamage()).thenReturn(1.0);
            record.expiresAt = System.currentTimeMillis() - 1;
            bodies.attacked(damage);
            verifyNoInteractions(tags);
            check(true, "Expired bodies cannot re-enter combat through late damage callbacks");
        }
        var handler = CombatBodies.class.getMethod("attacked", org.bukkit.event.entity.EntityDamageByEntityEvent.class)
                .getAnnotation(org.bukkit.event.EventHandler.class);
        check(handler.ignoreCancelled(), "Bukkit excludes cancelled attacks from the refresh handler");
        var bars = CombatBodies.class.getDeclaredField("TIMER_BARS");
        bars.setAccessible(true);
        @SuppressWarnings("unchecked") var components = (java.util.List<net.kyori.adventure.text.Component>) bars.get(null);
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        check(components.size() == 21 && plain.serialize(components.getLast()).equals("|".repeat(20))
                        && components.getLast().color().equals(net.kyori.adventure.text.format.NamedTextColor.RED),
                "Timer bar contains twenty narrow red segments and cached intermediate states");
    }

    private static void handoff() throws Exception {
        CombatBodies bodies = mock(CombatBodies.class, CALLS_REAL_METHODS);
        StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        BattleService battles = mock(BattleService.class);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(plugin.getBattles()).thenReturn(battles);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        CombatTagAccess tags = mock(CombatTagAccess.class);
        CombatBodyStore store = mock(CombatBodyStore.class);
        set(bodies, "plugin", plugin);
        set(bodies, "tags", tags);
        set(bodies, "store", store);
        set(bodies, "ready", true);
        set(bodies, "waiting", new HashMap<>());
        set(bodies, "records", new HashMap<>());
        Map<UUID, Object> active = new HashMap<>();
        set(bodies, "active", active);
        Player player = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("Player");
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(player.getHealth()).thenReturn(20.0);
        when(battles.canLeaveCombatBody(player, null)).thenReturn(true);
        set(bodies, "departing", new HashMap<>());
        when(tags.remaining(player)).thenReturn(30000L);
        when(tags.finishLogout(player)).thenReturn(true);

        var create = CombatBodies.class.getDeclaredMethod("create", Player.class, boolean.class);
        create.setAccessible(true);
        var logged = CombatBodies.class.getDeclaredMethod("combatLogged", Player.class, Cancellable.class);
        logged.setAccessible(true);
        Cancellable event = mock(Cancellable.class);
        logged.invoke(bodies, player, event);
        verify(event, never()).setCancelled(true);
        verify(tags, never()).finishLogout(player);
        check(true, "Declining creation when storage is full retains normal PvPManager logout rules");

        when(tags.finishExpiredLogout(player)).thenReturn(true);
        logged.invoke(bodies, player, event);
        verify(event).setCancelled(true);
        check(true, "Expired combat cancels the punishment even when no body is necessary");
        when(tags.finishExpiredLogout(player)).thenReturn(false);
        when(store.hasCapacity()).thenReturn(true);
        when(battles.canLeaveCombatBody(player, null)).thenReturn(false);
        clearInvocations(tags, battles);
        bodies.quit(new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty()));
        verify(tags, atLeastOnce()).remaining(player);
        verify(battles).canLeaveCombatBody(player, null);
        verify(tags, never()).finishLogout(player);
        check(true, "Ordinary-world disconnects attempt capture at LOWEST, without clearing tags on failure");
        when(player.isDead()).thenReturn(true);
        when(player.getGameMode()).thenReturn(GameMode.ADVENTURE);
        create.invoke(bodies, player, false);
        var decline = CombatBodies.class.getDeclaredField("lastDeclineReason");
        decline.setAccessible(true);
        check(decline.get(bodies).equals("battle-or-recovery-restriction"),
                "Positive-health Adventure or removed entities pass the live-player check before battle validation");
        when(player.getHealth()).thenReturn(0.0);
        create.invoke(bodies, player, false);
        check(decline.get(bodies).equals("already-zero-health"), "Already dead players cannot generate another body");

        CombatBodyRecord record = new CombatBodyRecord();
        record.player = id;
        record.health = 7;
        record.expiresAt = 123456;
        var liveType = Class.forName(CombatBodies.class.getName() + "$Live");
        var liveConstructor = liveType.getDeclaredConstructors()[0];
        liveConstructor.setAccessible(true);
        active.put(id, liveConstructor.newInstance(record, mock(Mannequin.class)));
        when(store.hasCapacity()).thenReturn(false);
        clearInvocations(store, tags);
        check((boolean) create.invoke(bodies, player, false),
                "A previously created body keeps ownership even when journal capacity becomes exhausted");
        verifyNoInteractions(store);
        bodies.quit(new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty()));
        verify(tags).finishLogout(player);
        check(record.health == 7 && record.expiresAt == 123456,
                "Source tag detachment does not alter the body's saved health or combat deadline");
        event = mock(Cancellable.class);
        when(tags.finishLogout(player)).thenReturn(false);
        logged.invoke(bodies, player, event);
        verify(event).setCancelled(true);
        check(true, "Logout event cancellation remains effective if tag detachment fails");
    }

    private static void departingProtection() throws Exception {
        CombatBodies bodies = mock(CombatBodies.class, CALLS_REAL_METHODS);
        StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        set(bodies, "plugin", plugin);
        UUID id = UUID.randomUUID();
        Player departing = mock(Player.class), returning = mock(Player.class);
        when(departing.getUniqueId()).thenReturn(id);
        when(returning.getUniqueId()).thenReturn(id);
        CombatBodyRecord record = new CombatBodyRecord();
        record.player = id;
        record.health = 7;
        record.maxHealth = 20;
        Map<UUID, Player> handoffs = new HashMap<>(Map.of(id, departing));
        java.util.Set<UUID> applyingDeath = new java.util.HashSet<>();
        set(bodies, "departing", handoffs);
        set(bodies, "records", Map.of(id, record));
        set(bodies, "active", Map.of());
        set(bodies, "suppressDeaths", applyingDeath);
        var damage = mock(org.bukkit.event.entity.EntityDamageEvent.class);
        when(damage.getEntity()).thenReturn(departing);
        bodies.departingDamage(damage);
        verify(damage).setCancelled(true);
        check(true, "Post-handoff damage cannot kill the departing player entity");
        var death = mock(org.bukkit.event.entity.PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(departing);
        bodies.departingDeath(death);
        verify(death).setCancelled(true);
        verify(death).setReviveHealth(7);
        verify(death).deathMessage(null);
        check(true, "Direct health-zero logout fallback cannot duplicate an owned combat-body death");
        clearInvocations(damage);
        when(damage.getEntity()).thenReturn(returning);
        bodies.departingDamage(damage);
        verify(damage, never()).setCancelled(true);
        check(true, "A new connection with the same UUID receives no stale handoff protection");
        clearInvocations(death);
        applyingDeath.add(id);
        bodies.departingDeath(death);
        verify(death, never()).setCancelled(true);
        check(true, "Applying a confirmed dead-body receipt still kills the reconnecting player normally");
        applyingDeath.clear();
        handoffs.clear();
        bodies.departingDeath(death);
        verify(death, never()).setCancelled(true);
        check(true, "After handoff cleanup normal player deaths remain untouched");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var field = CombatBodies.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
