package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordsConfig;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import static org.mockito.Mockito.*;

public final class DeathMessageVerification {
    public static int run() throws Exception {
        DeathMessageModule module = mock(DeathMessageModule.class, CALLS_REAL_METHODS);
        BlacklistWordsConfig blacklist = mock(BlacklistWordsConfig.class);
        when(blacklist.names()).thenReturn(List.of());
        var blacklistField = DeathMessageModule.class.getDeclaredField("blacklist");
        blacklistField.setAccessible(true);
        blacklistField.set(module, blacklist);
        YamlConfiguration messages;
        try (var stream = DeathMessageVerification.class.getClassLoader().getResourceAsStream("death_messages.yml")) {
            if (stream == null) throw new AssertionError("Bundled death messages missing");
            messages = YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        var messagesField = DeathMessageModule.class.getDeclaredField("messages");
        messagesField.setAccessible(true);
        messagesField.set(module, messages);
        var format = DeathMessageModule.class.getDeclaredMethod("formatDeath", String.class, UUID.class, EntityDeathEvent.class);
        format.setAccessible(true);
        Player killer = mock(Player.class);
        when(killer.getName()).thenReturn("Killer");
        when(killer.getUniqueId()).thenReturn(UUID.randomUUID());
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(killer.getInventory()).thenReturn(inventory);
        ItemStack weapon = mock(ItemStack.class);
        when(inventory.getItemInMainHand()).thenReturn(weapon);
        when(weapon.clone()).thenReturn(weapon);
        when(weapon.effectiveName()).thenReturn(Component.text("Netherite Sword"));
        when(weapon.asHoverEvent()).thenReturn(HoverEvent.showItem(Key.key("minecraft:netherite_sword"), 1));
        DamageSource source = mock(DamageSource.class);
        when(source.getCausingEntity()).thenReturn(killer);
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getDamageSource()).thenReturn(source);
        World world = mock(World.class);
        when(world.getName()).thenReturn("world");
        Mannequin body = mock(Mannequin.class);
        when(body.getWorld()).thenReturn(world);
        when(event.getEntity()).thenReturn(body);
        var plain = PlainTextComponentSerializer.plainText();
        Component result = (Component) format.invoke(module, "Victim", null, event);
        require(plain.serialize(result).equals("[x] Victim was slain by Killer using Netherite Sword"),
                "Combat body death includes [x], was slain by, killer and weapon");
        require(hasItemHover(result), "Weapon retains its Minecraft item hover tooltip");
        Player victim = mock(Player.class);
        when(victim.getWorld()).thenReturn(world);
        when(event.getEntity()).thenReturn(victim);
        result = (Component) format.invoke(module, "Victim", UUID.randomUUID(), event);
        require(plain.serialize(result).equals("[x] Victim was slain by Killer using Netherite Sword"),
                "Player and combat body deaths use the same format");
        messages.set("pvp-item", "<red>[x] %player% slain by </red><white>%killer% </white><gray>using </gray>%item%");
        result = (Component) format.invoke(module, "Victim", null, event);
        require(plain.serialize(result).equals("[x] Victim was slain by Killer using Netherite Sword"),
                "Existing default templates pick up the wording without deleting configuration");
        when(weapon.isEmpty()).thenReturn(true);
        result = (Component) format.invoke(module, "Victim", null, event);
        require(plain.serialize(result).equals("[x] Victim was slain by Killer"),
                "An empty hand does not leave a dangling using clause");
        verify(weapon, never()).setItemMeta(any());
        return 5;
    }

    private static boolean hasItemHover(Component component) {
        return component.hoverEvent() != null && component.hoverEvent().action() == HoverEvent.Action.SHOW_ITEM
                || component.children().stream().anyMatch(DeathMessageVerification::hasItemHover);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
