package cerberooz.cerberooz.strafeSMPCore.module;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Irregular, block-selected command portals with per-portal YAML files. */
public final class CommandPortals implements Listener {
    private static final Pattern ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{1,32}");
    private static final int MAX_BLOCKS = 256;
    private static final int MAX_COMMANDS = 10;
    private static final int MAX_COMMAND_LENGTH = 256;
    private static final String RED_NETHER_STYLE = "red_nether_portal";
    private static final List<Material> DISPLAY_MATERIALS = List.of(Material.AIR, Material.NETHER_PORTAL, Material.END_PORTAL);
    private static final List<Integer> COOLDOWN_OPTIONS = List.of(0, 3, 5, 10, 30, 60);

    private final JavaPlugin plugin;
    private final Path folder;
    private final NamespacedKey wandKey;
    private final NamespacedKey displayKey;
    private final PortalModels models;
    private final PortalTextures textures = new PortalTextures();
    private final Map<BlockKey, List<Portal>> triggers = new HashMap<>();
    private final Map<ChunkKey, List<Visual>> visualsByChunk = new HashMap<>();
    private final Map<Visual, ItemDisplay> liveDisplays = new HashMap<>();
    private final Map<String, Portal> portals = new LinkedHashMap<>();
    private record CommandPrompt(Portal portal, long expiresAt) { }
    private final Map<UUID, CommandPrompt> commandPrompts = new ConcurrentHashMap<>();
    private final Map<UUID, List<Portal>> inside = new HashMap<>();
    private final Map<UUID, Map<String, Long>> cooldowns = new HashMap<>();
    private final Set<UUID> activating = new HashSet<>();

    private enum PortalOrientation {
        HORIZONTAL("Horizontal"),
        VERTICAL("Vertical · Auto"),
        VERTICAL_X("Vertical · Along X"),
        VERTICAL_Z("Vertical · Along Z"),
        NORTH("Facing North"),
        EAST("Facing East"),
        SOUTH("Facing South"),
        WEST("Facing West");

        final String label;

        PortalOrientation(String label) {
            this.label = label;
        }

        PortalOrientation next() {
            return switch (this) {
                case HORIZONTAL -> NORTH;
                case NORTH, VERTICAL, VERTICAL_X -> EAST;
                case EAST, VERTICAL_Z -> SOUTH;
                case SOUTH -> WEST;
                case WEST -> HORIZONTAL;
            };
        }
    }

    enum DisplayPlane {
        FLOOR, XY, ZY;

        int fixed(BlockKey block) {
            return switch (this) {
                case FLOOR -> block.y();
                case XY -> block.z();
                case ZY -> block.x();
            };
        }

        PortalSurface.Cell cell(BlockKey block) {
            return new PortalSurface.Cell(this == ZY ? block.z() : block.x(),
                this == FLOOR ? block.z() : block.y());
        }

        BlockKey block(UUID world, int fixed, int u, int v) {
            return switch (this) {
                case FLOOR -> new BlockKey(world, u, fixed, v);
                case XY -> new BlockKey(world, u, v, fixed);
                case ZY -> new BlockKey(world, fixed, v, u);
            };
        }
    }

    private enum CommandExecutorType { PLAYER, CONSOLE }
    record BlockKey(UUID world, int x, int y, int z) {
        BlockKey below() { return new BlockKey(world, x, y - 1, z); }
        BlockKey above() { return new BlockKey(world, x, y + 1, z); }
        static BlockKey parse(String text) {
            String[] parts = text.split(",", 4);
            if (parts.length != 4) throw new IllegalArgumentException("Invalid portal block location");
            return new BlockKey(UUID.fromString(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
        }
    }
    private record Plane(UUID world, DisplayPlane direction, int fixed) {}
    private record ChunkKey(UUID world, int x, int z) {
        static ChunkKey of(BlockKey block) { return new ChunkKey(block.world(), block.x() >> 4, block.z() >> 4); }
        static ChunkKey of(Chunk chunk) { return new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ()); }
    }
    record Visual(String portalId, BlockKey anchor, PortalSurface.Rect area, DisplayPlane direction, String model, Float facingYaw) {
        Visual(String portalId, BlockKey anchor, PortalSurface.Rect area, DisplayPlane direction, String model) {
            this(portalId, anchor, area, direction, model, null);
        }
    }
    private static final class Portal {
        final String id;
        final Path file;
        final Set<BlockKey> blocks = new LinkedHashSet<>();
        List<Visual> visuals = List.of();
        Map<String, PortalSurface> surfaces = Map.of();
        boolean enabled = true;
        PortalOrientation orientation = PortalOrientation.HORIZONTAL;
        CommandExecutorType executor = CommandExecutorType.PLAYER;
        Material display = Material.AIR;
        String texture;
        String netherColor;
        int cooldownSeconds = 3;
        List<String> commands = List.of();
        Portal(String id, Path file) { this.id = id; this.file = file; }
    }
    private static final class PortalMenu implements InventoryHolder {
        final String portalId;
        final Inventory inventory;
        PortalMenu(String portalId) {
            this.portalId = portalId;
            inventory = Bukkit.createInventory(this, 27, Component.text("Portal Settings · " + portalId, NamedTextColor.DARK_AQUA));
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class CommandsMenu implements InventoryHolder {
        final Portal portal;
        final List<String> commands;
        final Inventory inventory;

        CommandsMenu(Portal portal) {
            this.portal = portal;
            commands = portal.commands;
            inventory = Bukkit.createInventory(this, 27, Component.text("Portal Commands · " + portal.id, NamedTextColor.DARK_AQUA));
        }

        @Override public Inventory getInventory() { return inventory; }
    }

    public CommandPortals(JavaPlugin plugin) {
        this.plugin = plugin;
        folder = plugin.getDataFolder().toPath().resolve("portals").toAbsolutePath().normalize();
        wandKey = new NamespacedKey(plugin, "portal_mask_id");
        displayKey = new NamespacedKey(plugin, "portal_display_id");
        models = new PortalModels(plugin, () -> Bukkit.getOnlinePlayers().forEach(this::refreshVisibility));
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (World world : Bukkit.getWorlds()) removeLegacyDisplays(world.getEntitiesByClass(Display.class));
        reload(null);
    }

    public static boolean admin(CommandSender sender) {
        return sender.isOp() || sender.hasPermission("strafesmpcore.admin");
    }

    public boolean command(CommandSender sender, String[] args) {
        if (!admin(sender)) { tell(sender, "You do not have permission."); return true; }
        if (!enabled()) { tell(sender, "Command Portals are disabled in config.yml."); return true; }
        if (args.length == 1) {
            tell(sender, "Usage: /strafe portals <create|edit|wand|list|delete|reload|style|pack>");
            return true;
        }
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "create" -> create(sender, args);
            case "edit" -> {
                if (args.length >= 5 && args[3].equalsIgnoreCase("style")) {
                    String[] styleArgs = new String[args.length - 1];
                    styleArgs[0] = args[0];
                    styleArgs[1] = "style";
                    styleArgs[2] = args[2];
                    System.arraycopy(args, 4, styleArgs, 3, args.length - 4);
                    style(sender, styleArgs);
                } else edit(sender, args);
            }
            case "wand" -> wand(sender, args);
            case "list" -> list(sender, args);
            case "delete" -> delete(sender, args);
            case "reload" -> reload(sender);
            case "pack" -> exportModels(sender);
            case "style" -> style(sender, args);
            default -> tell(sender, "Usage: /strafe portals <create|edit|wand|list|delete|reload|style|pack>");
        }
        return true;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!admin(sender) || !enabled()) return List.of();
        if (args.length >= 4 && args[1].equalsIgnoreCase("edit")) {
            if (args.length == 4) return partial(args[3], List.of("style", "orientation", "rotate"));
            if (args.length == 5 && args[3].equalsIgnoreCase("orientation")) {
                return partial(args[4], List.of("horizontal", "north", "east", "south", "west"));
            }
            if (args[3].equalsIgnoreCase("style")) {
                String[] styleArgs = new String[args.length - 1];
                styleArgs[0] = args[0]; styleArgs[1] = "style"; styleArgs[2] = args[2];
                System.arraycopy(args, 4, styleArgs, 3, args.length - 4);
                return complete(sender, styleArgs);
            }
        }
        if (args.length == 5 && args[1].equalsIgnoreCase("style") && args[3].equalsIgnoreCase("nether_portal")) {
            return partial(args[4], Stream.concat(Stream.of("default"), PortalTextures.NETHER_COLORS.keySet().stream()).toList());
        }
        if (args.length == 2) return partial(args[1], List.of("create", "edit", "wand", "list", "delete", "reload", "style", "pack"));
        if (args.length == 3 && List.of("edit", "wand", "delete", "style").contains(args[1].toLowerCase(Locale.ROOT)))
            return partial(args[2], portals.values().stream().map(portal -> portal.id).toList());
        if (args.length == 3 && args[1].equalsIgnoreCase("create")) return List.of("portal_id");
        if (args.length == 4 && args[1].equalsIgnoreCase("style")) {
            String prefix = args[3].toLowerCase(Locale.ROOT);
            return Stream.concat(Stream.of(RED_NETHER_STYLE), Arrays.stream(Material.values())
                .filter(CommandPortals::isDisplayAllowed).map(material -> material.name().toLowerCase(Locale.ROOT)))
                .filter(name -> name.startsWith(prefix))
                .limit(50).toList();
        }
        return List.of();
    }

