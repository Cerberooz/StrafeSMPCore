package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.team.TeamAllianceService;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.EquippableComponent;
import org.bukkit.inventory.meta.components.UseCooldownComponent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.mockito.MockedStatic;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.*;

import static org.mockito.Mockito.*;

/** Real controller/state machine with mocked Bukkit boundaries; no game server required. */
public final class AmethystElytraVerification {
    private static int checks;
    private static final String ROOT = "items.amethyst_elytra.brittle.";
    private static final NamespacedKey PHASE = new NamespacedKey("strafesmpcore", "amethyst_elytra_phase");
    private static final NamespacedKey REPAIR = new NamespacedKey("strafesmpcore", "amethyst_elytra_repair_ticks");

    public static void main(String[] args) throws Exception {
        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            // Sound constants need Paper's registry bootstrap; audio delivery itself is a mocked boundary.
            Registry<Sound> sounds = Registry.SOUNDS;
            doReturn(null).when(sounds).getOrThrow(any(net.kyori.adventure.key.Key.class));
            Registry<org.bukkit.block.BlockType> blocks = Registry.BLOCK;
            doReturn(null).when(blocks).get(Material.ELYTRA.getKey());
            lifecycle();
            proximity();
            identityAndReflection();
            teamExclusions();
            interruptionsAndTransfers();
        }
        System.out.println("Amethyst Elytra verification passed: " + checks + " checks (mocked Bukkit boundaries)");
    }

    private static final class Fixture implements AutoCloseable {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final Player player = mock(Player.class);
        final World world = mock(World.class);
        final PlayerInventory inventory = mock(PlayerInventory.class);
        final Map<NamespacedKey, Object> state = new HashMap<>();
        final ItemStack[] contents = new ItemStack[41];
        final Map<ItemStack, ItemMeta> items = new IdentityHashMap<>();
        final AtomicReference<YamlConfiguration> config = new AtomicReference<>(new YamlConfiguration());
        final AtomicBoolean enabled = new AtomicBoolean(true), combat = new AtomicBoolean();
        final AtomicInteger cooldown = new AtomicInteger(), inspections = new AtomicInteger(), filters = new AtomicInteger();
        final List<Player> nearby = new ArrayList<>();
        final Set<Player> excluded = new HashSet<>();
        final BukkitTask task = mock(BukkitTask.class);
        final MockedStatic<Bukkit> bukkit;
        final AmethystElytraController controller;
        double y = 70;

        Fixture() {
            when(plugin.getName()).thenReturn("StrafeSMPCore"); when(plugin.namespace()).thenReturn("strafesmpcore");
            when(player.getUniqueId()).thenReturn(UUID.randomUUID()); when(player.getWorld()).thenReturn(world);
            when(player.getLocation()).thenAnswer(call -> new Location(world, 0, y, 0));
            when(player.getInventory()).thenReturn(inventory); when(inventory.getContents()).thenAnswer(call -> contents.clone());
            PersistentDataContainer playerData = pdc(state);
            when(player.getPersistentDataContainer()).thenReturn(playerData);
            when(player.getCooldown(any(NamespacedKey.class))).thenAnswer(call -> cooldown.get());
            doAnswer(call -> { cooldown.set(call.getArgument(1)); return null; }).when(player).setCooldown(any(NamespacedKey.class), anyInt());
            when(world.getNearbyPlayers(any(Location.class), anyDouble())).thenAnswer(call -> nearby);
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), eq(1L), eq(5L))).thenReturn(task);
            bukkit = mockStatic(Bukkit.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(player));
            controller = new AmethystElytraController(plugin, mock(Messages.class), item -> {
                if (items.containsKey(item)) inspections.incrementAndGet();
                return items.get(item);
            }, ignored -> combat.get(), ignored -> other -> {
                filters.incrementAndGet(); return !excluded.contains(other);
            }, enabled::get, config::get);
        }

        ItemStack elytra(int slot) {
            ItemStack item = mock(ItemStack.class);
            Damageable meta = mock(Damageable.class);
            Map<NamespacedKey, Object> data = new HashMap<>();
            PersistentDataContainer itemData = pdc(data);
            when(meta.getPersistentDataContainer()).thenReturn(itemData);
            AtomicInteger damage = new AtomicInteger(); AtomicBoolean unbreakable = new AtomicBoolean(false), hasCooldown = new AtomicBoolean();
            when(meta.hasMaxDamage()).thenReturn(true); when(meta.getMaxDamage()).thenReturn(432);
            AtomicBoolean glider = new AtomicBoolean(true);
            when(meta.isGlider()).thenAnswer(call -> glider.get());
            doAnswer(call -> { glider.set(call.getArgument(0)); return null; }).when(meta).setGlider(anyBoolean());
            when(meta.getDamage()).thenAnswer(call -> damage.get());
            doAnswer(call -> { damage.set(call.getArgument(0)); return null; }).when(meta).setDamage(anyInt());
            when(meta.isUnbreakable()).thenAnswer(call -> unbreakable.get());
            doAnswer(call -> { unbreakable.set(call.getArgument(0)); return null; }).when(meta).setUnbreakable(anyBoolean());
            EquippableComponent equipment = mock(EquippableComponent.class);
            AtomicReference<NamespacedKey> model = new AtomicReference<>(new NamespacedKey("strafesmpcore", "amethyst_elytra"));
            when(equipment.getModel()).thenAnswer(call -> model.get());
            doAnswer(call -> { model.set(call.getArgument(0)); return null; }).when(equipment).setModel(any());
            when(meta.getEquippable()).thenReturn(equipment);
            UseCooldownComponent useCooldown = mock(UseCooldownComponent.class);
            AtomicReference<NamespacedKey> group = new AtomicReference<>(); AtomicReference<Float> seconds = new AtomicReference<>(0f);
            when(useCooldown.getCooldownGroup()).thenAnswer(call -> group.get());
            when(useCooldown.getCooldownSeconds()).thenAnswer(call -> seconds.get());
            doAnswer(call -> { group.set(call.getArgument(0)); return null; }).when(useCooldown).setCooldownGroup(any());
            doAnswer(call -> { seconds.set(call.getArgument(0)); return null; }).when(useCooldown).setCooldownSeconds(anyFloat());
            when(meta.hasUseCooldown()).thenAnswer(call -> hasCooldown.get()); when(meta.getUseCooldown()).thenReturn(useCooldown);
            doAnswer(call -> { hasCooldown.set(call.getArgument(0) != null); return null; }).when(meta).setUseCooldown(any());
            contents[slot] = item; items.put(item, meta); return item;
        }

        Player opponent(double x, double height, double z) {
            Player other = mock(Player.class); when(other.getUniqueId()).thenReturn(UUID.randomUUID());
            when(other.getLocation()).thenAnswer(call -> new Location(world, x, height, z));
            nearby.add(other); return other;
        }
        void tick() throws Exception {
            cooldown.updateAndGet(value -> Math.max(0, value - 5));
            Method tick = AmethystElytraController.class.getDeclaredMethod("tick"); tick.setAccessible(true); tick.invoke(controller);
        }
        byte phase() { return (byte) state.getOrDefault(PHASE, (byte) 0); }
        public void close() { controller.close(); bukkit.close(); }
    }

    private static void lifecycle() throws Exception {
        try (Fixture f = new Fixture()) {
            f.tick(); verify(f.world, never()).getNearbyPlayers(any(Location.class), anyDouble());
            check(f.phase() == 0, "noncarriers stay idle without a spatial query");
            ItemStack first = f.elytra(0), second = f.elytra(40);
            f.tick(); verify(f.inventory, never()).setItem(anyInt(), any());
            check(f.inspections.get() == 2, "one identity/metadata inspection per carried item per pass");
            f.opponent(10, 70, 0); f.opponent(20, 70, 0); f.filters.set(0);
            f.tick(); check(f.phase() == 1 && f.filters.get() == 1, "warning starts and proximity stops at first valid opponent");
            for (int i = 0; i < 11; i++) f.tick();
            check(f.phase() == 1, "warning lasts full three seconds"); f.tick();
            check(f.phase() == 2, "warning breaks after twelve five-tick intervals");
            verify(f.inventory).setItem(0, first); verify(f.inventory).setItem(40, second);
            clearInvocations(f.inventory); f.tick(); verify(f.inventory, never()).setItem(anyInt(), any());
            check((int) f.state.get(REPAIR) == 200 && f.cooldown.get() > 900_000, "unsafe repair remains frozen");
            f.contents[0] = f.contents[40] = null; f.tick(); check(f.phase() == 2, "removing all items preserves player lockout");
            f.nearby.clear(); f.combat.set(true); f.tick(); check((int) f.state.get(REPAIR) == 200, "combat prevents repair without opponents");
            f.combat.set(false); f.tick();
            for (int i = 0; i < 20; i++) f.tick();
            check((int) f.state.get(REPAIR) == 100, "safe repair advances at original cadence");
            PlayerQuitEvent quit = mock(PlayerQuitEvent.class); when(quit.getPlayer()).thenReturn(f.player);
            f.controller.quit(quit);
            check((int) f.state.get(REPAIR) == 200 && f.cooldown.get() == 0, "quit resets safe progress and clears overlay");
            f.tick(); for (int i = 0; i < 40; i++) f.tick(); check(f.phase() == 0, "lockout repairs without carrying an item");
            f.contents[0] = first; f.contents[40] = second; f.tick();
            verify(f.inventory).setItem(0, first); verify(f.inventory).setItem(40, second);
            f.state.put(PHASE, (byte) 2); f.state.put(REPAIR, 200); f.opponent(10,70,0); f.tick();
            YamlConfiguration changed = new YamlConfiguration(); changed.set(ROOT + "repair-seconds", 20); f.config.set(changed); f.tick();
            check((int) f.state.get(REPAIR) == 400, "reload refreshes cached repair duration");
            check(((Damageable) f.items.get(first)).getUseCooldown().getCooldownSeconds() == 20f, "reload updates item cooldown component");
            f.enabled.set(false); f.tick(); check(f.cooldown.get() == 0 && f.phase() == 2, "disable clears overlay and preserves durable phase");
        }
    }

    private static void proximity() throws Exception {
        try (Fixture f = new Fixture()) {
            f.elytra(0); Player ally = f.opponent(2,70,0); f.excluded.add(ally);
            f.opponent(201,70,0); f.opponent(190,70,190); f.opponent(0,59,0); f.tick();
            check(f.phase() == 0, "excluded players, distant players, cube corners and underground opponents do not trigger");
            Player boundary = f.opponent(200,70,0); f.tick(); check(f.phase() == 1, "exact radius boundary counts");
            f.nearby.remove(boundary); f.tick(); check(f.phase() == 0, "leaving range cancels warning");
            f.y = 59; f.tick(); check(f.phase() == 1, "underground wearer still counts underground opponents");
            YamlConfiguration changed = new YamlConfiguration(); changed.set(ROOT + "player-radius", 1); f.config.set(changed); f.tick();
            check(f.phase() == 1, "reload uses updated radius and nearby underground opponent");
        }
    }

    private static void interruptionsAndTransfers() throws Exception {
        try (Fixture f = new Fixture()) {
            ItemStack item = f.elytra(0);
            f.state.put(PHASE, (byte) 2); f.state.put(REPAIR, 200);
            f.tick();
            check(f.phase() == 2 && (int) f.state.get(REPAIR) == 200,
                "persisted broken state restores overlay without counting offline time");
            for (int i = 0; i < 20; i++) f.tick();
            check((int) f.state.get(REPAIR) == 100, "repair reaches halfway");
            Player rival = f.opponent(10,70,0); f.tick();
            check((int) f.state.get(REPAIR) == 200 && f.cooldown.get() > 900_000,
                "returning opponent resets partial repair and freezes overlay");
            // A newly acquired/previously ready Elytra must not bypass the owner's lockout.
            ItemStack acquired = f.elytra(38);
            when(f.inventory.getChestplate()).thenReturn(acquired);
            var glide = mock(org.bukkit.event.entity.EntityToggleGlideEvent.class);
            when(glide.isGliding()).thenReturn(true); when(glide.getEntity()).thenReturn(f.player);
            f.controller.glide(glide); verify(glide).setCancelled(true);
            check(((Damageable) f.items.get(acquired)).getDamage() == 0,
                "glide prevention works before a newly acquired item is synchronized");
            f.tick(); check(!f.items.get(acquired).isGlider() && ((Damageable) f.items.get(acquired)).getDamage() == 0,
                "next poll disables flight without changing durability");
            f.contents[0] = null; f.contents[5] = item; clearInvocations(f.inventory); f.tick();
            verify(f.inventory, never()).setItem(anyInt(),any());
            check(f.phase() == 2, "moving already-correct items does not cause metadata churn");
            f.nearby.remove(rival); f.tick(); for (int i = 0; i < 39; i++) f.tick();
            check(f.phase() == 2 && (int) f.state.get(REPAIR) == 5,
                "interrupted repair requires the entire new safe duration");
            ((Damageable) f.items.get(acquired)).setDamage(73);
            ((Damageable) f.items.get(item)).setDamage(19);
            f.tick(); check(f.phase() == 0 && f.cooldown.get() == 0 && !f.state.containsKey(REPAIR),
                "completion clears phase, timer and overlay");
            check(((Damageable) f.items.get(acquired)).getDamage() == 73 && ((Damageable) f.items.get(item)).getDamage() == 19
                && f.items.get(acquired).isGlider() && f.items.get(item).isGlider(),
                "completion restores flight while preserving each Elytra durability");
            f.state.put(PHASE,(byte)2); f.state.put(REPAIR,200); f.tick(); f.tick();
            f.controller.close();
            verify(f.task).cancel();
            check((int) f.state.get(REPAIR) == 200 && f.cooldown.get() == 0,
                "shutdown cancels polling and clears overlay while retaining durable lockout");
        }
    }

    public interface PvpPlugin { Manager getPlayerManager(); }
    public static final class Manager { public Combat get(Player player) { return new Combat(); } }
    public static final class Combat { public boolean isInCombat() { return true; } }

    private static void identityAndReflection() throws Exception {
        try (Fixture f = new Fixture()) {
            CustomItemsModule module = mock(CustomItemsModule.class, CALLS_REAL_METHODS);
            YamlConfiguration global = new YamlConfiguration(); when(f.plugin.getConfig()).thenReturn(global);
            set(module, "plugin", f.plugin); NamespacedKey key = new NamespacedKey("strafesmpcore", "custom_item_id"); set(module, "itemIdKey", key);
            Class<?> type = Class.forName(CustomItemsModule.class.getName() + "$ElytraIdentity");
            Constructor<?> constructor = type.getDeclaredConstructors()[0]; constructor.setAccessible(true);
            set(module, "elytraIdentity", constructor.newInstance(Material.ELYTRA, 10, true));
            ItemStack item = mock(ItemStack.class); ItemMeta meta = mock(ItemMeta.class); Map<NamespacedKey,Object> tags = new HashMap<>();
            when(item.getType()).thenReturn(Material.ELYTRA); when(item.hasItemMeta()).thenReturn(true); when(item.getItemMeta()).thenReturn(meta);
            PersistentDataContainer itemData = pdc(tags);
            when(meta.hasCustomModelData()).thenReturn(true); when(meta.getCustomModelData()).thenReturn(10); when(meta.getPersistentDataContainer()).thenReturn(itemData);
            check(call(module, "amethystElytraMeta", ItemStack.class, item) == null, "untagged vanilla/model-data Elytra is rejected");
            tags.put(key, "amethyst_elytra"); clearInvocations(item);
            check(call(module, "amethystElytraMeta", ItemStack.class, item) == meta, "tagged Elytra returns its inspected metadata");
            verify(item, times(1)).getItemMeta();
            when(meta.getCustomModelData()).thenReturn(11); check(call(module,"amethystElytraMeta",ItemStack.class,item) == null, "wrong model data rejected");
            Plugin dependency = mock(Plugin.class, withSettings().extraInterfaces(PvpPlugin.class));
            when(dependency.isEnabled()).thenReturn(true); when(((PvpPlugin) dependency).getPlayerManager()).thenReturn(new Manager());
            PluginManager plugins = mock(PluginManager.class); when(plugins.getPlugin("PvPManager")).thenReturn(dependency);
            f.bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            check(Boolean.TRUE.equals(call(module,"pvpManagerCombat",Player.class,f.player)), "combat reflection works");
            Object cached = get(module,"pvpCombatCheck"); call(module,"pvpManagerCombat",Player.class,f.player);
            check(get(module,"pvpCombatCheck") == cached, "combat method reused across polls");
            when(dependency.isEnabled()).thenReturn(false); check(call(module,"pvpManagerCombat",Player.class,f.player) == null, "disabled dependency falls back");
            check(get(module,"pvpCombatCheck") == null, "dependency disable clears reflection cache");
            when(dependency.isEnabled()).thenReturn(true); check(Boolean.TRUE.equals(call(module,"pvpManagerCombat",Player.class,f.player)), "dependency reenable resolves fresh methods");
            module.dependencyDisabled(new org.bukkit.event.server.PluginDisableEvent(dependency));
            check(get(module,"pvpManagerDependency") == null && get(module,"pvpCombatCheck") == null, "disable event releases dependency references without another combat poll");
        }
    }

    @SuppressWarnings("unchecked")
    private static void teamExclusions() throws Exception {
        try (Fixture f = new Fixture()) {
            CustomItemsModule module = mock(CustomItemsModule.class, CALLS_REAL_METHODS);
            TeamService teams = mock(TeamService.class); TeamAllianceService alliances = mock(TeamAllianceService.class);
            set(module,"teams",teams); when(teams.alliances()).thenReturn(alliances);
            Team own = mock(Team.class), rival = mock(Team.class);
            when(own.id()).thenReturn(UUID.randomUUID()); when(rival.id()).thenReturn(UUID.randomUUID());
            when(teams.byPlayer(f.player.getUniqueId())).thenReturn(own);
            Player other = f.opponent(2,70,0); when(other.getGameMode()).thenReturn(GameMode.SURVIVAL);
            java.util.function.Predicate<Player> filter = (java.util.function.Predicate<Player>) call(module,"elytraOpponentFilter",Player.class,f.player);
            when(teams.byPlayer(other.getUniqueId())).thenReturn(own); check(!filter.test(other), "same-team member excluded");
            when(teams.byPlayer(other.getUniqueId())).thenReturn(rival);
            when(alliances.areAllied(own,rival)).thenReturn(true); check(!filter.test(other), "allied member excluded");
            when(alliances.areAllied(own,rival)).thenReturn(false); check(filter.test(other), "nonallied rival counts");
            when(other.getGameMode()).thenReturn(GameMode.CREATIVE); check(!filter.test(other), "creative player excluded");
            when(other.getGameMode()).thenReturn(GameMode.SPECTATOR); check(!filter.test(other), "spectator excluded");
            when(other.getGameMode()).thenReturn(GameMode.SURVIVAL); when(teams.byPlayer(other.getUniqueId())).thenReturn(null);
            check(filter.test(other), "unteamed opponent counts");
            when(teams.byPlayer(f.player.getUniqueId())).thenReturn(null);
            filter = (java.util.function.Predicate<Player>) call(module,"elytraOpponentFilter",Player.class,f.player);
            check(filter.test(other), "fresh predicate observes changed wearer team");
        }
    }

    private static PersistentDataContainer pdc(Map<NamespacedKey,Object> data) {
        PersistentDataContainer pdc = mock(PersistentDataContainer.class);
        when(pdc.getOrDefault(any(), any(), any())).thenAnswer(call -> data.getOrDefault(call.getArgument(0), call.getArgument(2)));
        when(pdc.get(any(), any())).thenAnswer(call -> data.get(call.getArgument(0)));
        doAnswer(call -> { data.put(call.getArgument(0),call.getArgument(2)); return null; }).when(pdc).set(any(),any(),any());
        doAnswer(call -> { data.remove(call.getArgument(0)); return null; }).when(pdc).remove(any()); return pdc;
    }
    private static Object call(Object target,String name,Class<?> parameter,Object arg) throws Exception { Method m=target.getClass().getDeclaredMethod(name,parameter); m.setAccessible(true); return m.invoke(target,arg); }
    private static Object get(Object target,String name) throws Exception { Field f=CustomItemsModule.class.getDeclaredField(name); f.setAccessible(true); return f.get(target); }
    private static void set(Object target,String name,Object value) throws Exception { Field f=CustomItemsModule.class.getDeclaredField(name); f.setAccessible(true); f.set(target,value); }
    private static void check(boolean passed,String message) { checks++; if(!passed)throw new AssertionError(message); }
}
