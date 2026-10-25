package cerberooz.cerberooz.strafeSMPCore.battle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;

/** On-demand admin views: no polling, chunk loading or database queries to render cells. */
public final class ArenaAdminMenu implements Listener {
    private final JavaPlugin plugin;
    private final BattleService battles;
    private static final int PAGE_SIZE = 28;

    public ArenaAdminMenu(JavaPlugin plugin, BattleService battles) {
        this.plugin = plugin;
        this.battles = battles;
    }

    private static final class Menu implements InventoryHolder {
        Inventory inventory;
        final int page;
        final String detail;
        final Map<Integer, String> cells = new HashMap<>();
        int pages;
        boolean busy;
        String confirm;
        Menu(int page, String detail) { this.page = page; this.detail = detail; }
        public Inventory getInventory() { return inventory; }
    }

    private static Component text(String value, NamedTextColor color) {
        return Component.text(value, color).decoration(TextDecoration.ITALIC, false);
    }

    private static Component detail(String label, String value) {
        return text(label + ": ", NamedTextColor.AQUA).append(text(value, NamedTextColor.WHITE));
    }

    private static ItemStack item(Material material, String title, List<Component> lore) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta();
        meta.displayName(text(title, NamedTextColor.AQUA).decorate(TextDecoration.BOLD));
        meta.lore(lore);
        item.setItemMeta(meta);
        return item;
    }

    private static Material material(String state) {
        return switch (state) {
            case "READY" -> Material.LIME_CONCRETE;
            case "RESERVED", "IN_USE" -> Material.BLUE_CONCRETE;
            case "CAPTURING", "NEW" -> Material.LIGHT_BLUE_CONCRETE;
            case "RESETTING" -> Material.YELLOW_CONCRETE;
            case "EDITING" -> Material.ORANGE_CONCRETE;
            case "RECAPTURING" -> Material.CYAN_CONCRETE;
            case "RETIRED" -> Material.GRAY_CONCRETE;
            default -> Material.RED_CONCRETE;
        };
    }

    private static NamedTextColor stateColor(String state) {
        return switch (state) {
            case "READY" -> NamedTextColor.GREEN;
            case "IN_USE", "RESERVED", "CAPTURING", "NEW" -> NamedTextColor.AQUA;
            case "RESETTING" -> NamedTextColor.YELLOW;
            case "EDITING" -> NamedTextColor.GOLD;
            case "RECAPTURING" -> NamedTextColor.AQUA;
            case "RETIRED" -> NamedTextColor.GRAY;
            default -> NamedTextColor.RED;
        };
    }

    private static List<Component> lore(ArenaCellService.CellInfo cell) {
        List<Component> lines = new ArrayList<>();
        lines.add(text("Status: ", NamedTextColor.AQUA)
                .append(text(cell.state().replace('_', ' '), stateColor(cell.state()))));
        lines.add(detail("Biome", cell.biome().isBlank() ? "Not yet sampled" : cell.biome().replace('_', ' ')));
        lines.add(detail("Footprint", cell.size() + " × " + cell.size()));
        lines.add(detail("Origin", cell.minX() + ", " + cell.minZ()));
        lines.add(detail("Surface water", String.format(Locale.ROOT, "%.1f%%", cell.water())));
        if (!cell.reason().isBlank()) {
            lines.add(Component.empty());
            lines.add(text("Details", NamedTextColor.AQUA).decorate(TextDecoration.BOLD));
            StringBuilder line = new StringBuilder();
            for (String word : cell.reason().split("\\s+")) {
                if (!line.isEmpty() && line.length() + word.length() + 1 > 46) {
                    lines.add(text(line.toString(), NamedTextColor.WHITE)); line.setLength(0);
                }
                if (!line.isEmpty()) line.append(' ');
                line.append(word);
            }
            if (!line.isEmpty()) lines.add(text(line.toString(), NamedTextColor.WHITE));
        }
        return lines;
    }

    public static void open(Player player, BattleService battles, int requestedPage) {
        if (!player.hasPermission("strafesmpcore.admin")) return;
        var engine = battles.arenaCells();
        var cells = engine.cells();
        int pages = Math.max(1, (cells.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(1, Math.min(requestedPage, pages));
        Menu menu = new Menu(page, null); menu.pages = pages;
        menu.inventory = Bukkit.createInventory(menu, 54, text("Arena Manager • " + page + "/" + pages, NamedTextColor.BLUE));
        ItemStack filler = item(Material.BLUE_STAINED_GLASS_PANE, " ", List.of());
        for (int slot = 0; slot < 54; slot++) menu.inventory.setItem(slot, filler);
        long active = cells.stream().filter(c -> Set.of("IN_USE", "RESERVED").contains(c.state())).count();
        long disabled = cells.stream().filter(c -> c.state().startsWith("DISABLED") || c.state().equals("RETIRED")).count();
        menu.inventory.setItem(4, item(Material.COMPASS, "Arena overview", List.of(
                detail("Total cells", Integer.toString(cells.size())), detail("Available now", Integer.toString(engine.readyCount())),
                detail("Active", Long.toString(active)), detail("Disabled / retired", Long.toString(disabled)),
                detail("Service", engine.status()), Component.empty(),
                text("Green: ready • Blue: active", NamedTextColor.WHITE),
                text("Light blue: preparing • Yellow: restoring", NamedTextColor.WHITE),
                text("Orange: editing • Cyan: recapturing", NamedTextColor.WHITE),
                text("Red: disabled • Gray: retired", NamedTextColor.WHITE))));
        int start = (page - 1) * PAGE_SIZE;
        for (int index = start; index < Math.min(start + PAGE_SIZE, cells.size()); index++) {
            var cell = cells.get(index);
            int local = index - start, slot = 10 + (local / 7) * 9 + local % 7;
            var lines = lore(cell); lines.add(Component.empty());
            lines.add(text("Click to manage this arena", NamedTextColor.AQUA));
            menu.inventory.setItem(slot, item(material(cell.state()), cell.id(), lines));
            menu.cells.put(slot, cell.id());
        }
        if (cells.isEmpty()) menu.inventory.setItem(22, item(Material.BARRIER, "No arena cells", List.of(
                text("Registry is loading or unavailable.", NamedTextColor.WHITE),
                text("Check the console for preparation errors.", NamedTextColor.WHITE))));
        if (page > 1) menu.inventory.setItem(45, item(Material.ARROW, "Previous page", List.of()));
        menu.inventory.setItem(48, item(Material.BARRIER, "Close", List.of()));
        menu.inventory.setItem(49, item(Material.CLOCK, "Refresh arenas", List.of(text("Click to update this view", NamedTextColor.WHITE))));
        if (page < pages) menu.inventory.setItem(53, item(Material.ARROW, "Next page", List.of()));
        player.openInventory(menu.inventory);
    }

    private void openDetail(Player player, String id, int page) {
        var cell = battles.arenaCells().cells().stream().filter(c -> c.id().equals(id)).findFirst().orElse(null);
        if (cell == null) { open(player, battles, page); return; }
        Menu menu = new Menu(page, id);
        menu.inventory = Bukkit.createInventory(menu, 27, text("Arena • " + id, NamedTextColor.BLUE));
        ItemStack filler = item(Material.BLUE_STAINED_GLASS_PANE, " ", List.of());
        for (int slot = 0; slot < 27; slot++) menu.inventory.setItem(slot, filler);
        menu.inventory.setItem(13, item(material(cell.state()), id, lore(cell)));
        menu.inventory.setItem(11, item(Material.ENDER_PEARL, "Visit arena", List.of(
                text("Active match: join as a spectator.", NamedTextColor.WHITE),
                text("Idle ready / disabled cell: inspect terrain.", NamedTextColor.WHITE),
                text("Edit mode: visit to build or use FAWE.", NamedTextColor.WHITE),
                text("Preparing or restoring cells cannot be visited.", NamedTextColor.GRAY))));
        boolean disabled = cell.state().startsWith("DISABLED");
        boolean editing = cell.state().equals("EDITING"), capturing = cell.state().equals("RECAPTURING");
        if (!cell.state().equals("RETIRED") && !editing && !capturing) menu.inventory.setItem(15, item(
                disabled ? Material.LIME_CONCRETE : Material.RED_CONCRETE,
                disabled ? "Enable / retry preparation" : "Disable arena",
                List.of(text(disabled ? "Revalidate or restore before reuse." : "Exclude from future matchmaking.", NamedTextColor.WHITE),
                        text("An ongoing match may finish.", NamedTextColor.GRAY))));
        if (cell.state().equals("READY") || disabled) menu.inventory.setItem(4, item(Material.WRITABLE_BOOK, "Enter edit mode", List.of(
                text("Remove this arena from matchmaking.", NamedTextColor.WHITE),
                text("Admin block edits become available.", NamedTextColor.WHITE),
                text("Edit mode survives restarts.", NamedTextColor.GRAY))));
        if (editing) {
            menu.inventory.setItem(4, item(Material.WRITABLE_BOOK, "Edit mode active", List.of(
                    text("Visit this arena and edit its terrain.", NamedTextColor.WHITE),
                    text("Then leave using /spawn and reopen this menu.", NamedTextColor.WHITE))));
            menu.inventory.setItem(21, item(Material.STRUCTURE_BLOCK, "Recapture edited terrain", List.of(
                    text("Save the edited terrain as the new reset template.", NamedTextColor.WHITE),
                    text("Everyone must leave the cell first.", NamedTextColor.WHITE),
                    text("The previous template is kept as a backup.", NamedTextColor.GRAY))));
            menu.inventory.setItem(23, item(Material.TNT, "Discard edits", List.of(
                    text("Restore the previously saved terrain.", NamedTextColor.WHITE),
                    text("Everyone must leave the cell first.", NamedTextColor.WHITE))));
        }
        if (capturing) menu.inventory.setItem(4, item(Material.CLOCK, "Recapturing edited terrain", List.of(
                text("This arena is unavailable until saving completes.", NamedTextColor.WHITE),
                text("Refresh this view to see progress.", NamedTextColor.WHITE))));
        menu.inventory.setItem(26, item(Material.CLOCK, "Refresh arena", List.of()));
        menu.inventory.setItem(22, item(Material.ARROW, "Back to arenas", List.of()));
        player.openInventory(menu.inventory);
    }

    private void openConfirmation(Player player, Menu previous, String action) {
        Menu menu = new Menu(previous.page, previous.detail); menu.confirm = action;
        String title = switch (action) { case "edit" -> "Enter edit mode?"; case "recapture" -> "Save edited terrain?"; default -> "Discard terrain edits?"; };
        menu.inventory = Bukkit.createInventory(menu, 27, text(title, NamedTextColor.BLUE));
        menu.inventory.setItem(11, item(Material.LIME_CONCRETE, "Confirm", List.of(
                text(action.equals("edit") ? "This arena will stay out of matchmaking."
                        : action.equals("recapture") ? "Future resets will use the edited terrain."
                        : "Unsaved terrain edits will be replaced.", NamedTextColor.WHITE))));
        menu.inventory.setItem(13, item(Material.PAPER, menu.detail, List.of()));
        menu.inventory.setItem(15, item(Material.RED_CONCRETE, "Cancel", List.of()));
        player.openInventory(menu.inventory);
    }

    private void maintain(Player player, Menu menu) {
        var engine = battles.arenaCells();
        menu.busy = true;
        var update = switch (menu.confirm) {
            case "edit" -> engine.beginEdit(menu.detail);
            case "recapture" -> engine.recapture(menu.detail);
            default -> engine.discardEdits(menu.detail);
        };
        update.whenComplete((changed, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                menu.busy = false;
                if (!player.isOnline() || !player.hasPermission("strafesmpcore.admin")) return;
                Throwable cause = error;
                while (cause != null && cause.getCause() != null) cause = cause.getCause();
                String message = error != null ? Objects.toString(cause.getMessage(), "Arena update failed. Check the console.")
                        : !Boolean.TRUE.equals(changed) ? "Arena no longer exists."
                        : switch (menu.confirm) {
                            case "edit" -> "Edit mode saved. Use Visit arena to edit the terrain.";
                            case "recapture" -> "Recapture queued. Refresh the arena view to check progress.";
                            default -> "Edits discarded. The previous template is queued for restoration.";
                        };
                player.sendMessage(text(message, error != null ? NamedTextColor.RED : NamedTextColor.AQUA));
                if (player.getOpenInventory().getTopInventory().getHolder() == menu) openDetail(player, menu.detail, menu.page);
            });
        });
    }

    @EventHandler
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !player.hasPermission("strafesmpcore.admin")
                || menu.busy || event.getRawSlot() < 0 || event.getRawSlot() >= menu.inventory.getSize()) return;
        int slot = event.getRawSlot();
        // Inventory mutations and teleports run after the click event has finished.
        menu.busy = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            menu.busy = false;
            if (!player.isOnline() || !player.hasPermission("strafesmpcore.admin")
                    || player.getOpenInventory().getTopInventory().getHolder() != menu) return;
            if (menu.confirm != null) {
                if (slot == 11) maintain(player, menu);
                else if (slot == 15) openDetail(player, menu.detail, menu.page);
            } else if (menu.detail == null) {
                if (menu.cells.containsKey(slot)) openDetail(player, menu.cells.get(slot), menu.page);
                else if (slot == 45 && menu.page > 1) open(player, battles, menu.page - 1);
                else if (slot == 53 && menu.page < menu.pages) open(player, battles, menu.page + 1);
                else if (slot == 49) open(player, battles, menu.page);
                else if (slot == 48) player.closeInventory();
            } else if (slot == 22) open(player, battles, menu.page);
            else if (slot == 26) openDetail(player, menu.detail, menu.page);
            else if (slot == 4 || slot == 21 || slot == 23) {
                var cell = battles.arenaCells().cells().stream().filter(c -> c.id().equals(menu.detail)).findFirst().orElse(null);
                if (cell == null) return;
                if (slot == 4 && (cell.state().equals("READY") || cell.state().startsWith("DISABLED"))) openConfirmation(player, menu, "edit");
                else if (cell.state().equals("EDITING") && slot != 4) openConfirmation(player, menu, slot == 21 ? "recapture" : "discard");
            }
            else if (slot == 11) { player.closeInventory(); battles.visitArenaCell(player, menu.detail); }
            else if (slot == 15) {
                var engine = battles.arenaCells();
                var cell = engine.cells().stream().filter(c -> c.id().equals(menu.detail)).findFirst().orElse(null);
                if (cell == null || cell.state().equals("RETIRED")) return;
                menu.busy = true;
                boolean enable = cell.state().startsWith("DISABLED");
                var update = enable ? engine.enable(menu.detail) : engine.disable(menu.detail);
                update.whenComplete((changed, error) -> {
                    if (!plugin.isEnabled()) return;
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        menu.busy = false;
                        if (!player.isOnline() || !player.hasPermission("strafesmpcore.admin")) return;
                        player.sendMessage(text(error != null ? "Arena update failed. Check the console."
                                : !Boolean.TRUE.equals(changed) ? "Arena no longer exists."
                                : enable ? "Arena queued for validation / restoration." : "Arena disabled for future matches.",
                                error != null ? NamedTextColor.RED : NamedTextColor.AQUA));
                        if (player.getOpenInventory().getTopInventory().getHolder() == menu) openDetail(player, menu.detail, menu.page);
                    });
                });
            }
        });
    }

    @EventHandler
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) event.setCancelled(true);
    }
}