    public void reload(CommandSender sender) {
        try {
            Files.createDirectories(folder);
            Map<String, Portal> loaded = new LinkedHashMap<>();
            try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.yml")) {
                for (Path file : files) {
                    String id = file.getFileName().toString().replaceFirst("(?i)\\.yml$", "");
                    if (!ID_PATTERN.matcher(id).matches()) { plugin.getLogger().warning("Ignoring portal file with invalid id: " + file.getFileName()); continue; }
                    if (loaded.containsKey(id.toLowerCase(Locale.ROOT))) { plugin.getLogger().warning("Ignoring duplicate case-insensitive portal ID in " + file.getFileName()); continue; }
                    Portal portal = load(file, id);
                    loaded.put(id.toLowerCase(Locale.ROOT), portal);
                }
            }
            portals.clear();
            if (enabled()) portals.putAll(loaded);
            portals.values().forEach(this::planDisplays);
            reindexTriggers();
            syncDisplays();
            inside.clear();
            commandPrompts.clear();
            if (sender != null) tell(sender, "Loaded " + portals.size() + " portal(s).");
        } catch (Exception error) {
            plugin.getLogger().warning("Could not load command portals: " + error.getMessage());
            if (sender != null) tell(sender, "Could not load portals; see the server log.");
        }
    }

    public void reloadConfiguration() { reload(null); }

    private boolean enabled() { return plugin.getConfig().getBoolean("modules.command-portals.enabled", true); }

