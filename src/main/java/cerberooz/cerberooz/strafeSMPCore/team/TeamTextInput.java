package cerberooz.cerberooz.strafeSMPCore.team;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.plugin.java.JavaPlugin;

/** Exact-inventory sessions isolate the display paper from every inventory transfer path. */
public final class TeamTextInput implements Listener {
    private final JavaPlugin plugin;
    private final Map<UUID, Input> inputs = new HashMap<>();
    private record Input(Player player, AnvilView view, Consumer<String> submit, Runnable back,
                         java.util.concurrent.atomic.AtomicBoolean submitted) {
        Inventory inventory() { return view.getTopInventory(); }
    }
    public TeamTextInput(JavaPlugin plugin) {
        this.plugin = plugin; Bukkit.getPluginManager().registerEvents(this, plugin);
    }
    public void open(Player player, String title, String initial, Consumer<String> submit, Runnable back) {
        player.closeInventory();
        var opened = player.openAnvil(null, true);
        if (!(opened instanceof AnvilView view)) return;
        view.setTitle(title);
        Input input = new Input(player, view, submit, back, new java.util.concurrent.atomic.AtomicBoolean());
        inputs.put(player.getUniqueId(), input);
        ItemStack paper = new ItemStack(Material.PAPER);
        var meta = paper.getItemMeta(); meta.displayName(Component.text(initial.isBlank() ? " " : initial));
        paper.setItemMeta(meta);
        view.getTopInventory().setItem(0, paper);
        view.setRepairCost(0); view.setMaximumRepairCost(Integer.MAX_VALUE);
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void prepare(PrepareAnvilEvent event) {
        for (Input input : inputs.values()) {
            if (input.inventory() != event.getInventory()) continue;
            ItemStack output = new ItemStack(Material.PAPER);
            var meta = output.getItemMeta();
            meta.displayName(Component.text(input.view().getRenameText() == null ? " " : input.view().getRenameText()));
            output.setItemMeta(meta);
            event.setResult(output);
            input.view().setRepairCost(0);
            break;
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        Input input = inputs.get(event.getWhoClicked().getUniqueId());
        if (input == null || input.inventory() != event.getView().getTopInventory()) return;
        event.setCancelled(true);
        if (event.getRawSlot() != 2 || !event.isLeftClick() || event.isShiftClick()) return;
        String value = input.view().getRenameText();
        if (value == null || value.isBlank() || value.length() > 256) return;
        if (!input.submitted().compareAndSet(false, true)) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!inputs.remove(input.player().getUniqueId(), input)) return;
            input.inventory().clear();
            if (input.player().isOnline()) {
                input.player().closeInventory(); input.submit().accept(value.trim());
            }
        });
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        Input input = inputs.get(event.getWhoClicked().getUniqueId());
        if (input != null && input.inventory() == event.getView().getTopInventory()) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void close(InventoryCloseEvent event) {
        Input input = inputs.get(event.getPlayer().getUniqueId());
        if (input == null || input.inventory() != event.getInventory()) return;
        inputs.remove(event.getPlayer().getUniqueId(), input);
        input.inventory().clear();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (input.player().isOnline() && input.player().getOpenInventory().getType() == org.bukkit.event.inventory.InventoryType.CRAFTING)
                input.back().run();
        });
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void drop(PlayerDropItemEvent event) {
        if (inputs.containsKey(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) {
        Input input = inputs.remove(event.getPlayer().getUniqueId());
        if (input != null) input.inventory().clear();
    }
    @EventHandler(priority = EventPriority.LOWEST)
    public void disable(PluginDisableEvent event) {
        if (event.getPlugin() != plugin) return;
        for (Input input : inputs.values()) input.inventory().clear();
        inputs.clear();
    }
}
