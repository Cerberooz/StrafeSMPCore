package cerberooz.cerberooz.strafeSMPCore.pack;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.stream.Stream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Administrative pack definitions, asset selection and bounded asynchronous publication. */
public final class PackEditor implements Listener, AutoCloseable {
    private static final List<String> COMMANDS = List.of("editor", "create", "item", "model", "setmodel",
            "settexture", "setblockmodel", "setblocktexture", "equipment", "cmd", "delete", "reload", "build", "repair",
            "guis", "setguitexture", "guiheight", "guiascent", "guichar", "guioffset", "guiadvance", "guirows", "guilegacy", "guititle", "preview");
    private static final List<String> MATERIALS = Arrays.stream(Material.values())
            .filter(material -> !material.isLegacy() && material.isItem() && !material.isAir())
            .map(material -> material.getKey().getKey()).sorted().toList();
    private static final List<String> TEMPLATES = Stream.concat(Stream.of("generated", "handheld", "cube"),
            MATERIALS.stream().map(name -> "minecraft:item/" + name)).toList();
    private final JavaPlugin plugin;
    private final ManagedPackStore store;
    private final ExecutorService worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), job -> {
                Thread thread = new Thread(job, "Strafe-PackEditor");
                thread.setDaemon(true);
                return thread;
            });
    private final Map<UUID, Prompt> prompts = new ConcurrentHashMap<>();
    private volatile ManagedPackStore.Snapshot snapshot = ManagedPackStore.Snapshot.empty();
    private boolean busy;
    private boolean reloadRequested;
    private org.bukkit.scheduler.BukkitTask rebuildTask;
    private volatile boolean closed;

    private record Prompt(String id, String field, long expiresAt) {}
    private static final class Menu implements InventoryHolder {
        final ManagedPackStore.Snapshot snapshot;
        final String id, field;
        final int page;
        final List<String> options;
        final Inventory inventory;
        final boolean gui;
        Menu(ManagedPackStore.Snapshot snapshot, String id, String field, int page, List<String> options, String title) {
            this(snapshot, id, field, page, options, title, id != null && snapshot.guis().containsKey(id));
        }
        Menu(ManagedPackStore.Snapshot snapshot, String id, String field, int page, List<String> options, String title, boolean gui) {
            this.snapshot = snapshot; this.id = id; this.field = field; this.page = page; this.options = options;
            this.gui = gui;
            inventory = Bukkit.createInventory(this, 54, Component.text(title, NamedTextColor.DARK_AQUA));
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class PreviewHolder implements InventoryHolder {
        Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }

    public PackEditor(JavaPlugin plugin) {
        this.plugin = plugin;
        store = new ManagedPackStore(plugin.getDataFolder().toPath());
        Bukkit.getPluginManager().registerEvents(this, plugin);
        VanillaBlockModels.attach(plugin, this);
        LegacyGuiFonts.attach(plugin, this, () -> snapshot.guis().values());
        Bukkit.getScheduler().runTaskLater(plugin, () -> work(null, null, null, null), 80);
    }

    public static boolean admin(CommandSender sender) {
        return sender.isOp() || sender.hasPermission("strafesmpcore.admin");
    }

    public boolean command(CommandSender sender, String[] args) {
        if (!admin(sender)) { tell(sender, "No permission."); return true; }
        if (!plugin.getConfig().getBoolean("modules.pack-manager.enabled", true)) { tell(sender, "Pack manager is disabled."); return true; }
        String action = args.length < 2 ? "editor" : args[1].toLowerCase(Locale.ROOT);
        if (action.equals("editor")) {
            if (!(sender instanceof Player player)) { tell(sender, "Players only."); return true; }
            if (args.length > 3) { usage(sender); return true; }
            prompts.remove(player.getUniqueId());
            if (args.length == 3) openItem(player, args[2]);
            else openList(player, 0);
            return true;
        }
        if (action.equals("reload") || action.equals("build") || action.equals("repair")) {
            if (args.length != 2) usage(sender);
            else work(sender, null, null, null, action.equals("repair"));
            return true;
        }
        if (action.equals("guis") && args.length == 2) {
            if (sender instanceof Player player) openGuiList(player, 0);
            else tell(sender, "Open the GUI list in game.");
            return true;
        }
        if (args.length < 3) { usage(sender); return true; }
        String id = args[2];
        if (action.equals("create") && (args.length == 3 || args.length == 4)) {
            String type = args.length == 4 ? args[3].toLowerCase(Locale.ROOT) : "item";
            if (!type.equals("item") && !type.equals("gui")) { tell(sender, "Usage: /strafe pack create <id> [item|gui]"); return true; }
            work(sender, id, type.equals("gui") ? "create-gui" : "create", "");
            return true;
        }
        if ((action.equals("preview") || action.equals("guititle")) && args.length == 3) {
            if (!snapshot.guis().containsKey(id)) { tell(sender, "GUI not found."); return true; }
            if (action.equals("guititle")) showGuiTitle(sender, id);
            else if (sender instanceof Player player) previewGui(player, id);
            else tell(sender, "Preview a GUI in game.");
            return true;
        }
        if (action.equals("delete") && args.length == 4 && args[3].equalsIgnoreCase("confirm")) {
            work(sender, id, "delete", "");
            return true;
        }
        if (args.length != 4) { usage(sender); return true; }
        String field = field(action);
        if (field == null) { usage(sender); return true; }
        work(sender, id, field, args[3]);
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!admin(sender) || closed || !enabled()) return List.of();
        if (args.length == 2) return matching(COMMANDS, args[1]);
        if (args.length == 3 && !List.of("create", "reload", "build", "repair").contains(args[1].toLowerCase(Locale.ROOT))) {
            return matching(Stream.concat(snapshot.items().keySet().stream(), snapshot.guis().keySet().stream()).toList(), args[2]);
        }
        if (args.length == 4 && args[1].equalsIgnoreCase("create")) return matching(List.of("item", "gui"), args[3]);
        if (args.length == 4 && snapshot.guis().containsKey(args[2])) {
            ManagedGui gui = snapshot.guis().get(args[2]);
            return switch (args[1].toLowerCase(Locale.ROOT)) {
                case "setguitexture" -> matching(withNone(snapshot.catalog().completions().getOrDefault("textures", List.of())), args[3]);
                case "guiheight" -> matching(List.of(Integer.toString(gui.height())), args[3]);
                case "guiascent" -> matching(List.of(Integer.toString(gui.ascent())), args[3]);
                case "guichar" -> matching(List.of(gui.code()), args[3]);
                case "guioffset" -> matching(List.of(Integer.toString(gui.offset())), args[3]);
                case "guiadvance" -> matching(List.of(Integer.toString(gui.advance())), args[3]);
                case "guirows" -> matching(List.of("1", "2", "3", "4", "5", "6"), args[3]);
                case "guilegacy" -> matching(List.of("true", "false"), args[3]);
                case "delete" -> matching(List.of("confirm"), args[3]);
                default -> List.of();
            };
        }
        if (args.length != 4 || !snapshot.items().containsKey(args[2])) return List.of();
        return switch (args[1].toLowerCase(Locale.ROOT)) {
            case "item" -> matching(MATERIALS, args[3]);
            case "model" -> matching(TEMPLATES, args[3]);
            case "setmodel", "setblockmodel" -> matching(withNone(snapshot.catalog().completions().getOrDefault("models", List.of())), args[3]);
            case "settexture", "setblocktexture" -> matching(withNone(snapshot.catalog().completions().getOrDefault("textures", List.of())), args[3]);
            case "equipment" -> matching(withNone(snapshot.catalog().completions().getOrDefault("equipment", List.of())), args[3]);
            case "cmd" -> matching(List.of(Integer.toString(snapshot.items().get(args[2]).cmd())), args[3]);
            case "delete" -> matching(List.of("confirm"), args[3]);
            default -> List.of();
        };
    }

    public void reload() {
        if (busy) reloadRequested = true;
        else work(null, null, null, null);
    }

    private boolean enabled() { return plugin.getConfig().getBoolean("modules.pack-manager.enabled", true); }

    private void work(CommandSender sender, String id, String field, String value) {
        work(sender, id, field, value, false);
    }

    private void work(CommandSender sender, String id, String field, String value, boolean repair) {
        if (closed || !enabled()) return;
        if (busy) {
            if (sender != null) tell(sender, "Pack editor is updating. Try again shortly.");
            return;
        }
        Plugin oraxen = Bukkit.getPluginManager().getPlugin("Oraxen");
        Path destination = oraxen != null && oraxen.isEnabled() ? oraxen.getDataFolder().toPath().toAbsolutePath().normalize() : null;
        if (repair && destination == null) { tell(sender, "Enable Oraxen before repairing published pack files."); return; }
        busy = true;
        if (sender != null) tell(sender, "Updating pack…");
        worker.execute(() -> {
            ManagedPackStore.Snapshot result = null;
            Exception failure = null;
            try { result = repair ? store.repair(destination) : store.run(destination, id, field, value); }
            catch (Exception error) { failure = error; }
            ManagedPackStore.Snapshot finished = result;
            Exception error = failure;
            onMain(() -> {
                busy = false;
                if (error != null) {
                    plugin.getLogger().log(Level.WARNING, "Pack manager update failed.", error);
                    if (available(sender)) tell(sender, error.getMessage() == null ? "Pack update failed. See console." : error.getMessage());
                    if (reloadRequested) { reloadRequested = false; reload(); }
                    return;
                }
                snapshot = finished;
                if (destination != null && oraxen.isEnabled()) {
                    if (rebuildTask != null) rebuildTask.cancel();
                    // Coalesce edits: avoid rebuilding the whole pack for each field in a command sequence.
                    rebuildTask = Bukkit.getScheduler().runTaskLater(plugin, () -> rebuild(oraxen), 60);
                }
                if (reloadRequested) { reloadRequested = false; reload(); }
                if (available(sender)) {
                    if (repair) tell(sender, "Pack repaired from pack-manager sources. Replaced exports were backed up under pack-manager/publication-backups.");
                    tell(sender, destination == null ? "Saved. Enable Oraxen to publish the pack." : "Pack merged. Oraxen is rebuilding.");
                    if (sender instanceof Player player && id != null && !field.equals("delete")) openItem(player, id);
                }
            });
        });
    }

    private void rebuild(Plugin oraxen) {
        if (closed || !enabled() || !oraxen.isEnabled()) return;
        if (busy) {
            rebuildTask = Bukkit.getScheduler().runTaskLater(plugin, () -> rebuild(oraxen), 20);
            return;
        }
        rebuildTask = null;
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "oraxen reload configs");
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "oraxen reload items");
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "oraxen reload pack");
    }

    private void openList(Player player, int requested) {
        List<String> ids = List.copyOf(snapshot.items().keySet());
        int page = page(requested, ids.size());
        Menu menu = new Menu(snapshot, null, null, page, ids, "Pack Editor · " + (page + 1));
        for (int slot = 0; slot < 45 && slot + page * 45 < ids.size(); slot++) {
            var item = snapshot.items().get(ids.get(slot + page * 45));
            menu.inventory.setItem(slot, preview(item, item.id(),
                    "Model data: " + item.cmd(), "Click to edit."));
        }
        menu.inventory.setItem(47, icon(Material.LIME_DYE, "Create Item", "Enter its ID in chat."));
        menu.inventory.setItem(48, icon(Material.PAINTING, "Create GUI", "Import a background and configure its font."));
        menu.inventory.setItem(49, icon(Material.CRAFTING_TABLE, "Reload & Build", "Rescan assets and publish changes."));
        menu.inventory.setItem(50, icon(Material.CHEST, "GUI Backgrounds", "Edit inventory title images and font spacing."));
        navigation(menu);
        player.openInventory(menu.inventory);
    }

    private void openItem(Player player, String id) {
        if (snapshot.guis().containsKey(id)) { openGui(player, id); return; }
        ManagedPackStore.Item item = snapshot.items().get(id);
        if (item == null) { tell(player, "Item not found."); openList(player, 0); return; }
        Menu menu = new Menu(snapshot, id, null, 0, List.of(), "Pack Item · " + id);
        menu.inventory.setItem(10, preview(item, "Base Material", item.material().name(), "Click to choose."));
        menu.inventory.setItem(12, icon(Material.ITEM_FRAME, "Item Model", empty(filename(item.model()), item.parent()), "Choose a JSON from models/."));
        menu.inventory.setItem(14, icon(Material.PAINTING, "Item Texture", empty(filename(item.texture()), "Vanilla or imported model texture"),
                "Choose a PNG from textures/.", "The item model is generated automatically."));
        menu.inventory.setItem(16, icon(Material.PAPER, "Custom Model Data", Integer.toString(item.cmd()), "Click to enter a number."));
        menu.inventory.setItem(19, icon(Material.STONE, "Placed Block Model", empty(filename(item.blockModel()), "Not assigned"),
                "Independent from the item model."));
        menu.inventory.setItem(21, icon(Material.GRASS_BLOCK, "Placed Block Texture", empty(filename(item.blockTexture()), "Not assigned"),
                "Generates a separate cube block model."));
        menu.inventory.setItem(23, icon(Material.DIAMOND_CHESTPLATE, "Armor / Wings Model", empty(filename(item.equipment()), "Not assigned"),
                "Choose an equipment definition JSON."));
        menu.inventory.setItem(25, icon(Material.BOOK, "Item Template", item.parent(), "Choose generated, handheld or a vanilla model."));
        menu.inventory.setItem(37, icon(Material.CHEST, "Get Item", "Take a copy of this Oraxen item."));
        menu.inventory.setItem(40, icon(Material.RED_DYE, "Delete Definition", "Shift + right-click to delete.",
                "Placed custom blocks should be removed before deleting their definition."));
        menu.inventory.setItem(45, icon(Material.ARROW, "Back", "Return to the item list."));
        menu.inventory.setItem(53, icon(Material.BARRIER, "Close"));
        player.openInventory(menu.inventory);
    }

    private void openGuiList(Player player, int requested) {
        List<String> ids = List.copyOf(snapshot.guis().keySet());
        int page = page(requested, ids.size());
        Menu menu = new Menu(snapshot, null, null, page, ids, "Pack GUIs · " + (page + 1), true);
        for (int slot = 0; slot < 45 && slot + page * 45 < ids.size(); slot++) {
            var gui = snapshot.guis().get(ids.get(slot + page * 45));
            menu.inventory.setItem(slot, icon(Material.PAINTING, gui.id(), empty(filename(gui.texture()), "No texture assigned"),
                    gui.rows() + " rows · " + gui.code(), "Click to edit."));
        }
        menu.inventory.setItem(47, icon(Material.LIME_DYE, "Create GUI", "Enter its ID in chat."));
        menu.inventory.setItem(49, icon(Material.CRAFTING_TABLE, "Reload & Build"));
        menu.inventory.setItem(50, icon(Material.DIAMOND_SWORD, "Items & Blocks", "Return to item definitions."));
        navigation(menu);
        player.openInventory(menu.inventory);
    }

    private void openGui(Player player, String id) {
        ManagedGui gui = snapshot.guis().get(id);
        if (gui == null) { openGuiList(player, 0); return; }
        Menu menu = new Menu(snapshot, id, null, 0, List.of(), "Pack GUI · " + id);
        menu.inventory.setItem(10, icon(Material.PAINTING, "GUI Texture", empty(filename(gui.texture()), "Not assigned"), "Choose a PNG from textures/."));
        menu.inventory.setItem(12, icon(Material.PAPER, "Image Height", gui.height() + " pixels", "Font rendering height, not PNG file height."));
        menu.inventory.setItem(14, icon(Material.ARROW, "Vertical Ascent", gui.ascent() + " pixels", "Adjust the background's vertical position."));
        menu.inventory.setItem(16, icon(Material.NAME_TAG, "Font Character", gui.code(), "Enter a private-use code such as U+EB02."));
        menu.inventory.setItem(19, icon(Material.ARROW, "Left Offset", gui.offset() + " pixels", "Spacing before the background."));
        menu.inventory.setItem(21, icon(Material.ARROW, "After Offset", gui.advance() + " pixels", "Spacing before ordinary title text resumes."));
        menu.inventory.setItem(23, icon(Material.CHEST, "Menu Rows", gui.rows() + " rows", "Used by the inventory preview."));
        menu.inventory.setItem(25, icon(Material.BOOK, "Copy GUI Title", gui.font(), "Copy the MiniMessage snippet for another menu."));
        menu.inventory.setItem(31, icon(Material.NAME_TAG, "Legacy Menu Titles", gui.legacyTitle() ? "Enabled" : "Disabled", "Click to toggle raw glyph support for DeluxeMenus."));
        menu.inventory.setItem(37, icon(Material.ENDER_EYE, "Preview GUI", "Uses the background when your Strafe pack is loaded.", "Otherwise shows a plain inventory title."));
        menu.inventory.setItem(40, icon(Material.RED_DYE, "Delete GUI", "Shift + right-click to delete this definition."));
        menu.inventory.setItem(45, icon(Material.ARROW, "Back", "Return to GUI backgrounds."));
        menu.inventory.setItem(53, icon(Material.BARRIER, "Close"));
        player.openInventory(menu.inventory);
    }

    /** MiniMessage prefix for menu plugins; callers append their normal title after this snippet. */
    public String guiTitleSnippet(String id) {
        ManagedGui gui = snapshot.guis().get(id);
        return enabled() && gui != null ? gui.titleSnippet() : "";
    }

    /** Legacy title prefix for DeluxeMenus; emitted only for explicitly exported glyphs. */
    public String guiLegacyTitleSnippet(String id) {
        ManagedGui gui = snapshot.guis().get(id);
        return enabled() && gui != null && gui.legacyTitle() && !gui.texture().isEmpty()
                ? "&r&f" + gui.glyphs() + "&r" : "";
    }

    /** Player-aware title for other Core menus. Pack-free clients keep the ordinary inventory title. */
    public Component guiTitle(UUID playerId, String id, Component title) {
        ManagedGui gui = snapshot.guis().get(id);
        if (!enabled() || gui == null || gui.texture().isEmpty()
                || !(plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core)
                || !core.isResourcePackLoaded(playerId)) return title;
        return Component.text(gui.glyphs(), NamedTextColor.WHITE).font(Key.key(gui.font()))
                .decoration(TextDecoration.ITALIC, false).decoration(TextDecoration.BOLD, false)
                .append(title.font(Key.key("minecraft:default")));
    }

    private void showGuiTitle(CommandSender sender, String id) {
        String snippet = guiTitleSnippet(id);
        if (snippet.isEmpty()) { tell(sender, "Assign a GUI texture first."); return; }
        sender.sendMessage(Component.text("Copy GUI title · " + id, NamedTextColor.AQUA)
                .clickEvent(ClickEvent.copyToClipboard(snippet)).hoverEvent(Component.text(snippet)));
        tell(sender, "Use this MiniMessage prefix before the menu title, or %strafesmpcore_gui_" + id + "%.");
        if (!guiLegacyTitleSnippet(id).isEmpty())
            tell(sender, "For DeluxeMenus, use %strafesmpcore_gui_legacy_" + id + "% before the title instead.");
        if (!(sender instanceof Player)) sender.sendMessage(snippet);
    }

    private void previewGui(Player player, String id) {
        ManagedGui gui = snapshot.guis().get(id);
        if (gui == null) return;
        Component title = Component.text("Preview · " + id, NamedTextColor.WHITE);
        Component rendered = guiTitle(player.getUniqueId(), id, title);
        if (rendered == title) tell(player, "Showing the plain preview. Apply the rebuilt pack with /pack on to see the background.");
        PreviewHolder holder = new PreviewHolder();
        holder.inventory = Bukkit.createInventory(holder, gui.rows() * 9, rendered);
        player.openInventory(holder.inventory);
    }

    private void pick(Player player, String id, String field, int requested) {
        List<String> options = switch (field) {
            case "material" -> MATERIALS;
            case "item.parent" -> TEMPLATES;
            case "item.model", "block.model" -> withNone(snapshot.catalog().models());
            case "item.texture", "block.texture", "gui.texture" -> withNone(snapshot.catalog().textures());
            case "equipment.model" -> withNone(snapshot.catalog().equipment());
            default -> List.of();
        };
        int page = page(requested, options.size());
        Menu menu = new Menu(snapshot, id, field, page, options, "Select " + field + " · " + (page + 1));
        for (int slot = 0; slot < 45 && slot + page * 45 < options.size(); slot++) {
            String option = options.get(slot + page * 45);
            Material material = field.equals("material") ? Material.matchMaterial(option) : Material.PAPER;
            menu.inventory.setItem(slot, icon(material, field.equals("material") || field.equals("item.parent") ? option : filename(option),
                    option, "Click to select."));
        }
        navigation(menu);
        player.openInventory(menu.inventory);
    }

    private void navigation(Menu menu) {
        if (menu.page > 0) menu.inventory.setItem(45, icon(Material.ARROW, "Previous Page"));
        if ((menu.page + 1) * 45 < menu.options.size()) menu.inventory.setItem(46, icon(Material.ARROW, "Next Page"));
        if (menu.id != null) menu.inventory.setItem(49, icon(Material.ARROW, "Back"));
        menu.inventory.setItem(53, icon(Material.BARRIER, "Close"));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof PreviewHolder) { event.setCancelled(true); return; }
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || event.getRawSlot() < 0 || event.getRawSlot() >= 54) return;
        if (!admin(player)) { player.closeInventory(); return; }
        int slot = event.getRawSlot();
        ClickType click = event.getClick();
        if (click != ClickType.LEFT && click != ClickType.RIGHT && click != ClickType.SHIFT_RIGHT) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (closed || !player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != menu) return;
            if (!admin(player) || !enabled()) { player.closeInventory(); return; }
            if (slot == 53) { player.closeInventory(); return; }
            if (snapshot != menu.snapshot) {
                tell(player, "Pack changed. Menu refreshed.");
                openList(player, 0);
                return;
            }
            if (menu.field != null) {
                if (slot < 45 && slot + menu.page * 45 < menu.options.size()) {
                    work(player, menu.id, menu.field, menu.options.get(slot + menu.page * 45));
                } else if (slot == 45) pick(player, menu.id, menu.field, menu.page - 1);
                else if (slot == 46) pick(player, menu.id, menu.field, menu.page + 1);
                else if (slot == 49) openItem(player, menu.id);
            } else if (menu.id == null) {
                if (slot < 45 && slot + menu.page * 45 < menu.options.size()) openItem(player, menu.options.get(slot + menu.page * 45));
                else if (slot == 45) { if (menu.gui) openGuiList(player, menu.page - 1); else openList(player, menu.page - 1); }
                else if (slot == 46) { if (menu.gui) openGuiList(player, menu.page + 1); else openList(player, menu.page + 1); }
                else if (slot == 47) prompt(player, null, menu.gui ? "create-gui" : "create", "Enter a lowercase ID, or cancel.");
                else if (slot == 48 && !menu.gui) prompt(player, null, "create-gui", "Enter a lowercase GUI ID, or cancel.");
                else if (slot == 49) work(player, null, null, null);
                else if (slot == 50) { if (menu.gui) openList(player, 0); else openGuiList(player, 0); }
            } else if (menu.gui) {
                switch (slot) {
                    case 10 -> pick(player, menu.id, "gui.texture", 0);
                    case 12 -> prompt(player, menu.id, "gui.height", "Enter image height (1–1024), or cancel.");
                    case 14 -> prompt(player, menu.id, "gui.ascent", "Enter vertical ascent, or cancel.");
                    case 16 -> prompt(player, menu.id, "gui.character", "Enter a private-use character (e.g. U+EB02), or cancel.");
                    case 19 -> prompt(player, menu.id, "gui.offset", "Enter spacing before the image (-1024–1024), or cancel.");
                    case 21 -> prompt(player, menu.id, "gui.advance", "Enter spacing after the image (-1024–1024), or cancel.");
                    case 23 -> prompt(player, menu.id, "gui.rows", "Enter menu rows (1–6), or cancel.");
                    case 25 -> showGuiTitle(player, menu.id);
                    case 31 -> work(player, menu.id, "gui.legacy-title", Boolean.toString(!snapshot.guis().get(menu.id).legacyTitle()));
                    case 37 -> previewGui(player, menu.id);
                    case 40 -> { if (click == ClickType.SHIFT_RIGHT) work(player, menu.id, "delete", ""); }
                    case 45 -> openGuiList(player, 0);
                    default -> { }
                }
            } else {
                switch (slot) {
                    case 10 -> pick(player, menu.id, "material", 0);
                    case 12 -> pick(player, menu.id, "item.model", 0);
                    case 14 -> pick(player, menu.id, "item.texture", 0);
                    case 16 -> prompt(player, menu.id, "custom-model-data", "Enter custom model data, or cancel.");
                    case 19 -> pick(player, menu.id, "block.model", 0);
                    case 21 -> pick(player, menu.id, "block.texture", 0);
                    case 23 -> pick(player, menu.id, "equipment.model", 0);
                    case 25 -> pick(player, menu.id, "item.parent", 0);
                    case 37 -> give(player, menu.id);
                    case 40 -> { if (click == ClickType.SHIFT_RIGHT) work(player, menu.id, "delete", ""); }
                    case 45 -> openList(player, 0);
                    default -> { }
                }
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu
                || event.getView().getTopInventory().getHolder() instanceof PreviewHolder) event.setCancelled(true);
    }

    private void prompt(Player player, String id, String field, String text) {
        prompts.put(player.getUniqueId(), new Prompt(id, field, System.currentTimeMillis() + 60000));
        player.closeInventory();
        tell(player, text);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void input(AsyncPlayerChatEvent event) {
        Prompt prompt = prompts.get(event.getPlayer().getUniqueId());
        if (prompt == null) return;
        if (System.currentTimeMillis() > prompt.expiresAt()) {
            prompts.remove(event.getPlayer().getUniqueId(), prompt);
            return;
        }
        event.setCancelled(true);
        event.getRecipients().clear();
        String input = event.getMessage().trim();
        onMain(() -> {
            Player player = event.getPlayer();
            if (!prompts.remove(player.getUniqueId(), prompt) || !player.isOnline() || !admin(player)) return;
            if (input.equalsIgnoreCase("cancel")) {
                if (prompt.id() == null) openList(player, 0);
                else openItem(player, prompt.id());
                return;
            }
            work(player, prompt.field().startsWith("create") ? input : prompt.id(), prompt.field(), input);
        });
    }

    private void give(Player player, String id) {
        Plugin oraxen = Bukkit.getPluginManager().getPlugin("Oraxen");
        if (oraxen == null || !oraxen.isEnabled()) { tell(player, "Oraxen is unavailable."); return; }
        try {
            ItemStack item = buildOraxenItem(oraxen, ManagedPackStore.ITEM_PREFIX + id);
            if (item == null) { tell(player, "Build the pack before taking this item."); return; }
            player.getInventory().addItem(item.clone()).values().forEach(extra -> player.getWorld().dropItemNaturally(player.getLocation(), extra));
        } catch (ReflectiveOperationException | LinkageError error) {
            tell(player, "Could not create the Oraxen item. See console.");
            plugin.getLogger().log(Level.WARNING, "Could not get managed pack item " + id, error);
        }
    }

    public void applyItemModel(ItemMeta target, Material material, int modelData) {
        if (!enabled()) return;
        for (var definition : snapshot.items().values()) {
            if (definition.material() != material || definition.cmd() != modelData) continue;
            Plugin oraxen = Bukkit.getPluginManager().getPlugin("Oraxen");
            if (oraxen == null || !oraxen.isEnabled()) return;
            try {
                ItemStack template = buildOraxenItem(oraxen, definition.oraxenId());
                if (template == null || template.getType() != material) return;
                ItemMeta source = template.getItemMeta();
                target.setItemModel(NamespacedKey.minecraft(material.getKey().getKey()));
                if (source.hasCustomModelDataComponent())
                    target.setCustomModelDataComponent(source.getCustomModelDataComponent());
            } catch (ReflectiveOperationException | LinkageError error) {
                plugin.getLogger().log(Level.WARNING, "Could not read managed pack model " + definition.id(), error);
            }
            return;
        }
    }

    private static ItemStack buildOraxenItem(Plugin oraxen, String id) throws ReflectiveOperationException {
        Class<?> api = oraxen.getClass().getClassLoader().loadClass("io.th0rgal.oraxen.api.OraxenItems");
        Object builder = api.getMethod("getItemById", String.class).invoke(null, id);
        return builder == null ? null : (ItemStack) builder.getClass().getMethod("build").invoke(builder);
    }

    @EventHandler public void quit(PlayerQuitEvent event) { prompts.remove(event.getPlayer().getUniqueId()); }

    private void onMain(Runnable action) {
        if (closed || !plugin.isEnabled()) return;
        try {
            if (Bukkit.isPrimaryThread()) action.run();
            else Bukkit.getScheduler().runTask(plugin, () -> { if (!closed) action.run(); });
        } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { }
    }

    @Override public void close() {
        closed = true;
        if (rebuildTask != null) rebuildTask.cancel();
        prompts.clear();
        worker.shutdownNow();
        HandlerList.unregisterAll(this);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu
                    || player.getOpenInventory().getTopInventory().getHolder() instanceof PreviewHolder) player.closeInventory();
        }
    }

    private static String field(String command) {
        return switch (command) {
            case "item" -> "material";
            case "model" -> "item.parent";
            case "setmodel" -> "item.model";
            case "settexture" -> "item.texture";
            case "setblockmodel" -> "block.model";
            case "setblocktexture" -> "block.texture";
            case "equipment" -> "equipment.model";
            case "cmd" -> "custom-model-data";
            case "setguitexture" -> "gui.texture";
            case "guiheight" -> "gui.height";
            case "guiascent" -> "gui.ascent";
            case "guichar" -> "gui.character";
            case "guioffset" -> "gui.offset";
            case "guiadvance" -> "gui.advance";
            case "guirows" -> "gui.rows";
            case "guilegacy" -> "gui.legacy-title";
            default -> null;
        };
    }
    private static int page(int requested, int size) { return Math.max(0, Math.min(requested, Math.max(0, (size - 1) / 45))); }
    private static List<String> withNone(List<String> options) { return Stream.concat(Stream.of("none"), options.stream()).toList(); }
    private static List<String> matching(Collection<String> options, String value) {
        String prefix = value.toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.toLowerCase(Locale.ROOT).startsWith(prefix)).limit(80).toList();
    }
    private static String empty(String value, String fallback) { return value.isEmpty() ? fallback : value; }
    private static String filename(String value) { return value.substring(value.lastIndexOf('/') + 1); }
    private static boolean available(CommandSender sender) { return sender != null && (!(sender instanceof Player player) || player.isOnline()); }
    private ItemStack preview(ManagedPackStore.Item definition, String title, String... lore) {
        Plugin oraxen = Bukkit.getPluginManager().getPlugin("Oraxen");
        if (oraxen != null && oraxen.isEnabled()) {
            try {
                ItemStack item = buildOraxenItem(oraxen, definition.oraxenId());
                if (item != null && item.getType() == definition.material())
                    return label(item.clone(), title, lore);
            } catch (ReflectiveOperationException | LinkageError error) {
                plugin.getLogger().log(Level.FINE, "Could not preview " + definition.id(), error);
            }
        }
        ItemStack item = new ItemStack(definition.material());
        item.editMeta(meta -> {
            var modelData = meta.getCustomModelDataComponent();
            modelData.setFloats(List.of((float) definition.cmd()));
            meta.setCustomModelDataComponent(modelData);
        });
        return label(item, title, lore);
    }

    private static ItemStack icon(Material material, String title, String... lore) {
        return label(new ItemStack(material), title, lore);
    }

    private static ItemStack label(ItemStack item, String title, String... lore) {
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(title, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        meta.lore(Arrays.stream(lore).map(line -> Component.text(line, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)).toList());
        item.setItemMeta(meta);
        return item;
    }
    private static void usage(CommandSender sender) {
        tell(sender, "Usage: /strafe pack <editor|create|item|model|setmodel|settexture|setblockmodel|setblocktexture|equipment|cmd|delete|reload|build|repair>");
        tell(sender, "GUI: /strafe pack create <id> gui | guis | setguitexture <id> <png> | preview <id> | guititle <id>");
        tell(sender, "Font settings: guiheight | guiascent | guichar | guioffset | guiadvance | guirows <id> <value>");
    }
    private static void tell(CommandSender sender, String message) { sender.sendMessage(Component.text("Strafe Pack » " + message, NamedTextColor.AQUA)); }
}