    private void create(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) { tell(sender, "Create a portal in game: /strafe portals create <id>."); return; }
        if (args.length != 3 || !ID_PATTERN.matcher(args[2]).matches()) {
            tell(sender, "Portal IDs use 1–32 letters, numbers, dashes, or underscores."); return;
        }
        String id = args[2]; String key = id.toLowerCase(Locale.ROOT);
        if (portals.containsKey(key) || Files.exists(fileFor(id))) { tell(sender, "A portal with that ID already exists."); return; }
        Portal portal = new Portal(id, fileFor(id));
        try {
            save(portal);
            portals.put(key, portal);
            giveWand(player, portal);
            tell(player, "Created " + id + ". Left-click blocks to mark; right-click marked blocks to remove them.");
            tell(player, "Use /strafe portals edit " + id + " to set its display and commands.");
        } catch (IOException error) { plugin.getLogger().warning("Could not create portal " + id + ": " + error.getMessage()); tell(player, "Portal file could not be created."); }
    }

    private void edit(CommandSender sender, String[] args) {
        if (args.length < 3) { tell(sender, "Usage: /strafe portals edit <id>"); return; }
        Portal portal = find(args[2]);
        if (portal == null) { tell(sender, "Portal not found."); return; }
        if (args.length == 3) {
            if (sender instanceof Player player) open(player, portal);
            else tell(sender, "Open the portal editor in game.");
            return;
        }

        PortalOrientation next;
        if (args.length == 5 && args[3].equalsIgnoreCase("orientation")) {
            next = parseEnum(PortalOrientation.class, args[4], null);
            if (next == null) {
                tell(sender, "Choose horizontal, north, east, south, or west.");
                return;
            }
        } else if (args.length == 4 && args[3].equalsIgnoreCase("rotate")) {
            next = rotatedOrientation(sender, portal);
            if (next == null) return;
        } else {
            tell(sender, "Usage: /strafe portals edit <id> [orientation <mode>|rotate]");
            return;
        }

        PortalOrientation previous = portal.orientation;
        portal.orientation = next;
        try {
            save(portal);
        } catch (IOException error) {
            portal.orientation = previous;
            tell(sender, "Could not save the portal orientation. See the console.");
            plugin.getLogger().warning("Could not save portal " + portal.id + ": " + error.getMessage());
            return;
        }
        if (next != previous) {
            reindexTriggers();
            refreshDisplays(portal);
        }
        tell(sender, "Orientation: " + next.label + ". Run /strafe portals pack to publish changed models.");
    }

    private static PortalOrientation rotatedOrientation(CommandSender sender, Portal portal) {
        return switch (portal.orientation) {
            case HORIZONTAL -> {
                tell(sender, "Choose a facing direction before rotating.");
                yield null;
            }
            case NORTH, VERTICAL_X -> PortalOrientation.EAST;
            case EAST, VERTICAL_Z -> PortalOrientation.SOUTH;
            case SOUTH -> PortalOrientation.WEST;
            case WEST -> PortalOrientation.NORTH;
            case VERTICAL -> inferVerticalPlane(portal.blocks) == DisplayPlane.ZY
                    ? PortalOrientation.SOUTH : PortalOrientation.EAST;
        };
    }

    private void wand(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) { tell(sender, "Use this command in game."); return; }
        if (args.length != 3) { tell(sender, "Usage: /strafe portals wand <id>"); return; }
        Portal portal = find(args[2]);
        if (portal == null) { tell(sender, "Portal not found."); return; }
        giveWand(player, portal); tell(player, "Portal Mask for " + portal.id + " added to your inventory.");
    }

    private void list(CommandSender sender, String[] args) {
        if (args.length != 2) { tell(sender, "Usage: /strafe portals list"); return; }
        if (portals.isEmpty()) { tell(sender, "No portals created."); return; }
        tell(sender, "Portals: " + String.join(", ", portals.values().stream().map(portal -> portal.id + " (" + portal.blocks.size() + ")").toList()));
    }

    private void delete(CommandSender sender, String[] args) {
        if (args.length != 4 || !args[3].equalsIgnoreCase("confirm")) { tell(sender, "Usage: /strafe portals delete <id> confirm"); return; }
        Portal portal = find(args[2]);
        if (portal == null) { tell(sender, "Portal not found."); return; }
        try {
            Files.deleteIfExists(portal.file);
            portals.remove(portal.id.toLowerCase(Locale.ROOT));
            reindexTriggers();
            syncDisplays();
            inside.clear();
            cooldowns.values().forEach(history -> history.remove(portal.id.toLowerCase(Locale.ROOT)));
            commandPrompts.entrySet().removeIf(entry -> entry.getValue().portal() == portal);
            tell(sender, "Deleted portal " + portal.id + ". Marked world blocks were not changed.");
        } catch (IOException error) { tell(sender, "Could not delete portal file; see the server log."); plugin.getLogger().warning("Could not delete portal " + portal.id + ": " + error.getMessage()); }
    }

    private Portal load(Path file, String id) throws IOException {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file.toFile());
        Portal portal = new Portal(id, file);
        portal.enabled = yaml.getBoolean("enabled", true);
        portal.orientation = parseEnum(PortalOrientation.class, yaml.getString("orientation"), PortalOrientation.HORIZONTAL);
        portal.executor = parseEnum(CommandExecutorType.class, yaml.getString("executor"), CommandExecutorType.PLAYER);
        Material display = Material.matchMaterial(yaml.getString("display.material", "AIR"));
        portal.display = isDisplayAllowed(display) ? display : Material.AIR;
        portal.texture = texturePath(yaml.getString("display.texture"));
        if (portal.display == Material.NETHER_PORTAL && portal.texture == null) {
            portal.netherColor = yaml.getString("display.color",
                    RED_NETHER_STYLE.equalsIgnoreCase(yaml.getString("display.preset")) ? "red" : null);
            if (PortalTextures.netherTint(portal.netherColor) == null) portal.netherColor = null;
        }
        int cooldown = Math.max(0, Math.min(3600, yaml.getInt("cooldown-seconds", 3)));
        portal.cooldownSeconds = COOLDOWN_OPTIONS.stream().min(Comparator.comparingInt(value -> Math.abs(value - cooldown))).orElse(3);
        portal.commands = loadCommands(yaml, id);
        for (Map<?, ?> map : yaml.getMapList("blocks")) {
            try {
                BlockKey key = new BlockKey(UUID.fromString(String.valueOf(map.get("world"))),
                    Integer.parseInt(String.valueOf(map.get("x"))), Integer.parseInt(String.valueOf(map.get("y"))), Integer.parseInt(String.valueOf(map.get("z"))));
                portal.blocks.add(key);
            } catch (RuntimeException invalid) { plugin.getLogger().warning("Ignoring invalid block in portal " + id + " in " + file.getFileName()); }
        }
        if (portal.blocks.size() > MAX_BLOCKS) throw new IOException("Portal " + id + " exceeds the " + MAX_BLOCKS + " block limit");
        return portal;
    }

    private List<String> loadCommands(YamlConfiguration yaml, String id) {
        List<?> configured = yaml.getList("commands");
        if (configured == null) {
            if (yaml.contains("commands")) {
                plugin.getLogger().warning("Portal " + id + " commands must be a YAML list.");
                return List.of();
            }
            String legacy = yaml.getString("command", "");
            if (legacy.isBlank()) return List.of();
            configured = List.of(legacy);
        }
        if (configured.size() > MAX_COMMANDS) {
            plugin.getLogger().warning("Portal " + id + " has more than " + MAX_COMMANDS + " commands. Extra commands ignored.");
        }
        List<String> commands = new ArrayList<>();
        for (Object entry : configured.subList(0, Math.min(configured.size(), MAX_COMMANDS))) {
            String command = entry instanceof String value ? validCommand(value) : "";
            if (command.isEmpty()) plugin.getLogger().warning("Ignoring invalid command in portal " + id + ".");
            else commands.add(command);
        }
        return List.copyOf(commands);
    }

    private void save(Portal portal) throws IOException {
        if (!portal.file.toAbsolutePath().normalize().startsWith(folder) || portal.file.equals(folder)) throw new IOException("Portal path is outside portals folder");
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of("Command Portal " + portal.id, "Edit in game with /strafe portals edit " + portal.id + "."));
        yaml.set("enabled", portal.enabled);
        yaml.set("orientation", portal.orientation.name());
        yaml.set("executor", portal.executor.name());
        yaml.set("commands", portal.commands);
        yaml.set("cooldown-seconds", portal.cooldownSeconds);
        yaml.set("display.material", portal.display.name());
        yaml.set("display.texture", portal.texture);
        yaml.set("display.color", portal.netherColor);
        List<Map<String, Object>> blocks = new ArrayList<>();
        for (BlockKey key : portal.blocks) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("world", key.world().toString()); block.put("x", key.x());
            block.put("y", key.y()); block.put("z", key.z());
            blocks.add(block);
        }
        yaml.set("blocks", blocks);
        Files.createDirectories(folder);
        Path temp = Files.createTempFile(folder, portal.id + "-", ".tmp");
        try {
            Files.writeString(temp, yaml.saveToString(), StandardCharsets.UTF_8);
            try { Files.move(temp, portal.file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temp, portal.file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }

    private void open(Player player, Portal portal) {
        PortalMenu menu = new PortalMenu(portal.id);
        Material displayIcon = portal.netherColor != null ? Material.PURPLE_STAINED_GLASS
            : portal.display == Material.NETHER_PORTAL ? Material.PURPLE_STAINED_GLASS
            : portal.display == Material.END_PORTAL ? Material.ENDER_EYE
            : portal.display.isAir() || !portal.display.isItem() ? Material.GLASS : portal.display;
        String style = portal.netherColor != null ? "Nether Portal · " + portal.netherColor : portal.texture != null ? portal.texture
            : portal.display.isAir() ? "Mask only" : nice(portal.display);
        menu.inventory.setItem(10, icon(displayIcon, "Portal Display", "Current: " + style,
            "Click to cycle: Mask only, Nether, Red Nether, End",
            "Choose any block: /strafe portals style " + portal.id + " <block>",
            "Publish changes: /strafe portals pack"));
        menu.inventory.setItem(12, icon(portal.orientation == PortalOrientation.HORIZONTAL ? Material.SMOOTH_STONE : Material.IRON_BARS,
            "Portal Orientation", "Current: " + portal.orientation.label, "Horizontal: flat display underfoot",
            "North / East / South / West: display facing", "Rotation keeps the marked shape",
            "Left-click: cycle orientation", "Right-click: rotate vertical direction 90°"));
        menu.inventory.setItem(14, icon(portal.executor == CommandExecutorType.PLAYER ? Material.PLAYER_HEAD : Material.COMMAND_BLOCK,
            "Command Runs As", "Current: " + nice(portal.executor), "Click to switch player / console."));
        List<String> commandLore = new ArrayList<>();
        if (portal.commands.isEmpty()) commandLore.add("Not set");
        for (int index = 0; index < portal.commands.size(); index++) {
            commandLore.add((index + 1) + ". " + shorten(portal.commands.get(index)));
        }
        commandLore.add("Click to manage command order.");
        menu.inventory.setItem(16, icon(Material.WRITABLE_BOOK, "Portal Commands · " + portal.commands.size() + "/" + MAX_COMMANDS,
            commandLore.toArray(String[]::new)));
        menu.inventory.setItem(18, icon(Material.CLOCK, "Re-entry Delay · " + portal.cooldownSeconds + "s", "Click to cycle: 0, 3, 5, 10, 30, 60 seconds."));
        menu.inventory.setItem(20, icon(portal.enabled ? Material.LIME_DYE : Material.GRAY_DYE,
            portal.enabled ? "Enabled" : "Disabled", "Click to toggle this portal."));
        menu.inventory.setItem(22, icon(Material.PAPER, "Marked Area · " + portal.blocks.size() + "/" + MAX_BLOCKS,
            "Get another marker: /strafe portals wand " + portal.id, "Left-click a block to add it.", "Right-click a block to remove it."));
        menu.inventory.setItem(24, icon(Material.BARRIER, "Close", "Save happens automatically."));
        player.openInventory(menu.inventory);
    }

    private void openCommands(Player player, Portal portal) {
        CommandsMenu menu = new CommandsMenu(portal);
        for (int index = 0; index < menu.commands.size(); index++) {
            String command = menu.commands.get(index);
            ItemStack item = icon(Material.PAPER, "#" + (index + 1) + " · " + shorten(command), "/" + command,
                    "Left-click: move up", "Right-click: move down", "Shift + right-click: delete");
            item.setAmount(index + 1);
            menu.inventory.setItem(index, item);
        }
        if (menu.commands.isEmpty()) {
            menu.inventory.setItem(13, icon(Material.PAPER, "No commands", "Use Add Command to get started."));
        }
        menu.inventory.setItem(18, icon(Material.ARROW, "Back", "Return to portal settings."));
        menu.inventory.setItem(22, icon(Material.LIME_DYE, "Add Command", "Runs after the commands above.",
                menu.commands.size() >= MAX_COMMANDS ? "Maximum " + MAX_COMMANDS + " commands reached." : "Click, then enter a command in chat."));
        menu.inventory.setItem(26, icon(Material.BARRIER, "Close", "Changes save automatically."));
        player.openInventory(menu.inventory);
    }

    private void refreshCommands(Player player, CommandsMenu menu, boolean back) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != menu) return;
            Portal current = find(menu.portal.id);
            if (!admin(player) || !enabled() || current == null) {
                player.closeInventory();
                return;
            }
            if (back) open(player, current);
            else openCommands(player, current);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCommandsClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof CommandsMenu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= menu.inventory.getSize()) return;
        Portal portal = find(menu.portal.id);
        if (!admin(player) || !enabled() || portal == null) {
            player.closeInventory();
            return;
        }
        if (slot == 26) { player.closeInventory(); return; }
        if (slot == 18) { refreshCommands(player, menu, true); return; }
        if (portal != menu.portal || portal.commands != menu.commands) {
            tell(player, "Commands changed. Menu refreshed.");
            refreshCommands(player, menu, false);
            return;
        }
        if (slot == 22) {
            if (event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT) return;
            if (portal.commands.size() >= MAX_COMMANDS) {
                tell(player, "A portal can run up to " + MAX_COMMANDS + " commands.");
                return;
            }
            commandPrompts.put(player.getUniqueId(), new CommandPrompt(portal, System.currentTimeMillis() + 60_000));
            player.closeInventory();
            tell(player, "Enter a command without a leading /. Separate multiple commands with ;. Type cancel to stop.");
            tell(player, "Placeholders: %player%, %uuid%, %world%, %x%, %y%, %z%, %portal%");
            return;
        }
        if (slot >= menu.commands.size()) return;
        List<String> updated = new ArrayList<>(menu.commands);
        switch (event.getClick()) {
            case LEFT -> {
                if (slot == 0) return;
                Collections.swap(updated, slot, slot - 1);
            }
            case RIGHT -> {
                if (slot == updated.size() - 1) return;
                Collections.swap(updated, slot, slot + 1);
            }
            case SHIFT_RIGHT -> updated.remove(slot);
            default -> { return; }
        }
        portal.commands = List.copyOf(updated);
        try {
            save(portal);
        } catch (IOException error) {
            portal.commands = menu.commands;
            tell(player, "Could not save portal commands.");
            plugin.getLogger().warning("Could not save portal " + portal.id + ": " + error.getMessage());
            return;
        }
        refreshCommands(player, menu, false);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMenuClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof PortalMenu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || event.getRawSlot() < 0 || event.getRawSlot() >= menu.inventory.getSize()) return;
        if (!admin(player)) { player.closeInventory(); return; }
        Portal portal = find(menu.portalId);
        if (portal == null) { player.closeInventory(); return; }
        PortalOrientation previousOrientation = portal.orientation;
        Material previousDisplay = portal.display;
        String previousTexture = portal.texture;
        String previousColor = portal.netherColor;
        boolean wasEnabled = portal.enabled;
        try {
            switch (event.getRawSlot()) {
                case 10 -> changeDisplay(portal);
                case 12 -> {
                    if (event.getClick() == ClickType.LEFT) portal.orientation = portal.orientation.next();
                    else if (event.getClick() == ClickType.RIGHT) {
                        var rotated = rotatedOrientation(player, portal);
                        if (rotated == null) return;
                        portal.orientation = rotated;
                    } else return;
                }
                case 14 -> portal.executor = portal.executor == CommandExecutorType.PLAYER ? CommandExecutorType.CONSOLE : CommandExecutorType.PLAYER;
                case 16 -> {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!player.isOnline() || player.getOpenInventory().getTopInventory().getHolder() != menu) return;
                        Portal current = find(menu.portalId);
                        if (!admin(player) || !enabled() || current == null) { player.closeInventory(); return; }
                        openCommands(player, current);
                    });
                    return;
                }
                case 18 -> {
                    int current = COOLDOWN_OPTIONS.indexOf(portal.cooldownSeconds);
                    portal.cooldownSeconds = COOLDOWN_OPTIONS.get((Math.max(-1, current) + 1) % COOLDOWN_OPTIONS.size());
                }
                case 20 -> portal.enabled = !portal.enabled;
                case 24 -> { player.closeInventory(); return; }
                default -> { return; }
            }
            save(portal);
            if (portal.orientation != previousOrientation || portal.enabled != wasEnabled) reindexTriggers();
            if (portal.display != previousDisplay || portal.orientation != previousOrientation
                || !Objects.equals(portal.netherColor, previousColor) || !Objects.equals(portal.texture, previousTexture)) refreshDisplays(portal);
            open(player, portal);
        } catch (IOException error) {
            portal.orientation = previousOrientation;
            portal.display = previousDisplay;
            portal.texture = previousTexture;
            portal.netherColor = previousColor;
            portal.enabled = wasEnabled;
            tell(player, "Could not save portal settings; see the server log.");
            plugin.getLogger().warning("Could not save portal " + portal.id + ": " + error.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMenuDrag(InventoryDragEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (holder instanceof PortalMenu || holder instanceof CommandsMenu) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCommandInput(AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        CommandPrompt prompt = commandPrompts.get(playerId);
        if (prompt == null || System.currentTimeMillis() >= prompt.expiresAt()) {
            if (prompt != null) commandPrompts.remove(playerId, prompt);
            return;
        }
        event.setCancelled(true);
        event.getRecipients().clear();
        String input = event.getMessage().trim();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (commandPrompts.get(playerId) != prompt) return;
            if (!player.isOnline() || !admin(player) || !enabled()) {
                commandPrompts.remove(playerId, prompt);
                return;
            }
            if (input.equalsIgnoreCase("cancel")) {
                commandPrompts.remove(playerId, prompt);
                tell(player, "Command edit cancelled.");
                if (find(prompt.portal().id) == prompt.portal()) openCommands(player, prompt.portal());
                return;
            }
            Portal portal = find(prompt.portal().id);
            if (portal != prompt.portal()) {
                commandPrompts.remove(playerId, prompt);
                tell(player, "Portal no longer exists.");
                return;
            }
            List<String> updated = new ArrayList<>(portal.commands);
            String[] entries = input.split(";", MAX_COMMANDS + 1);
            if (updated.size() + entries.length > MAX_COMMANDS) {
                tell(player, "A portal can run up to " + MAX_COMMANDS + " commands.");
                return;
            }
            for (String entry : entries) {
                String command = validCommand(entry);
                if (command.isEmpty()) {
                    tell(player, "Enter non-empty commands of up to " + MAX_COMMAND_LENGTH + " characters each.");
                    return;
                }
                updated.add(command);
            }
            List<String> previous = portal.commands;
            portal.commands = List.copyOf(updated);
            try {
                save(portal);
            } catch (IOException error) {
                portal.commands = previous;
                tell(player, "Could not save portal commands.");
                plugin.getLogger().warning("Could not save portal " + portal.id + ": " + error.getMessage());
                return;
            }
            commandPrompts.remove(playerId, prompt);
            tell(player, "Saved " + portal.commands.size() + " command(s) for " + portal.id + ".");
            openCommands(player, portal);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMaskClick(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        ItemStack item = event.getItem();
        if (item == null || !item.hasItemMeta()) return;
        String id = item.getItemMeta().getPersistentDataContainer().get(wandKey, PersistentDataType.STRING);
        if (id == null) return;
        event.setCancelled(true);
        if (!admin(event.getPlayer())) return;
        if (event.getAction() != Action.LEFT_CLICK_BLOCK && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block clicked = event.getClickedBlock();
        if (clicked == null) return;
        Portal portal = find(id);
        if (portal == null) { tell(event.getPlayer(), "That portal no longer exists."); return; }
        BlockKey key = key(clicked);
        if (event.getAction() == Action.LEFT_CLICK_BLOCK) addBlock(event.getPlayer(), portal, clicked, key);
        else removeBlock(event.getPlayer(), portal, clicked, key);
    }

    private void addBlock(Player player, Portal portal, Block block, BlockKey key) {
        if (portal.blocks.contains(key)) { tell(player, "That block is already marked."); return; }
        if (portal.blocks.size() >= MAX_BLOCKS) { tell(player, "This portal reached its " + MAX_BLOCKS + " block limit."); return; }
        for (Portal other : portals.values()) if (other != portal && other.blocks.contains(key)) { tell(player, "That block already belongs to portal " + other.id + "."); return; }
        portal.blocks.add(key);
        try {
            save(portal);
        } catch (IOException error) {
            portal.blocks.remove(key);
            tell(player, "Could not mark that block; see the server log.");
            plugin.getLogger().warning("Could not mark block for portal " + portal.id + ": " + error.getMessage());
            return;
        }
        reindexTriggers();
        refreshDisplays(portal);
        player.spawnParticle(Particle.HAPPY_VILLAGER, block.getLocation().add(0.5, 0.5, 0.5), 4, 0.15, 0.15, 0.15, 0);
        tell(player, "Marked block · " + portal.blocks.size() + "/" + MAX_BLOCKS);
    }

    private void removeBlock(Player player, Portal portal, Block block, BlockKey key) {
        if (!portal.blocks.remove(key)) { tell(player, "That block is not marked."); return; }
        try {
            save(portal);
        } catch (IOException error) {
            portal.blocks.add(key);
            tell(player, "Could not save the portal change; see the server log.");
            plugin.getLogger().warning("Could not save portal " + portal.id + ": " + error.getMessage());
            return;
        }
        reindexTriggers();
        refreshDisplays(portal);
        player.spawnParticle(Particle.SMOKE, block.getLocation().add(0.5, 0.5, 0.5), 4, 0.15, 0.15, 0.15, 0);
        tell(player, "Removed block · " + portal.blocks.size() + "/" + MAX_BLOCKS);
    }

    private void changeDisplay(Portal portal) {
        if (portal.display == Material.NETHER_PORTAL && portal.netherColor == null) {
            portal.netherColor = "red";
            portal.texture = null;
            return;
        }
        int next = (DISPLAY_MATERIALS.indexOf(portal.display) + 1) % DISPLAY_MATERIALS.size();
        portal.display = DISPLAY_MATERIALS.get(next);
        portal.texture = null;
        portal.netherColor = null;
    }

    private void style(CommandSender sender, String[] args) {
        if (args.length < 4 || args.length > 5) { tell(sender, "Usage: /strafe portals style <id> <block> [color]"); return; }
        Portal portal = find(args[2]);
        if (portal == null) { tell(sender, "Portal not found."); return; }
        boolean redNether = RED_NETHER_STYLE.equalsIgnoreCase(args[3]);
        Material material = redNether ? Material.NETHER_PORTAL : Material.matchMaterial(args[3]);
        String color = redNether ? "red" : null;
        if (args.length == 5) {
            if (material != Material.NETHER_PORTAL || (!args[4].equalsIgnoreCase("default") && PortalTextures.netherTint(args[4]) == null)) {
                tell(sender, "Choose a Nether portal color, default, or #RRGGBB.");
                return;
            }
            color = args[4].equalsIgnoreCase("default") ? null : args[4].toLowerCase(Locale.ROOT);
        }
        String texture = texturePath(args[3]);
        if (!isDisplayAllowed(material) && texture == null) {
            tell(sender, "Choose a block or a texture such as minecraft:block/gold_block.");
            return;
        }
        Material previous = portal.display;
        String oldTexture = portal.texture;
        String previousColor = portal.netherColor;
        portal.display = isDisplayAllowed(material) ? material : Material.AIR;
        portal.texture = texture;
        portal.netherColor = color;
        try {
            save(portal);
        } catch (IOException error) {
            portal.display = previous;
            portal.texture = oldTexture;
            portal.netherColor = previousColor;
            tell(sender, "Could not save the portal style. See the console.");
            plugin.getLogger().warning("Could not save portal " + portal.id + ": " + error.getMessage());
            return;
        }
        refreshDisplays(portal);
        tell(sender, portal.display.isAir() && texture == null ? "Portal display hidden."
            : "Portal style saved. Run /strafe portals pack to publish it.");
    }

    private void exportModels(CommandSender sender) {
        Map<String, PortalSurface> surfaces = new HashMap<>();
        for (Portal portal : portals.values()) surfaces.putAll(portal.surfaces);
        if (surfaces.isEmpty()) {
            tell(sender, "No portal styles to publish.");
            return;
        }
        models.export(Map.copyOf(surfaces), message -> tell(sender, message));
    }

    private void refreshDisplays(Portal portal) {
        planDisplays(portal);
        syncDisplays();
    }

    static DisplayPlane inferVerticalPlane(Collection<BlockKey> blocks) {
        Set<Integer> xs = new HashSet<>();
        Set<Integer> zs = new HashSet<>();
        for (BlockKey block : blocks) {
            xs.add(block.x());
            zs.add(block.z());
        }
        // Use the direction that keeps the marks on the fewest planes. Ties keep the original XY facing.
        return xs.size() < zs.size() ? DisplayPlane.ZY : DisplayPlane.XY;
    }

    private static Map<UUID, DisplayPlane> inferVerticalPlanes(Collection<BlockKey> marks) {
        Map<UUID, List<BlockKey>> byWorld = new HashMap<>();
        for (BlockKey block : marks) {
            byWorld.computeIfAbsent(block.world(), ignored -> new ArrayList<>()).add(block);
        }
        Map<UUID, DisplayPlane> inferred = new HashMap<>();
        byWorld.forEach((world, blocks) -> inferred.put(world, inferVerticalPlane(blocks)));
        return inferred;
    }

    private void planDisplays(Portal portal) {
        List<Visual> visuals = new ArrayList<>();
        Map<String, PortalSurface> surfaces = new HashMap<>();
        if (!portal.display.isAir() || portal.texture != null) {
            boolean horizontal = portal.orientation == PortalOrientation.HORIZONTAL;
            PortalTextures.Texture texture = portal.netherColor != null
                ? new PortalTextures.Texture(PortalTextures.TINTED_NETHER_SPRITE, PortalTextures.netherTint(portal.netherColor)) : portal.texture == null
                ? textures.face(portal.display, horizontal) : new PortalTextures.Texture(portal.texture, null);
            Map<Plane, Set<PortalSurface.Cell>> planes = new LinkedHashMap<>();
            Map<UUID, DisplayPlane> inferred = horizontal ? Map.of() : inferVerticalPlanes(portal.blocks);
            for (BlockKey block : portal.blocks) {
                DisplayPlane direction = switch (portal.orientation) {
                    case HORIZONTAL -> DisplayPlane.FLOOR;
                    case VERTICAL, NORTH, EAST, SOUTH, WEST -> inferred.get(block.world());
                    case VERTICAL_X -> DisplayPlane.XY;
                    case VERTICAL_Z -> DisplayPlane.ZY;
                };
                Plane plane = new Plane(block.world(), direction, direction.fixed(block));
                planes.computeIfAbsent(plane, ignored -> new HashSet<>())
                    .add(direction.cell(block));
            }
            for (var entry : planes.entrySet()) {
                PortalSurface surface = new PortalSurface(entry.getValue(), texture);
                String model = surface.modelKey();
                surfaces.put(model, surface);
                Plane plane = entry.getKey();
                PortalSurface.Rect area = surface.bounds();
                int u = area.u() + area.width() / 2, v = area.v() + area.height() / 2;
                BlockKey anchor = plane.direction().block(plane.world(), plane.fixed(), u, v);
                visuals.add(new Visual(portal.id.toLowerCase(Locale.ROOT), anchor, area, plane.direction(), model, facingYaw(portal.orientation)));
            }
        }
        portal.visuals = List.copyOf(visuals);
        portal.surfaces = Map.copyOf(surfaces);
    }

    private void syncDisplays() {
        Set<Visual> wanted = new HashSet<>();
        visualsByChunk.clear();
        for (Portal portal : portals.values()) {
            for (Visual visual : portal.visuals) {
                wanted.add(visual);
                visualsByChunk.computeIfAbsent(ChunkKey.of(visual.anchor()), ignored -> new ArrayList<>()).add(visual);
            }
        }
        liveDisplays.entrySet().removeIf(entry -> {
            if (wanted.contains(entry.getKey()) && entry.getValue().isValid()) return false;
            entry.getValue().remove();
            return true;
        });
        wanted.forEach(this::spawnDisplay);
    }

    private void spawnDisplay(Visual visual) {
        ItemDisplay existing = liveDisplays.get(visual);
        if (existing != null && existing.isValid()) return;
        BlockKey anchor = visual.anchor();
        World world = Bukkit.getWorld(anchor.world());
        if (world == null || !world.isChunkLoaded(anchor.x() >> 4, anchor.z() >> 4)) return;
        Location location = new Location(world, anchor.x(), anchor.y(), anchor.z());
        ItemStack item = new ItemStack(Material.PURPLE_STAINED_GLASS);
        item.editMeta(meta -> meta.setItemModel(new NamespacedKey("strafesmpcore", "portal/" + visual.model())));
        ItemDisplay display = world.spawn(location, ItemDisplay.class, entity -> {
            entity.setItemStack(item);
            entity.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            entity.setVisibleByDefault(false);
            entity.setTransformation(transform(visual));
            entity.getPersistentDataContainer().set(displayKey, PersistentDataType.STRING, visual.portalId());
            entity.setPersistent(false);
            entity.setInvulnerable(true);
            entity.setGravity(false);
            entity.setSilent(true);
        });
        liveDisplays.put(visual, display);
        for (Player player : world.getPlayers()) updateVisibility(player, display, visual);
    }

    static Transformation transform(Visual visual) {
        PortalSurface.Rect area = visual.area();
        var anchor = visual.direction().cell(visual.anchor());
        // Item displays center the model at their origin.
        float u = area.u() - anchor.u() + area.width() / 2f;
        float v = area.v() - anchor.v() + area.height() / 2f;
        Vector3f offset = switch (visual.direction()) {
            case FLOOR -> new Vector3f(u, 1.001f, v);
            case XY -> new Vector3f(u, v, 0.5f);
            case ZY -> new Vector3f(0.5f, v, u);
        };
        Quaternionf rotation = switch (visual.direction()) {
            case FLOOR -> new Quaternionf().rotationX((float) (Math.PI / 2));
            case XY -> new Quaternionf();
            case ZY -> new Quaternionf().rotationY((float) (-Math.PI / 2));
        };
        if (visual.facingYaw() != null) rotation = new Quaternionf().rotationY(visual.facingYaw());
        return new Transformation(offset, rotation,
            new Vector3f(area.width(), area.height(), 1),
            // Cancel the item display renderer's built-in Y rotation.
            new Quaternionf().rotationY((float) Math.PI));
    }

    private static Float facingYaw(PortalOrientation orientation) {
        return switch (orientation) {
            case NORTH -> 0f;
            case EAST -> (float) (-Math.PI / 2);
            case SOUTH -> (float) Math.PI;
            case WEST -> (float) (Math.PI / 2);
            default -> null;
        };
    }

    private void updateVisibility(Player player, Display display, Visual visual) {
        boolean show = models.hasModel(player, visual.model());
        if (player.canSee(display) == show) return;
        if (show) player.showEntity(plugin, display);
        else player.hideEntity(plugin, display);
    }

    private void refreshVisibility(Player player) {
        liveDisplays.forEach((visual, display) -> {
            if (display.isValid() && visual.anchor().world().equals(player.getWorld().getUID())) {
                updateVisibility(player, display, visual);
            }
        });
    }

    private void removeLegacyDisplays(Collection<? extends Entity> entities) {
        for (Entity entity : entities) {
            if (entity instanceof Display display && display.isPersistent()
                && display.getPersistentDataContainer().has(displayKey, PersistentDataType.STRING)) display.remove();
        }
    }

    @EventHandler public void onChunkLoad(ChunkLoadEvent event) {
        var visuals = visualsByChunk.get(ChunkKey.of(event.getChunk()));
        if (visuals != null) visuals.forEach(this::spawnDisplay);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkUnload(ChunkUnloadEvent event) {
        var visuals = visualsByChunk.get(ChunkKey.of(event.getChunk()));
        if (visuals == null) return;
        for (Visual visual : visuals) {
            ItemDisplay display = liveDisplays.remove(visual);
            if (display != null) display.remove();
        }
    }

    @EventHandler public void onEntitiesLoad(EntitiesLoadEvent event) {
        removeLegacyDisplays(event.getEntities());
    }

    @EventHandler public void onPackStatus(PlayerResourcePackStatusEvent event) {
        if (models.updateStatus(event.getPlayer().getUniqueId(), event.getID(), event.getStatus())) {
            refreshVisibility(event.getPlayer());
        }
    }

    void forgetPack(Player player, UUID packId) {
        if (models.updateStatus(player.getUniqueId(), packId, PlayerResourcePackStatusEvent.Status.DISCARDED)) {
            refreshVisibility(player);
        }
    }

    @EventHandler public void onWorldChange(PlayerChangedWorldEvent event) {
        inside.remove(event.getPlayer().getUniqueId());
        refreshVisibility(event.getPlayer());
    }

    public void close() {
        liveDisplays.values().forEach(Entity::remove);
        liveDisplays.clear();
    }

    private void reindexTriggers() {
        triggers.clear();
        for (Portal portal : portals.values()) {
            if (!portal.enabled) continue;
            Set<BlockKey> feet = new HashSet<>();
            for (BlockKey block : portal.blocks) {
                if (portal.orientation == PortalOrientation.HORIZONTAL) feet.add(block.above());
                else {
                    feet.add(block);
                    feet.add(block.below());
                }
            }
            for (BlockKey location : feet) triggers.computeIfAbsent(location, ignored -> new ArrayList<>()).add(portal);
        }
        if (triggers.isEmpty()) inside.clear();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (triggers.isEmpty() || event.getTo() == null || sameBlock(event.getFrom(), event.getTo())) return;
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        List<Portal> matching = triggers.get(key(event.getTo()));
        if (matching == null || isAdminMasking(player)) {
            inside.remove(playerId);
            return;
        }
        List<Portal> previous = inside.put(playerId, matching);
        for (Portal portal : matching) {
            if (previous == null || !previous.contains(portal)) activate(player, portal, event.getTo());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPortalTeleport(PlayerTeleportEvent event) {
        if (event.getCause() != PlayerTeleportEvent.TeleportCause.NETHER_PORTAL
            && event.getCause() != PlayerTeleportEvent.TeleportCause.END_PORTAL) return;
        List<Portal> matching = triggers.get(key(event.getFrom()));
        if (matching == null || isAdminMasking(event.getPlayer())) return;
        event.setCancelled(true);
        activate(event.getPlayer(), matching.getFirst(), event.getFrom());
    }

    private void activate(Player player, Portal portal, Location location) {
        List<String> commands = portal.commands;
        UUID playerId = player.getUniqueId();
        if (commands.isEmpty() || activating.contains(playerId)) return;
        long now = System.currentTimeMillis();
        String portalKey = portal.id.toLowerCase(Locale.ROOT);
        Map<String, Long> playerCooldowns = cooldowns.computeIfAbsent(playerId, ignored -> new HashMap<>());
        if (now < playerCooldowns.getOrDefault(portalKey, 0L)) return;
        playerCooldowns.put(portalKey, now + portal.cooldownSeconds * 1000L);
        Map<String, String> values = Map.of("%player%", player.getName(), "%uuid%", playerId.toString(),
            "%world%", location.getWorld().getName(), "%x%", Integer.toString(location.getBlockX()),
            "%y%", Integer.toString(location.getBlockY()), "%z%", Integer.toString(location.getBlockZ()), "%portal%", portal.id);
        boolean asPlayer = portal.executor == CommandExecutorType.PLAYER;
        activating.add(playerId);
        try {
            for (int index = 0; index < commands.size(); index++) {
                if (asPlayer && !player.isOnline()) break;
                String command = commands.get(index);
                for (var value : values.entrySet()) command = command.replace(value.getKey(), value.getValue());
                try {
                    if (asPlayer) player.performCommand(command);
                    else Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
                } catch (RuntimeException error) {
                    plugin.getLogger().log(Level.WARNING, "Portal " + portal.id + " command " + (index + 1) + " failed.", error);
                }
            }
        } finally {
            activating.remove(playerId);
        }
    }

    private boolean isAdminMasking(Player player) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        return !hand.isEmpty() && hand.getPersistentDataContainer().has(wandKey, PersistentDataType.STRING);
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) {
        models.quit(event.getPlayer().getUniqueId());
        commandPrompts.remove(event.getPlayer().getUniqueId()); inside.remove(event.getPlayer().getUniqueId()); cooldowns.remove(event.getPlayer().getUniqueId());
    }

    private void giveWand(Player player, Portal portal) {
        ItemStack wand = new ItemStack(Material.LIGHT_BLUE_CONCRETE);
        ItemMeta meta = wand.getItemMeta();
        meta.displayName(Component.text("Portal Mask · " + portal.id, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
            Component.text("Left-click: mark this block", NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false),
            Component.text("Right-click: remove from area", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
            Component.text("Maximum " + MAX_BLOCKS + " blocks", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        meta.getPersistentDataContainer().set(wandKey, PersistentDataType.STRING, portal.id);
        wand.setItemMeta(meta);
        Map<Integer, ItemStack> leftovers = player.getInventory().addItem(wand);
        leftovers.values().forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
    }

    private ItemStack icon(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(name, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        meta.lore(Arrays.stream(lore).map(line -> Component.text(line, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)).toList());
        item.setItemMeta(meta); return item;
    }

    private Portal find(String id) { return id == null ? null : portals.get(id.toLowerCase(Locale.ROOT)); }
    private Path fileFor(String id) { return folder.resolve(id.toLowerCase(Locale.ROOT) + ".yml").normalize(); }
    private static boolean isDisplayAllowed(Material material) {
        return material != null && !material.isLegacy() && material.isBlock();
    }
    private static String texturePath(String input) {
        if (input == null || input.length() > 160 || !input.contains(":") || input.contains("..")) return null;
        NamespacedKey key = NamespacedKey.fromString(input);
        return key != null && key.getKey().startsWith("block/") ? key.toString() : null;
    }
    private static String validCommand(String command) {
        if (command.length() > MAX_COMMAND_LENGTH || command.contains("\n") || command.contains("\r") || command.indexOf(';') >= 0) return "";
        String clean = command.trim();
        while (clean.startsWith("/")) clean = clean.substring(1).trim();
        return clean;
    }
    private static boolean sameBlock(Location a, Location b) {
        return a.getWorld() == b.getWorld() && a.getBlockX() == b.getBlockX() && a.getBlockY() == b.getBlockY() && a.getBlockZ() == b.getBlockZ();
    }
    private static BlockKey key(Location location) {
        return new BlockKey(location.getWorld().getUID(), location.getBlockX(), location.getBlockY(), location.getBlockZ());
    }
    private static BlockKey key(Block block) { return new BlockKey(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ()); }
    private static String nice(Enum<?> value) { String text = value.name().toLowerCase(Locale.ROOT).replace('_', ' '); return Character.toUpperCase(text.charAt(0)) + text.substring(1); }
    private static String nice(Material value) { return nice((Enum<?>) value); }
    private static String shorten(String value) { return value.length() <= 32 ? value : value.substring(0, 29) + "..."; }
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value, E fallback) {
        try { return Enum.valueOf(type, value == null ? "" : value.toUpperCase(Locale.ROOT)); } catch (IllegalArgumentException invalid) { return fallback; }
    }
    private static List<String> partial(String input, List<String> values) {
        String prefix = input.toLowerCase(Locale.ROOT);
        return values.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
    private static void tell(CommandSender sender, String message) { sender.sendMessage(Component.text("Strafe Portals » " + message, NamedTextColor.AQUA)); }
}
