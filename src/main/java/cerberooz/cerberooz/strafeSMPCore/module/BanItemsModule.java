package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import io.papermc.paper.event.player.PlayerInventorySlotChangeEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Material and exact-variant bans with event-driven enforcement and asynchronous YAML persistence. */
public final class BanItemsModule implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final Path file;
    private final NamespacedKey customItemId;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32), task -> {
                Thread thread = new Thread(task, "Strafe-Banned-Items"); thread.setDaemon(true); return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private Set<Material> materials = Set.of();
    private Map<Material, List<ItemStack>> variants = Map.of();
    private Set<Material> whitelistMaterials = Set.of();
    private Map<Material, List<ItemStack>> whitelistVariants = Map.of();
    private record Stored(Set<Material> materials, List<String> variants,
                          Set<Material> whitelistMaterials, List<String> whitelistVariants) { }
    private record Rule(Material material, ItemStack prototype) {
        static Rule from(ItemStack item) {
            ItemStack copy = item.clone(); copy.setAmount(1);
            boolean variant = copy.hasItemMeta();
            if (variant && copy.getType() == Material.ELYTRA) {
                var meta = copy.getItemMeta();
                // Vanilla wear, enchants and anvil names must not turn a normal
                // Elytra ban into a ban of only one inventory snapshot.
                variant = !meta.getPersistentDataContainer().isEmpty() || meta.hasCustomModelData()
                        || meta.hasItemModel() && !NamespacedKey.minecraft("elytra").equals(meta.getItemModel());
            }
            return new Rule(copy.getType(), variant ? copy : null);
        }
    }
    private final Set<UUID> cleanupQueued = new HashSet<>();
    private final Map<UUID, Long> lastNotice = new HashMap<>();
    private boolean ready, busy, enabled;
    private volatile boolean closed;

    private static final class Menu implements InventoryHolder {
        final int page;
        final boolean whitelist;
        final Inventory inventory;
        final Map<Integer, Rule> entries = new HashMap<>();
        Menu(int page, int total, boolean whitelist) {
            this.page = page; this.whitelist = whitelist;
            inventory = Bukkit.createInventory(this, 54,
                    Component.text((whitelist ? "Whitelisted Items · " : "Banned Items · ") + (page + 1) + "/" + total, NamedTextColor.AQUA));
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    public BanItemsModule(JavaPlugin plugin) {
        this.plugin = plugin;
        customItemId = new NamespacedKey(plugin, "custom_item_id");
        file = plugin.getDataFolder().toPath().resolve("banneditems.yml");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        reload(null);
    }

    public static boolean admin(CommandSender sender) {
        return sender.isOp() || sender.hasPermission("strafesmpcore.admin")
                || sender.hasPermission("strafesmpcore.banitems.admin");
    }

    public boolean command(CommandSender sender, String[] args) {
        if (!admin(sender)) { tell(sender, "You do not have permission."); return true; }
        if (args.length == 2 && args[1].equalsIgnoreCase("reload")) { reload(sender); return true; }
        if (args.length != 1) { tell(sender, "Usage: /strafe banitems [reload]"); return true; }
        if (!(sender instanceof Player player)) { tell(sender, "Open the editor in game. Use /strafe banitems reload from console."); return true; }
        if (!ready) { tell(sender, "Banned items are loading or unavailable; check the server log."); return true; }
        open(player, 0, false); return true;
    }

    public void reload(CommandSender sender) {
        if (closed) return;
        if (busy) { if (sender != null) tell(sender, "Banned items are saving/loading; try again shortly."); return; }
        boolean nextEnabled = plugin.getConfig().getBoolean("modules.ban-items.enabled", true);
        busy = true;
        submit(() -> {
            if (!Files.exists(file)) {
                try (java.io.InputStream input = plugin.getResource("banneditems.yml")) {
                    if (input == null) throw new java.io.IOException("Missing bundled banneditems.yml");
                    Files.createDirectories(file.getParent());
                    Path temp = Files.createTempFile(file.getParent(), "banneditems-default-", ".tmp");
                    try {
                        Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
                        try { Files.move(temp, file); } catch (FileAlreadyExistsException existing) { }
                    } finally { Files.deleteIfExists(temp); }
                }
            }
            YamlConfiguration yaml = new YamlConfiguration(); yaml.load(file.toFile());
            if (!yaml.isList("banned-materials")) throw new IllegalArgumentException("banned-materials must be a YAML list");
            EnumSet<Material> result = EnumSet.noneOf(Material.class);
            for (Object value : yaml.getList("banned-materials")) {
                if (!(value instanceof String text)) throw new IllegalArgumentException("Banned materials must be material names");
                Material material = Material.matchMaterial(text.trim());
                if (material == null || !material.isItem() || material.isAir())
                    throw new IllegalArgumentException("Invalid banned item material: " + text);
                result.add(material);
            }
            if (yaml.contains("banned-variants") && !yaml.isList("banned-variants"))
                throw new IllegalArgumentException("banned-variants must be a YAML list");
            List<String> encoded = new ArrayList<>();
            for (Object value : yaml.getList("banned-variants", List.of())) {
                if (!(value instanceof String text)) throw new IllegalArgumentException("Banned variants must be encoded item strings");
                encoded.add(text);
            }
            Set<Material> allowedMaterials = new HashSet<>();
            if (yaml.contains("whitelisted-materials") && !yaml.isList("whitelisted-materials"))
                throw new IllegalArgumentException("whitelisted-materials must be a YAML list");
            for (Object value : yaml.getList("whitelisted-materials", List.of())) {
                Material material = value instanceof String name ? Material.matchMaterial(name.trim()) : null;
                if (material == null || !material.isItem() || material.isAir())
                    throw new IllegalArgumentException("Invalid whitelisted material: " + value);
                allowedMaterials.add(material);
            }
            if (yaml.contains("whitelisted-variants") && !yaml.isList("whitelisted-variants"))
                throw new IllegalArgumentException("whitelisted-variants must be a YAML list");
            List<String> allowedVariants = new ArrayList<>();
            for (Object value : yaml.getList("whitelisted-variants", List.of())) {
                if (!(value instanceof String text)) throw new IllegalArgumentException("Whitelisted variants must be encoded item strings");
                allowedVariants.add(text);
            }
            return new Stored(Set.copyOf(result), List.copyOf(encoded), Set.copyOf(allowedMaterials), List.copyOf(allowedVariants));
        }).whenComplete((loaded, error) -> main(() -> {
            busy = false;
            if (error != null) { failed(sender, error); return; }
            // Bukkit item decoding stays on the server thread; publish only a completely valid snapshot.
            Map<Material, List<ItemStack>> decoded, allowed;
            try {
                decoded = decodeVariants(loaded.variants());
                allowed = decodeVariants(loaded.whitelistVariants());
            } catch (Exception invalid) { failed(sender, invalid); return; }
            materials = loaded.materials(); variants = Map.copyOf(decoded); enabled = nextEnabled; ready = true;
            whitelistMaterials = loaded.whitelistMaterials(); whitelistVariants = Map.copyOf(allowed);
            refreshMenus(); queueOnlineCleanup();
            if (sender != null) tell(sender, "Loaded " + materials.size() + " material bans, " + variants.values().stream().mapToInt(List::size).sum()
                    + " variant bans and " + (whitelistMaterials.size() + whitelistVariants.values().stream().mapToInt(List::size).sum()) + " whitelist rules.");
        }));
    }

    private Map<Material, List<ItemStack>> decodeVariants(List<String> encodedItems) {
        Map<Material, List<ItemStack>> result = new EnumMap<>(Material.class);
        for (String encoded : encodedItems) {
            ItemStack item = ItemStack.deserializeBytes(Base64.getDecoder().decode(encoded));
            if (item.getType().isAir() || !item.hasItemMeta())
                throw new IllegalArgumentException("Variant rules must contain an item with data");
            item.setAmount(1);
            List<ItemStack> entries = result.computeIfAbsent(item.getType(), key -> new ArrayList<>());
            if (entries.stream().noneMatch(item::isSimilar)) entries.add(item);
        }
        return result;
    }

    private List<String> encodeVariants(Map<Material, List<ItemStack>> rules) {
        return rules.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .flatMap(entry -> entry.getValue().stream())
                .map(item -> Base64.getEncoder().encodeToString(item.serializeAsBytes())).toList();
    }

    private void change(Player reviewer, Rule rule, boolean add, boolean whitelist) {
        if (!admin(reviewer) || !ready || closed) return;
        if (busy) { tell(reviewer, "A ban change is being saved; try again shortly."); return; }
        Material material = rule.material();
        if (!material.isItem() || material.isAir()) return;
        Set<Material> selectedMaterials = whitelist ? whitelistMaterials : materials;
        Map<Material, List<ItemStack>> selectedVariants = whitelist ? whitelistVariants : variants;
        boolean present = rule.prototype() == null ? selectedMaterials.contains(material)
                : selectedVariants.getOrDefault(material, List.of()).stream().anyMatch(rule.prototype()::isSimilar);
        if (present == add) {
            tell(reviewer, add ? "That rule already exists." : "That rule no longer exists."); return;
        }
        EnumSet<Material> next = EnumSet.noneOf(Material.class); next.addAll(selectedMaterials);
        Map<Material, List<ItemStack>> nextVariants = new EnumMap<>(Material.class);
        selectedVariants.forEach((type, items) -> nextVariants.put(type, new ArrayList<>(items)));
        if (rule.prototype() == null) {
            if (add) next.add(material); else next.remove(material);
        } else {
            List<ItemStack> entries = nextVariants.computeIfAbsent(material, key -> new ArrayList<>());
            if (add) entries.add(rule.prototype().clone()); else entries.removeIf(rule.prototype()::isSimilar);
            if (entries.isEmpty()) nextVariants.remove(material);
        }
        Set<Material> snapshot = Set.copyOf(next);
        Set<Material> bannedMaterialSnapshot = whitelist ? materials : snapshot;
        Set<Material> allowedMaterialSnapshot = whitelist ? snapshot : whitelistMaterials;
        Map<Material, List<ItemStack>> variantSnapshot = Map.copyOf(nextVariants);
        List<String> encoded, otherEncoded;
        try {
            encoded = encodeVariants(nextVariants);
            otherEncoded = encodeVariants(whitelist ? variants : whitelistVariants);
        } catch (Exception invalid) { failed(reviewer, invalid); return; }
        busy = true;
        submit(() -> {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().setHeader(List.of("Exact ban > whitelist exception > material ban. Rules ignore stack size.",
                    "Whitelist entries do not ban other items. Amethyst Elytra exceptions match its Strafe ID across wear/broken appearances.",
                    "Edit through /strafe banitems; reload manual edits with /strafe banitems reload."));
            yaml.set("banned-materials", bannedMaterialSnapshot.stream().map(Enum::name).sorted().toList());
            yaml.set("banned-variants", whitelist ? otherEncoded : encoded);
            yaml.set("whitelisted-materials", allowedMaterialSnapshot.stream().map(Enum::name).sorted().toList());
            yaml.set("whitelisted-variants", whitelist ? encoded : otherEncoded);
            Path temp = Files.createTempFile(file.getParent(), "banneditems-save-", ".tmp");
            try {
                Files.writeString(temp, yaml.saveToString(), java.nio.charset.StandardCharsets.UTF_8);
                try { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException unsupported) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
            } finally { Files.deleteIfExists(temp); }
            return snapshot;
        }).whenComplete((saved, error) -> main(() -> {
            busy = false;
            if (error != null) { failed(reviewer, error); return; }
            if (whitelist) { whitelistMaterials = saved; whitelistVariants = variantSnapshot; }
            else { materials = saved; variants = variantSnapshot; }
            String label = material.name() + (rule.prototype() == null ? " (all variants)" : " (matching data only)");
            String action = whitelist ? (add ? "Whitelisted " : "Removed whitelist for ") : (add ? "Banned " : "Unbanned ");
            tell(reviewer, action + label + ".");
            plugin.getLogger().info(reviewer.getName() + ": " + action + label);
            refreshMenus(); queueOnlineCleanup();
        }));
    }

    private void open(Player player, int requested, boolean whitelist) {
        List<Rule> sorted = new ArrayList<>();
        (whitelist ? whitelistMaterials : materials).forEach(material -> sorted.add(new Rule(material, null)));
        (whitelist ? whitelistVariants : variants).forEach((material, items) -> items.forEach(item -> sorted.add(new Rule(material, item))));
        sorted.sort(Comparator.comparing((Rule rule) -> rule.material().name()).thenComparing(rule -> rule.prototype() != null));
        int pages = Math.max(1, (sorted.size() + 44) / 45), page = Math.max(0, Math.min(requested, pages - 1));
        Menu menu = new Menu(page, pages, whitelist);
        for (int index = page * 45; index < Math.min(sorted.size(), (page + 1) * 45); index++) {
            Rule rule = sorted.get(index); int slot = index % 45;
            menu.entries.put(slot, rule);
            ItemStack display = rule.prototype() == null ? new ItemStack(rule.material()) : rule.prototype().clone();
            var meta = display.getItemMeta();
            List<Component> lore = new ArrayList<>(meta.lore() == null ? List.of() : meta.lore());
            String match = rule.prototype() == null ? "entire material"
                    : whitelist && amethystVariant(rule.prototype()) ? "Amethyst Elytra, any durability" : "matching item data only";
            lore.add(Component.text((whitelist ? "Whitelist: " : "Ban: ") + match, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("Click with an empty cursor to remove rule.", NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false));
            meta.lore(lore); display.setItemMeta(meta);
            menu.inventory.setItem(slot, display);
        }
        if (page > 0) menu.inventory.setItem(45, icon(Material.ARROW, "Previous page"));
        menu.inventory.setItem(48, icon(Material.PAPER, enabled ? "Item bans enabled" : "Item bans disabled",
                "Click an item in your inventory or hold/drag it above.",
                "Plain item: entire material. Data: exact variant.",
                "Vanilla Elytra: entire material, including worn/enchanted.",
                "Exact ban > whitelist exception > material ban.",
                "Whitelist entries do not ban other items.",
                "Editing " + (whitelist ? "whitelist" : "bans") + ". Enforcement applies to admins too."));
        menu.inventory.setItem(49, icon(Material.BARRIER, "Close"));
        if (page + 1 < pages) menu.inventory.setItem(52, icon(Material.ARROW, "Next page"));
        menu.inventory.setItem(53, icon(whitelist ? Material.BLACK_BANNER : Material.WHITE_BANNER,
                whitelist ? "Switch to blacklist" : "Switch to whitelist", "Click to switch editor mode."));
        player.openInventory(menu.inventory);
    }

    private ItemStack icon(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material); var meta = item.getItemMeta();
        meta.displayName(Component.text(name, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        meta.lore(Arrays.stream(lore).map(text -> Component.text(text, NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false)).toList());
        item.setItemMeta(meta); return item;
    }

    private void refreshMenus() {
        for (Player player : Bukkit.getOnlinePlayers())
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu)
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (player.isOnline() && player.getOpenInventory().getTopInventory() == menu.inventory) {
                        if (admin(player)) open(player, menu.page, menu.whitelist); else player.closeInventory();
                    }
                });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getView().getTopInventory().getHolder() instanceof Menu menu) {
            event.setCancelled(true);
            if (!admin(player)) { Bukkit.getScheduler().runTask(plugin, () -> player.closeInventory()); return; }
            int slot = event.getRawSlot();
            if (slot < 0) return;
            if (slot < 45 && event.getCursor() != null && !event.getCursor().getType().isAir()) {
                change(player, Rule.from(event.getCursor()), true, menu.whitelist); return;
            }
            if (slot >= menu.inventory.getSize()) {
                ItemStack item = event.getCurrentItem();
                if (item != null && !item.getType().isAir()) change(player, Rule.from(item), true, menu.whitelist);
                return;
            }
            if (event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT) return;
            if (event.getCursor() != null && !event.getCursor().getType().isAir()) return;
            if (slot == 49) Bukkit.getScheduler().runTask(plugin, () -> player.closeInventory());
            else if (slot == 53)
                Bukkit.getScheduler().runTask(plugin, () -> { if (player.isOnline() && admin(player)) open(player, 0, !menu.whitelist); });
            else if ((slot == 45 || slot == 52) && menu.inventory.getItem(slot) != null)
                Bukkit.getScheduler().runTask(plugin, () -> { if (player.isOnline() && admin(player)) open(player, menu.page + (slot == 45 ? -1 : 1), menu.whitelist); });
            else if (menu.entries.containsKey(slot)) change(player, menu.entries.get(slot), false, menu.whitelist);
            return;
        }
        ItemStack hotbar = event.getHotbarButton() >= 0 ? player.getInventory().getItem(event.getHotbarButton()) : null;
        if (banned(event.getCurrentItem()) || banned(event.getCursor()) || banned(hotbar)
                || event.getClick() == ClickType.SWAP_OFFHAND && banned(player.getInventory().getItemInOffHand())) {
            event.setCancelled(true); warn(player); queueCleanup(player);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu menu) {
            event.setCancelled(true);
            if (event.getWhoClicked() instanceof Player player && admin(player)
                    && event.getRawSlots().stream().anyMatch(slot -> slot < 45)) change(player, Rule.from(event.getOldCursor()), true, menu.whitelist);
        } else if (banned(event.getOldCursor())) { event.setCancelled(true); if (event.getWhoClicked() instanceof Player player) queueCleanup(player); }
    }

    public boolean isBanned(Material material) { return ready && enabled && materials.contains(material); }
    public boolean isBanned(ItemStack item) {
        if (!ready || !enabled || item == null || item.getType().isAir()) return false;
        for (ItemStack prototype : variants.getOrDefault(item.getType(), List.of()))
            if (prototype.isSimilar(item)) return true;
        for (ItemStack prototype : whitelistVariants.getOrDefault(item.getType(), List.of()))
            if (whitelistedVariant(prototype, item)) return false;
        // A material whitelist cannot override a material ban (equal specificity).
        return materials.contains(item.getType());
    }
    private boolean whitelistedVariant(ItemStack prototype, ItemStack item) {
        if (prototype.isSimilar(item)) return true;
        // Durability, lockout PDC and the broken-wing model change during normal use.
        // Only the real Strafe marker grants this exception, never a name/model alone.
        return prototype.getType() == item.getType() && amethystVariant(prototype) && amethystVariant(item);
    }
    private boolean amethystVariant(ItemStack item) {
        return item.hasItemMeta() && "amethyst_elytra".equals(item.getItemMeta().getPersistentDataContainer()
                .get(customItemId, PersistentDataType.STRING));
    }
    private boolean banned(ItemStack item) { return isBanned(item); }
    private void queueOnlineCleanup() {
        if (enabled && (!materials.isEmpty() || !variants.isEmpty())) for (Player player : Bukkit.getOnlinePlayers()) queueCleanup(player);
    }
    public void queueCleanup(Player player) {
        if (closed || !ready || !enabled || (materials.isEmpty() && variants.isEmpty()) || !cleanupQueued.add(player.getUniqueId())) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            cleanupQueued.remove(player.getUniqueId());
            if (!player.isOnline() || !enabled || closed) return;
            if (plugin instanceof StrafeSMPCore core && core.combatRecoveryPending(player)) return;
            boolean removed = false;
            for (int slot = 0; slot < player.getInventory().getSize(); slot++)
                if (banned(player.getInventory().getItem(slot))) { player.getInventory().setItem(slot, null); removed = true; }
            if (banned(player.getItemOnCursor())) { player.setItemOnCursor(null); removed = true; }
            if (removed) warn(player);
        });
    }
    private void warn(Player player) {
        long now = System.currentTimeMillis();
        if (now - lastNotice.getOrDefault(player.getUniqueId(), 0L) >= 2000) {
            lastNotice.put(player.getUniqueId(), now); tell(player, "That item is banned on StrafeMC.");
        }
    }

    @EventHandler public void join(PlayerJoinEvent event) { queueCleanup(event.getPlayer()); }
    @EventHandler public void respawn(PlayerRespawnEvent event) { queueCleanup(event.getPlayer()); }
    @EventHandler public void quit(PlayerQuitEvent event) { lastNotice.remove(event.getPlayer().getUniqueId()); }
    @EventHandler public void inventoryChange(PlayerInventorySlotChangeEvent event) {
        if (banned(event.getNewItemStack())) { event.setShouldTriggerAdvancements(false); queueCleanup(event.getPlayer()); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && banned(event.getItem().getItemStack())) {
            event.setCancelled(true); event.getItem().remove(); warn(player);
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void spawn(ItemSpawnEvent event) { if (banned(event.getEntity().getItemStack())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void use(PlayerInteractEvent event) {
        if (banned(event.getItem())) { event.setUseItemInHand(Event.Result.DENY); event.setUseInteractedBlock(Event.Result.DENY); warn(event.getPlayer()); queueCleanup(event.getPlayer()); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interactEntity(PlayerInteractEntityEvent event) {
        if (banned(event.getPlayer().getInventory().getItem(event.getHand()))) { event.setCancelled(true); queueCleanup(event.getPlayer()); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) { if (banned(event.getItemInHand())) { event.setCancelled(true); queueCleanup(event.getPlayer()); } }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) { if (banned(event.getItem())) { event.setCancelled(true); queueCleanup(event.getPlayer()); } }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player player && banned(player.getInventory().getItemInMainHand())) { event.setCancelled(true); queueCleanup(player); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void shoot(EntityShootBowEvent event) { if (banned(event.getBow()) || banned(event.getConsumable())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void craft(CraftItemEvent event) { if (banned(event.getCurrentItem()) || banned(event.getRecipe().getResult())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void prepare(PrepareItemCraftEvent event) { if (banned(event.getInventory().getResult())) event.getInventory().setResult(null); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void smelt(FurnaceSmeltEvent event) { if (banned(event.getResult())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(InventoryMoveItemEvent event) { if (banned(event.getItem())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void hopperPickup(InventoryPickupItemEvent event) { if (banned(event.getItem().getItemStack())) { event.setCancelled(true); event.getItem().remove(); } }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void dispense(BlockDispenseEvent event) { if (banned(event.getItem())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) { if (banned(event.getMainHandItem()) || banned(event.getOffHandItem())) { event.setCancelled(true); queueCleanup(event.getPlayer()); } }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void glide(EntityToggleGlideEvent event) {
        if (event.isGliding() && event.getEntity() instanceof Player player && banned(player.getInventory().getChestplate())) {
            event.setCancelled(true); queueCleanup(player);
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void death(PlayerDeathEvent event) { event.getDrops().removeIf(this::banned); }
    @EventHandler(priority = EventPriority.MONITOR)
    public void inventoryClose(InventoryCloseEvent event) { if (event.getPlayer() instanceof Player player) queueCleanup(player); }

    private <T> CompletableFuture<T> submit(Callable<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        try { worker.execute(() -> { try { result.complete(action.call()); } catch (Exception error) { result.completeExceptionally(error); } }); }
        catch (RejectedExecutionException error) { result.completeExceptionally(error); }
        return result;
    }
    private void main(Runnable task) {
        if (closed || !plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> { if (!closed) task.run(); });
    }
    private void failed(CommandSender sender, Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        plugin.getLogger().log(java.util.logging.Level.SEVERE, "Banned item configuration could not be loaded/saved; previous bans retained", error);
        if (sender != null) tell(sender, "Could not load/save banneditems.yml. Previous bans retained; check the server log.");
    }
    private void tell(CommandSender sender, String message) { sender.sendMessage(Component.text("StrafeMC » ", NamedTextColor.AQUA).append(Component.text(message, NamedTextColor.WHITE))); }
    @Override public void close() {
        closed = true; worker.shutdown(); HandlerList.unregisterAll(this);
        for (Player player : Bukkit.getOnlinePlayers()) if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) player.closeInventory();
        cleanupQueued.clear(); lastNotice.clear();
    }
}
