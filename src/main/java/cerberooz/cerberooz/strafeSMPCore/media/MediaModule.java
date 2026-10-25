package cerberooz.cerberooz.strafeSMPCore.media;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;

import io.papermc.paper.event.player.AsyncChatEvent;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.net.*;
import java.nio.file.Path;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public final class MediaModule implements Listener, CommandExecutor, TabCompleter, AutoCloseable {
    record Platform(
            String key,
            String name,
            List<String> hosts,
            String texture,
            List<String> commands,
            List<String> rewards) {}

    record Wizard(String title, String link, String inferred, long expires) {}
    record Rejection(String id, int page, long expires) {}
    private final Map<UUID, Rejection> rejections = new ConcurrentHashMap<>();

    final StrafeSMPCore plugin;
    private final Messages messages;
    // Minecraft-Heads: Green Checkmark (21774), Red Cross (104222).
    private static final String APPROVED_TEXTURE = "4312ca4632def5ffaf2eb0d9d7cc7b55a50c4e3920d90372aab140781f5dfbc4";
    private static final String DENIED_TEXTURE = "d09e70aff1086f6287319f31a7f62e56e1b6cd8475943b067c98a8b38d30f948";
    // Opened empty cardboard parcel: head #23876, distinct from approval's tick.
    private static final String CLAIMED_TEXTURE = "e3ba7a9d97c52418e9d84654adb04aba6f30b67608ffe041661db3c754c07843";
    private static final Pattern CHAT_HIGHLIGHTS = Pattern.compile(
            "/media(?: (?:cancel|mine|reload|resolve))?\\b|\\b(?:video title|title|HTTPS content link|content link|platform|submission|rewards?|review|approved|denied|withdrawn|cancelled|YouTube|TikTok)\\b",
            Pattern.CASE_INSENSITIVE);
    final MediaStore store;
    private final Map<UUID, Wizard> wizards = new ConcurrentHashMap<>();
    private final Set<UUID> inputPending = ConcurrentHashMap.newKeySet();
    private final Set<String> delivering = new HashSet<>();
    private Map<String, Platform> platforms = Map.of();
    private YamlConfiguration config;
    private boolean ready, closed;
    private MediaDiscord discord;
    private BukkitTask tick, rewardTick;
    private final ArrayDeque<QueuedReward> rewardQueue = new ArrayDeque<>();

    private record QueuedReward(Player player, MediaStore.Delivery delivery) {}

    private final ArrayDeque<QueuedReward> dispatchQueue = new ArrayDeque<>();
    private boolean dispatchPreparing;
    private QueuedReward preparingReward;
    private final Map<String, org.bukkit.profile.PlayerProfile> headProfiles = new HashMap<>();
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z");

    static final class Menu implements InventoryHolder {
        Inventory inventory;
        final String kind, id;
        final int page;
        final Map<Integer, String> entries = new HashMap<>();
        boolean busy;
        Wizard draft;
        Platform offered;

        Menu(String kind, String id, int page) {
            this.kind = kind;
            this.id = id;
            this.page = page;
        }

        public Inventory getInventory() {
            return inventory;
        }
    }

    public MediaModule(StrafeSMPCore plugin, Messages messages) {
        this.plugin = plugin;
        this.messages = messages;
        Path nodeFile = plugin.getDataFolder().toPath().resolve("media/node-id.txt");
        String node;
        try {
            java.nio.file.Files.createDirectories(nodeFile.getParent());
            if (!java.nio.file.Files.exists(nodeFile))
                java.nio.file.Files.writeString(
                        nodeFile,
                        UUID.randomUUID().toString(),
                        java.nio.file.StandardOpenOption.CREATE_NEW);
            node = UUID.fromString(java.nio.file.Files.readString(nodeFile).trim()).toString();
        } catch (Exception e) {
            throw new IllegalStateException("Could not initialize Media backend identity", e);
        }
        store =
                new MediaStore(
                        plugin.getDatabase(),
                        plugin.getDataFolder().toPath().resolve("media/media.db"),
                        node);
        reload();
        rewardTick = Bukkit.getScheduler().runTaskTimer(plugin, this::drainRewards, 1, 1);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        plugin.getCommand("media").setExecutor(this);
        plugin.getCommand("media").setTabCompleter(this);
        store.start()
                .whenComplete(
                        (v, e) ->
                                main(
                                        () -> {
                                            if (e != null) {

                                                plugin.getLogger()
                                                        .severe(
                                                                "Media storage unavailable: "
                                                                        + e.getMessage());
                                                return;
                                            }
                                            ready = true;
                                            Bukkit.getOnlinePlayers().forEach(this::resume);
                                        }));
        tick =
                Bukkit.getScheduler()
                        .runTaskTimer(
                                plugin,
                                () -> {
                                    long now = System.currentTimeMillis();
                                    rejections.entrySet().removeIf(e -> {
                                        if (e.getValue().expires() > now) return false;
                                        Player reviewer = Bukkit.getPlayer(e.getKey());
                                        if (reviewer != null) sendMedia(reviewer, "Rejection timed out. No decision was saved.");
                                        return true;
                                    });
                                    wizards.entrySet()
                                            .removeIf(
                                                    e -> {
                                                        if (e.getValue().expires() > now)
                                                            return false;
                                                        Player p = Bukkit.getPlayer(e.getKey());
                                                        if (p != null) closeSubmissionPreview(p);
                                                        if (p != null)
                                                            sendMedia(p, 
                                                                    "Media submission timed out."
                                                                            + " Use /media to start"
                                                                            + " again.");
                                                        return true;
                                                    });
                                    if (discord != null && ready && enabled()) discord.flush();
                                },
                                100,
                                200);
    }

    public void reload() {
        for (String file : List.of("media/config.yml", "media/rewards.yml"))
            cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.updateUnchecked(plugin, file);
        YamlConfiguration next = new YamlConfiguration(), rewards = new YamlConfiguration();
        try {
            next.load(new File(plugin.getDataFolder(), "media/config.yml"));
            rewards.load(new File(plugin.getDataFolder(), "media/rewards.yml"));
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not load Media YAML", e);
        }
        String channelId = next.getString("submission-send-channel", "");
        if (!channelId.isEmpty() && !channelId.matches("[0-9]{15,22}"))
            throw new IllegalArgumentException("Invalid Discord channel ID");
        for (String list : List.of("submission-decision-roles", "submission-decision-members"))
            if (next.getStringList(list).stream().anyMatch(id -> !id.matches("[0-9]{15,22}")))
                throw new IllegalArgumentException("Invalid Discord IDs in " + list);
        Map<String, Platform> parsed = new LinkedHashMap<>();
        var section = rewards.getConfigurationSection("platforms");
        if (section != null)
            for (String key : section.getKeys(false)) {
                String base = "platforms." + key + ".";
                List<String> commands = rewards.getStringList(base + "commands");
                if (rewards.getString(base + "name", key).isBlank()
                        || rewards.getString(base + "name", key).length() > 50)
                    throw new IllegalArgumentException("Invalid Media platform name");
                if (!key.matches("[a-z0-9_-]{1,32}")
                        || commands.size() > 32
                        || commands.stream()
                                .anyMatch(
                                        c ->
                                                c.isBlank()
                                                        || c.length() > 512
                                                        || c.contains("\n")
                                                        || c.contains("\r")))
                    throw new IllegalArgumentException("Invalid media reward platform: " + key);
                List<String> labels = rewards.getStringList(base + "rewards");
                if (labels.size() > 32 || labels.stream().anyMatch(s -> s.length() > 200))
                    throw new IllegalArgumentException("Media reward descriptions are too large");
                parsed.put(
                        key,
                        new Platform(
                                key,
                                rewards.getString(base + "name", key),
                                rewards.getStringList(base + "hosts").stream()
                                        .map(s -> s.toLowerCase(Locale.ROOT))
                                        .toList(),
                                rewards.getString(base + "head-texture", ""),
                                List.copyOf(commands),
                                List.copyOf(labels)));
            }
        if (parsed.isEmpty())
            throw new IllegalArgumentException("Configure at least one media platform");
        config = next;
        platforms = Collections.unmodifiableMap(parsed);
        headProfiles.clear();
        if (discord == null && Bukkit.getPluginManager().isPluginEnabled("DiscordSRV"))
            try {
                discord = new MediaDiscord(this);
            } catch (LinkageError | RuntimeException e) {
                plugin.getLogger()
                        .warning("Media Discord integration unavailable: " + e.getMessage());
            }
    }

    boolean enabled() {
        return config.getBoolean("enabled", true);
    }

    String channel() {
        return config.getString("submission-send-channel", "");
    }

    Set<String> decisionRoles() {
        return Set.copyOf(config.getStringList("submission-decision-roles"));
    }

    Set<String> decisionMembers() {
        return Set.copyOf(config.getStringList("submission-decision-members"));
    }

    void main(Runnable r) {
        if (!closed && plugin.isEnabled())
            try {
                Bukkit.getScheduler()
                        .runTask(
                                plugin,
                                () -> {
                                    if (!closed) r.run();
                                });
            } catch (IllegalStateException ignored) {
            }
    }

    private boolean admin(Player p) {
        return p.isOp()
                || p.hasPermission("strafesmpcore.admin")
                || p.hasPermission("strafesmpcore.media.admin");
    }

    private boolean access(Player p) {
        return enabled() && (admin(p) || p.hasPermission("strafesmpcore.user.media"));
    }

    private <T> void result(Player p, CompletableFuture<T> f, Consumer<T> success) {
        InventoryHolder source = p.getOpenInventory().getTopInventory().getHolder();
        f.whenComplete(
                (v, e) ->
                        main(
                                () -> {
                                    if (!p.isOnline()) return;
                                    if (e != null) {
                                        if (p.getOpenInventory().getTopInventory().getHolder()
                                                        == source
                                                && source instanceof Menu menu) {
                                            menu.busy = false;
                                            if (menu.kind.equals("submit")) p.closeInventory();
                                        }

                                        sendMedia(p, 
                                                "Media action failed. The request may already"
                                                    + " exist; reopen /media before trying again.");
                                        plugin.getLogger()
                                                .warning("Media action failed: " + e.getMessage());
                                    } else success.accept(v);
                                }));
    }

    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sendMedia(sender, "Use /media in-game.");
            return true;
        }
        if (!access(p)) {
            sendMedia(p, "You cannot use the Media module.");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("cancel")) {
            rejections.remove(p.getUniqueId());
            wizards.remove(p.getUniqueId());
            closeSubmissionPreview(p);
            sendMedia(p, "Media submission cancelled.");
            return true;
        }
        if (!ready) {
            sendMedia(p, "Media storage is not ready. Try again shortly.");
            return true;
        }
        if (admin(p) && args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            try {
                reload();

                sendMedia(p, "Media settings reloaded.");
            } catch (Exception e) {
                sendMedia(p, "Invalid media configuration: " + e.getMessage());
            }
            return true;
        }
        if (admin(p)
                && args.length == 3
                && args[0].equalsIgnoreCase("resolve")
                && Set.of("retry", "delivered").contains(args[2].toLowerCase(Locale.ROOT))) {
            boolean retry = args[2].equalsIgnoreCase("retry");
            plugin.getLogger()
                    .warning(
                            "Media reward resolution by "
                                    + p.getName()
                                    + ": "
                                    + args[1]
                                    + " "
                                    + args[2]);
            result(
                    p,
                    store.resolve(args[1], retry),
                    ok -> {
                        sendMedia(p, 
                                ok
                                        ? "Reward step resolved. Owner can click to resume"
                                                + " delivery."
                                        : "No submission waiting for review with that ID.");
                        refreshDiscord(args[1]);
                    });
            return true;
        }
        open(p, 0, admin(p) && !(args.length > 0 && args[0].equalsIgnoreCase("mine")));
        return true;
    }

    public List<String> onTabComplete(CommandSender s, Command c, String a, String[] args) {
        if (!(s instanceof Player p) || !access(p)) return List.of();
        return args.length == 1
                ? (admin(p) ? List.of("mine", "cancel", "reload", "resolve") : List.of("cancel"))
                : args.length == 3 && admin(p) && args[0].equalsIgnoreCase("resolve")
                        ? List.of("retry", "delivered")
                        : List.of();
    }

    private void sendMedia(CommandSender recipient, String value) {
        // Build literal components so player titles and error details cannot inject formatting.
        Component message = Component.empty().color(NamedTextColor.WHITE)
                .decoration(TextDecoration.BOLD, false).decoration(TextDecoration.ITALIC, false);
        var matcher = CHAT_HIGHLIGHTS.matcher(value);
        int previous = 0;
        while (matcher.find()) {
            message = message.append(Component.text(value.substring(previous, matcher.start()), NamedTextColor.WHITE));
            Component keyword = Component.text(matcher.group(), NamedTextColor.AQUA);
            if (matcher.group().startsWith("/media")) {
                String command = matcher.group();
                boolean cancel = command.equalsIgnoreCase("/media cancel");
                keyword = Component.text("[" + command + "]", NamedTextColor.AQUA)
                        .clickEvent(cancel ? ClickEvent.runCommand(command) : ClickEvent.suggestCommand(command))
                        .hoverEvent(HoverEvent.showText(Component.text(
                                cancel ? "Click to cancel submission" : "Click to use " + command,
                                NamedTextColor.WHITE)));
            }
            message = message.append(keyword);
            previous = matcher.end();
        }
        messages.sendComponent(recipient,
                message.append(Component.text(value.substring(previous), NamedTextColor.WHITE)));
    }

    private void sendMedia(CommandSender recipient, Component value) {
        messages.sendComponent(recipient, value.colorIfAbsent(NamedTextColor.WHITE)
                .decoration(TextDecoration.BOLD, false).decoration(TextDecoration.ITALIC, false));
    }

    private ItemStack item(Material material, String name, List<String> lore) {
        return componentItem(material,
                Component.text(name, NamedTextColor.AQUA).decorate(TextDecoration.BOLD),
                lore.stream().<Component>map(line -> Component.text(line, NamedTextColor.WHITE)).toList());
    }

    private ItemStack componentItem(Material material, Component name, List<Component> lore) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta();
        meta.displayName(name.decoration(TextDecoration.ITALIC, false));
        meta.lore(lore.stream().map(line -> line.decoration(TextDecoration.ITALIC, false)).toList());
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack submission(MediaStore.Row r, boolean admin) {
        List<Component> lore = new ArrayList<>();
        lore.add(Component.empty());
        if (admin) lore.add(mediaDetail("Requestor", r.name()));
        lore.add(mediaDetail("Platform", platformName(r.platform())));
        lore.add(mediaDetail("Link", r.link()));
        lore.add(mediaDetail("Submitted", submittedTime(r.submitted())));
        NamedTextColor statusColor = switch (r.status()) {
            case "APPROVED", "CLAIMED" -> NamedTextColor.GREEN;
            case "PENDING", "CLAIMING" -> NamedTextColor.YELLOW;
            case "DENIED", "WITHDRAWN", "REVIEW" -> NamedTextColor.RED;
            default -> NamedTextColor.WHITE;
        };
        lore.add(Component.text("Status: ", NamedTextColor.AQUA)
                .append(Component.text(r.status(), statusColor).decorate(TextDecoration.BOLD)));
        if (!r.rejectionReason().isBlank()) {
            lore.add(mediaDetail("Rejection reason", ""));
            String reason = r.rejectionReason();
            for (int offset = 0; offset < reason.length(); offset += 50)
                lore.add(Component.text(reason.substring(offset, Math.min(offset + 50, reason.length())), NamedTextColor.WHITE));
        }
        lore.add(Component.empty());
        lore.add(Component.text(
                Set.of("PENDING", "DENIED", "WITHDRAWN").contains(r.status())
                        ? "Rewards if approved" : "Approved rewards",
                NamedTextColor.AQUA).decorate(TextDecoration.BOLD));
        if (r.rewards().isEmpty()) lore.add(Component.text("  No rewards configured", NamedTextColor.GRAY));
        else for (String reward : r.rewards()) {
            lore.add(Component.text("  • ", NamedTextColor.BLUE)
                    .append(Component.text(reward, NamedTextColor.WHITE)));
        }
        lore.add(Component.empty());
        if (admin) {
            lore.add(mediaDetail("Left click", "Open content link"));
            if (r.status().equals("PENDING")) lore.add(mediaDetail("Right click", "Review submission"));
            lore.add(Component.text("ID: " + r.id(), NamedTextColor.DARK_GRAY));
        } else if (Set.of("APPROVED", "CLAIMING").contains(r.status())) {
            lore.add(Component.text("Click to claim rewards", NamedTextColor.GREEN).decorate(TextDecoration.BOLD));
        } else if (r.status().equals("PENDING")) lore.add(mediaDetail("Right click", "Withdraw request"));
        if (r.status().equals("REVIEW")) lore.add(Component.text("Reward delivery requires staff review.", NamedTextColor.RED));
        ItemStack item = componentItem(Material.PLAYER_HEAD,
                Component.text(r.title(), NamedTextColor.WHITE).decorate(TextDecoration.BOLD), lore);
        Platform platform = platforms.get(r.platform());
        String texture = switch (r.status()) {
            case "CLAIMED" -> CLAIMED_TEXTURE;
            case "APPROVED", "CLAIMING", "REVIEW" -> APPROVED_TEXTURE;
            case "DENIED" -> DENIED_TEXTURE;
            default -> platform == null ? "" : platform.texture();
        };
        if (texture.matches("[a-f0-9]{64}"))
            try {
                var profile = headProfiles.get(texture);
                if (profile == null) {
                    profile =
                            Bukkit.createPlayerProfile(
                                    UUID.nameUUIDFromBytes(
                                            texture
                                                    .getBytes(
                                                            java.nio.charset.StandardCharsets
                                                                    .UTF_8)));
                    var textures = profile.getTextures();
                    textures.setSkin(
                            new URL(
                                    "https://textures.minecraft.net/texture/"
                                            + texture));
                    profile.setTextures(textures);
                    headProfiles.put(texture, profile);
                }
                SkullMeta meta = (SkullMeta) item.getItemMeta();
                meta.setOwnerProfile(profile);
                item.setItemMeta(meta);
            } catch (MalformedURLException ignored) {
            }
        return item;
    }

    private static Component mediaDetail(String label, String value) {
        return Component.text(label + ": ", NamedTextColor.AQUA)
                .append(Component.text(value, NamedTextColor.WHITE));
    }

    String submittedTime(long millis) {
        return TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }

    String platformName(String key) {
        Platform p = platforms.get(key);
        return p == null ? key : p.name();
    }

    private Menu menu(Player p, String kind, String id, int page, int size, String title) {
        Menu m = new Menu(kind, id, page);
        m.inventory = Bukkit.createInventory(m, size, Component.text(title));
        return m;
    }

    private void open(Player p, int page, boolean all) {
        if (!p.isOnline() || !access(p) || !ready) return;
        Menu loading = menu(p, all ? "all" : "mine", "", page, 54, "Media - Loading");
        p.openInventory(loading.inventory);
        result(
                p,
                store.page(all ? null : p.getUniqueId().toString(), page),
                rows -> {
                    if (!access(p) || p.getOpenInventory().getTopInventory().getHolder() != loading)
                        return;
                    Menu m =
                            menu(
                                    p,
                                    all ? "all" : "mine",
                                    "",
                                    page,
                                    54,
                                    all ? "Media - All submissions" : "Media - My submissions");
                    for (int i = 0; i < Math.min(45, rows.size()); i++) {
                        m.entries.put(i, rows.get(i).id());
                        m.inventory.setItem(i, submission(rows.get(i), all));
                    }
                    if (page > 0)
                        m.inventory.setItem(45, item(Material.ARROW, "Previous page", List.of()));
                    m.inventory.setItem(
                            49,
                            item(
                                    Material.GREEN_CONCRETE,
                                    "Submit new Media",
                                    List.of(
                                            "Title → HTTPS link → platform → confirm",
                                            "Use /media cancel to cancel.")));
                    m.inventory.setItem(48, item(Material.BARRIER, "Close", List.of()));
                    if (admin(p))
                        m.inventory.setItem(
                                50,
                                item(
                                        Material.BOOK,
                                        all ? "My submissions" : "All submissions",
                                        List.of()));
                    if (rows.size() > 45)
                        m.inventory.setItem(53, item(Material.ARROW, "Next page", List.of()));
                    p.openInventory(m.inventory);
                });
    }

    private void closeSubmissionPreview(Player player) {
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu
                && menu.kind.equals("submit")) player.closeInventory();
    }

    private void preview(Player player, String title, String link, String key) {
        Platform platform = platforms.get(key);
        if (platform == null) {
            sendMedia(player, "Platform configuration changed. Start again with /media.");
            wizards.remove(player.getUniqueId());
            return;
        }
        Wizard draft = new Wizard(title, link, key, System.currentTimeMillis() + 300000);
        wizards.put(player.getUniqueId(), draft);
        Menu menu = menu(player, "submit", key, 0, 27, "Confirm Media submission");
        menu.draft = draft;
        menu.offered = platform;
        menu.inventory.setItem(
                13,
                submission(
                        new MediaStore.Row(
                                "",
                                player.getUniqueId().toString(),
                                player.getName(),
                                title,
                                key,
                                link,
                                System.currentTimeMillis(),
                                "PENDING",
                                platform.commands(),
                                platform.rewards(),
                                0,
                                "",
                                ""),
                        false));
        menu.inventory.setItem(
                11,
                item(
                        Material.GREEN_CONCRETE,
                        "Confirm submission",
                        List.of("Send this request for review.")));
        menu.inventory.setItem(15, item(Material.RED_CONCRETE, "Cancel", List.of()));
        menu.inventory.setItem(
                22,
                item(
                        Material.WRITABLE_BOOK,
                        "Edit submission",
                        List.of("Restart the title and link prompts.")));
        player.openInventory(menu.inventory);
    }

    @EventHandler
    public void closePreview(InventoryCloseEvent event) {
        if (event.getInventory().getHolder() instanceof Menu menu && menu.kind.equals("submit"))
            wizards.remove(event.getPlayer().getUniqueId(), menu.draft);
    }

    private void confirm(Player p, MediaStore.Row row, boolean review, int sourcePage) {
        Menu m =
                menu(
                        p,
                        review ? "review" : "withdraw",
                        row.id(),
                        sourcePage,
                        27,
                        review ? "Review submission" : "Withdraw submission?");
        m.inventory.setItem(13, submission(row, review));
        m.inventory.setItem(
                11,
                item(
                        Material.GREEN_CONCRETE,
                        review ? "Approve" : "Confirm withdrawal",
                        List.of()));
        m.inventory.setItem(15, item(Material.RED_CONCRETE, review ? "Deny" : "Cancel", List.of()));
        if (review) m.inventory.setItem(22, item(Material.ARROW, "Back", List.of()));
        p.openInventory(m.inventory);
    }

    @EventHandler
    public void click(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)
                || m.busy
                || e.getRawSlot() < 0
                || e.getRawSlot() >= m.inventory.getSize()) return;
        int slot = e.getRawSlot();
        boolean right = e.isRightClick();
        m.busy = true;
        main(
                () -> {
                    if (!p.isOnline() || p.getOpenInventory().getTopInventory().getHolder() != m)
                        return;
                    m.busy = false;
                    if (!access(p)) return;
                    if (m.kind.equals("submit")) {
                        if (m.draft != wizards.get(p.getUniqueId())
                                || m.draft.expires() < System.currentTimeMillis()) {
                            wizards.remove(p.getUniqueId(), m.draft);
                            p.closeInventory();
                            sendMedia(p, 
                                    "Submission expired or was cancelled. Use /media to start"
                                            + " again.");
                            return;
                        }
                        if (slot == 11) {
                            m.busy = true;
                            submit(p, m.draft.title(), m.draft.link(), m.offered);
                        } else if (slot == 15) {
                            wizards.remove(p.getUniqueId());
                            open(p, 0, false);
                            sendMedia(p, "Media submission cancelled.");
                        } else if (slot == 22) {
                            wizards.put(
                                    p.getUniqueId(),
                                    new Wizard(
                                            null, null, null, System.currentTimeMillis() + 300000));
                            p.closeInventory();
                            sendMedia(p, 
                                    "Enter the corrected title. You will re-enter the link. /media"
                                            + " cancel to cancel.");
                        }
                        return;
                    }
                    if (m.kind.equals("mine") || m.kind.equals("all")) {
                        boolean all = m.kind.equals("all");
                        if (all && !admin(p)) return;
                        if (slot == 49) {
                            p.closeInventory();
                            wizards.put(
                                    p.getUniqueId(),
                                    new Wizard(
                                            null, null, null, System.currentTimeMillis() + 300000));
                            sendMedia(p, 
                                    "Enter the video title in chat. /media cancel to cancel.");
                            return;
                        }
                        if (slot == 48) {
                            p.closeInventory();
                            return;
                        }
                        if (slot == 50 && admin(p)) {
                            open(p, 0, !all);
                            return;
                        }
                        if (slot == 45 && m.page > 0) {
                            open(p, m.page - 1, all);
                            return;
                        }
                        if (slot == 53 && m.inventory.getItem(53) != null) {
                            open(p, m.page + 1, all);
                            return;
                        }
                        String id = m.entries.get(slot);
                        if (id == null) return;
                        m.busy = true;
                        result(
                                p,
                                store.get(id),
                                r -> {
                                    m.busy = false;
                                    if (r == null
                                            || p.getOpenInventory().getTopInventory().getHolder()
                                                    != m
                                            || !access(p)) return;
                                    if (all) {
                                        if (!admin(p)) return;
                                        if (right && r.status().equals("PENDING"))
                                            confirm(p, r, true, m.page);
                                        else if (!right)
                                            sendMedia(p, 
                                                    Component.text(
                                                                    "Open content: ",
                                                                    NamedTextColor.AQUA)
                                                            .append(
                                                                    Component.text(r.link())
                                                                            .clickEvent(
                                                                                    ClickEvent
                                                                                            .openUrl(
                                                                                                    r
                                                                                                            .link()))));
                                    } else if (r.owner().equals(p.getUniqueId().toString())) {
                                        if (right && r.status().equals("PENDING"))
                                            confirm(p, r, false, m.page);
                                        else if (!right
                                                && Set.of("APPROVED", "CLAIMING")
                                                        .contains(r.status())) claim(p, id);
                                    }
                                });
                        return;
                    }
                    if (m.kind.equals("review")) {
                        if (!admin(p)) return;
                        if (slot == 22) {
                            open(p, m.page, true);
                            return;
                        }
                        if (slot == 11 || slot == 15) {
                            if (slot == 15) {
                                wizards.remove(p.getUniqueId());
                                rejections.put(p.getUniqueId(), new Rejection(m.id, m.page,
                                        System.currentTimeMillis() + 300000));
                                p.closeInventory();
                                sendMedia(p, "Enter the rejection reason in chat (1–500 characters). Type cancel to cancel. You have 5 minutes.");
                                return;
                            }
                            m.busy = true;
                            decide(
                                    m.id,
                                    slot == 11 ? "APPROVED" : "DENIED",
                                    "minecraft:" + p.getUniqueId(),
                                    null,
                                    ok -> {
                                        m.busy = false;
                                        sendMedia(p, 
                                                ok
                                                        ? "Submission decision saved."
                                                        : "This submission has already been"
                                                                + " decided.");
                                        open(p, m.page, true);
                                    });
                        }
                    } else if (m.kind.equals("withdraw")) {
                        if (slot == 15) {
                            open(p, m.page, false);
                            return;
                        }
                        if (slot == 11) {
                            m.busy = true;
                            decide(
                                    m.id,
                                    "WITHDRAWN",
                                    "minecraft:" + p.getUniqueId(),
                                    p.getUniqueId().toString(),
                                    ok -> {
                                        sendMedia(p, 
                                                ok
                                                        ? "Submission withdrawn."
                                                        : "Submission can no longer be withdrawn.");
                                        open(p, m.page, false);
                                    });
                        }
                    }
                });
    }

    @EventHandler
    public void drag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void chat(AsyncChatEvent e) {
        if (wizards.containsKey(e.getPlayer().getUniqueId()) || rejections.containsKey(e.getPlayer().getUniqueId())) {
            e.setCancelled(true);
            captureInput(
                    e.getPlayer(), PlainTextComponentSerializer.plainText().serialize(e.message()));
        }
    }

    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.LOWEST)
    public void legacyChat(AsyncPlayerChatEvent e) {
        // DiscordSRV may listen to the legacy event before Paper publishes AsyncChatEvent.
        if (wizards.containsKey(e.getPlayer().getUniqueId()) || rejections.containsKey(e.getPlayer().getUniqueId())) {
            e.setCancelled(true);
            captureInput(e.getPlayer(), e.getMessage());
        }
    }

    private void captureInput(Player player, String input) {
        UUID id = player.getUniqueId();
        Rejection rejection = rejections.get(id);
        if (rejection != null) {
            if (!inputPending.add(id)) return;
            main(() -> {
                try {
                    if (rejections.get(id) != rejection || !player.isOnline()) return;
                    if (!admin(player) || !enabled() || rejection.expires() <= System.currentTimeMillis()) {
                        rejections.remove(id, rejection);
                        sendMedia(player, "Rejection expired or review access is unavailable.");
                        return;
                    }
                    String reason = input.trim();
                    if (reason.equalsIgnoreCase("cancel")) {
                        rejections.remove(id, rejection);
                        sendMedia(player, "Rejection cancelled. No decision was saved.");
                        return;
                    }
                    if (!validRejectionReason(reason)) {
                        sendMedia(player, "Use a reason from 1 to 500 characters on one line.");
                        return;
                    }
                    rejections.remove(id, rejection);
                    decide(rejection.id(), "DENIED", "minecraft:" + id, null, reason, ok -> {
                        sendMedia(player, ok ? "Submission rejected with reason." : "Decision could not be saved; it may already have been reviewed.");
                        if (player.isOnline()) open(player, rejection.page(), true);
                    });
                } finally { inputPending.remove(id); }
            });
            return;
        }
        Wizard expected = wizards.get(id);
        if (expected == null || !inputPending.add(id)) return;
        main(
                () -> {
                    try {
                        if (wizards.get(id) == expected) input(player, input.trim());
                    } finally {
                        inputPending.remove(id);
                    }
                });
    }

    private void input(Player p, String input) {
        Wizard w = wizards.get(p.getUniqueId());
        if (w == null || !p.isOnline()) return;
        if (!access(p)) {
            wizards.remove(p.getUniqueId());
            return;
        }
        if (input.equalsIgnoreCase("cancel")) {
            wizards.remove(p.getUniqueId());
            closeSubmissionPreview(p);
            sendMedia(p, "Media submission cancelled.");
            return;
        }
        if (w.inferred() != null) {
            sendMedia(p, "Confirm or edit your submission in the menu. /media cancel to cancel.");
            return;
        }
        if (w.title() == null) {
            if (input.isBlank()
                    || input.length() > 100
                    || input.codePoints().anyMatch(Character::isISOControl)) {
                sendMedia(p, "Use a title from 1 to 100 characters.");
                return;
            }
            wizards.put(p.getUniqueId(), new Wizard(input, null, null, w.expires()));
            sendMedia(p, "Enter the HTTPS content link in chat. /media cancel to cancel.");
            return;
        }
        if (w.link() == null) {
            try {
                URI u = validate(input);
                String key =
                        platforms.values().stream()
                                .filter(
                                        t ->
                                                t.hosts()
                                                        .contains(
                                                                u.getHost()
                                                                        .toLowerCase(Locale.ROOT)))
                                .map(Platform::key)
                                .findFirst()
                                .orElse(null);
                // Shorts use the short-form reward category; canonical video IDs still
                // deduplicate /shorts, /watch and youtu.be URLs for the same upload.
                if (platforms.containsKey("tiktok")
                        && Set.of("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
                            .contains(u.getHost().toLowerCase(Locale.ROOT))
                        && u.getPath().matches("/shorts/[A-Za-z0-9_-]{11}/?")) key = "tiktok";
                if (key != null) {
                    preview(p, w.title(), u.toASCIIString(), key);
                    return;
                }
                wizards.put(
                        p.getUniqueId(),
                        new Wizard(w.title(), u.toASCIIString(), null, w.expires()));
                sendMedia(p, 
                        "Enter platform: "
                                + String.join(
                                        ", ",
                                        platforms.values().stream()
                                                .map(t -> t.key() + " (" + t.name() + ")")
                                                .toList())
                                + ". /media cancel to cancel.");
            } catch (Exception e) {
                sendMedia(p, 
                        "Enter a valid public HTTPS content link (no credentials or custom"
                                + " ports).");
            }
            return;
        }
        String key = input.toLowerCase(Locale.ROOT);
        if (!platforms.containsKey(key)) {
            sendMedia(p, 
                    "Choose: "
                            + String.join(
                                    ", ",
                                    platforms.values().stream()
                                            .map(t -> t.key() + " (" + t.name() + ")")
                                            .toList())
                            + ". /media cancel to cancel.");
            return;
        }
        preview(p, w.title(), w.link(), key);
    }

    private URI validate(String link) throws URISyntaxException {
        return MediaLinks.validate(link);
    }

    private String canonical(String link) {
        return MediaLinks.canonical(link);
    }

    private void submit(Player p, String title, String link, Platform platform) {
        InventoryHolder source = p.getOpenInventory().getTopInventory().getHolder();
        wizards.remove(p.getUniqueId());
        result(
                p,
                store.create(
                        p.getUniqueId(),
                        p.getName(),
                        title,
                        platform.key(),
                        link,
                        canonical(link),
                        platform.commands(),
                        platform.rewards(),
                        Math.max(1, Math.min(100, config.getInt("max-pending-per-player", 5)))),
                r -> {
                    sendMedia(p, "Media submitted for review.");
                    if (p.getOpenInventory().getTopInventory().getHolder() == source)
                        open(p, 0, false);
                    if (discord != null) discord.flush();
                });
    }

    void decide(String id, String status, String actor, String owner, Consumer<Boolean> callback) {
        decide(id, status, actor, owner, "", callback);
    }

    static boolean validRejectionReason(String reason) {
        return reason != null && !reason.isBlank() && reason.length() <= 500
                && reason.codePoints().noneMatch(Character::isISOControl);
    }

    void decide(String id, String status, String actor, String owner, String reason, Consumer<Boolean> callback) {
        if (!enabled() || !ready) {
            callback.accept(false);
            return;
        }
        store.decide(id, status, actor, owner, reason)
                .whenComplete(
                        (ok, e) ->
                                main(
                                        () -> {
                                            if (e != null) {

                                                plugin.getLogger()
                                                        .warning(
                                                                "Media decision failed: "
                                                                        + e.getMessage());
                                                callback.accept(false);
                                                return;
                                            }
                                            callback.accept(ok);
                                            if (ok) refreshSubmission(id, true);
                                        }));
    }

    private <T> void complete(
            CompletableFuture<T> future, java.util.function.BiConsumer<T, Throwable> handler) {
        future.whenComplete((value, error) -> main(() -> handler.accept(value, error)));
    }

    private void refreshDiscord(String id) {
        refreshSubmission(id, false);
    }

    private void refreshSubmission(String id, boolean notify) {
        complete(
                store.get(id),
                (row, error) -> {
                    if (error != null || row == null) return;
                    if (discord != null) discord.update(row);
                    Player owner = Bukkit.getPlayer(UUID.fromString(row.owner()));
                    if (notify
                            && owner != null
                            && Set.of("APPROVED", "DENIED").contains(row.status()))
                        sendMedia(owner, 
                                "Media submission '"
                                        + row.title()
                                        + "': "
                                        + row.status()
                                        + (row.status().equals("APPROVED")
                                                ? ". Use /media to claim your rewards."
                                                : ". Reason: " + (row.rejectionReason().isBlank() ? "Not provided" : row.rejectionReason())));
                    for (Player viewer : Bukkit.getOnlinePlayers()) {
                        if (viewer.getOpenInventory().getTopInventory().getHolder()
                                        instanceof Menu menu
                                && menu.entries.containsValue(id)
                                && (menu.kind.equals("mine") || menu.kind.equals("all")))
                            open(viewer, menu.page, menu.kind.equals("all"));
                    }
                });
    }

    private void claim(Player player, String id) {
        if (delivering.add(id)) deliver(player, id);
    }

    private void deliver(Player player, String id) {
        if (!player.isOnline() || !access(player)) {
            delivering.remove(id);
            return;
        }
        complete(
                store.next(id, player.getUniqueId().toString()),
                (delivery, error) -> {
                    if (error != null) {
                        delivering.remove(id);
                        sendMedia(player, 
                                "Reward delivery unavailable. Contact staff if this continues.");
                        return;
                    }
                    if (delivery == null) {
                        delivering.remove(id);
                        sendMedia(player, 
                                "Rewards claimed, or this submission is no longer claimable.");
                        if (player.getOpenInventory().getTopInventory().getHolder()
                                        instanceof Menu menu
                                && menu.kind.equals("mine")) open(player, menu.page, false);
                        refreshDiscord(id);
                        return;
                    }
                    if (!player.isOnline() || !access(player)) {
                        complete(
                                store.defer(delivery),
                                (ignored, deferError) -> {
                                    delivering.remove(id);
                                    if (deferError != null)
                                        plugin.getLogger()
                                                .warning("Could not defer Media reward " + id);
                                    else if (player.isOnline() && access(player)) claim(player, id);
                                });
                        return;
                    }
                    rewardQueue.addLast(new QueuedReward(player, delivery));
                });
    }

    private void drainRewards() {
        // One preparation at a time prevents database stalls from releasing a command burst.
        if (!dispatchQueue.isEmpty()) {
            QueuedReward queued = dispatchQueue.removeFirst();
            dispatchPreparing = false;
            if (!queued.player().isOnline() || !access(queued.player())) {
                complete(
                        store.defer(queued.delivery()),
                        (v, error) -> {
                            delivering.remove(queued.delivery().row().id());
                        });
            } else dispatch(queued.player(), queued.delivery());
        }
        if (dispatchPreparing || rewardQueue.isEmpty()) return;
        QueuedReward queued = rewardQueue.removeFirst();
        if (!queued.player().isOnline() || !access(queued.player())) {
            complete(
                    store.defer(queued.delivery()),
                    (v, error) -> {
                        delivering.remove(queued.delivery().row().id());
                    });
            return;
        }
        dispatchPreparing = true;
        preparingReward = queued;
        complete(
                store.dispatchIntent(queued.delivery()),
                (ok, error) -> {
                    if (error != null || !ok) {
                        dispatchPreparing = false;
                        preparingReward = null;
                        complete(
                                store.defer(queued.delivery()),
                                (v, deferError) -> {
                                    delivering.remove(queued.delivery().row().id());
                                    if (deferError != null)
                                        plugin.getLogger()
                                                .severe(
                                                        "Could not release Media reservation "
                                                                + queued.delivery().row().id()
                                                                + "; repair storage and restart.");
                                });
                        plugin.getLogger().warning("Could not prepare Media reward dispatch");
                    } else {
                        preparingReward = null;
                        dispatchQueue.addLast(queued);
                    }
                });
    }

    private void dispatch(Player player, MediaStore.Delivery delivery) {
        String id = delivery.row().id();
        // Intent is durable before dispatch. A command may partially succeed even when it fails.
        boolean success = false;
        try {
            if (player.getName().matches("[A-Za-z0-9_]{1,16}")) {
                String command = delivery.command().replace("%player%", player.getName());
                if (command.startsWith("/")) command = command.substring(1);
                success = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
            }
        } catch (Exception error) {
            plugin.getLogger()
                    .warning("Media reward command failed for " + id + ": " + error.getMessage());
        }
        boolean delivered = success;
        complete(
                store.finish(delivery, delivered),
                (ignored, error) -> {
                    if (error != null || !delivered) {
                        if (error != null)
                            store.quarantine(id)
                                    .exceptionally(
                                            failure -> {
                                                plugin.getLogger()
                                                        .severe(
                                                                "Could not quarantine Media reward "
                                                                        + id
                                                                        + ": "
                                                                        + failure.getMessage());
                                                return null;
                                            });
                        delivering.remove(id);
                        sendMedia(player, 
                                "Reward delivery requires staff review. Submission ID: " + id);
                        plugin.getLogger().warning("Media reward requires review: " + id);
                        refreshDiscord(id);
                    } else deliver(player, id);
                });
    }

    private void resume(Player p) {
        if (ready && enabled())
            store.resume(p.getUniqueId().toString())
                    .thenAccept(
                            rows ->
                                    main(
                                            () -> {
                                                for (var r : rows)
                                                    if (p.isOnline()) claim(p, r.id());
                                            }));
    }

    @EventHandler
    public void join(PlayerJoinEvent e) {
        resume(e.getPlayer());
    }

    @EventHandler
    public void quit(PlayerQuitEvent e) {
        rejections.remove(e.getPlayer().getUniqueId());
        wizards.remove(e.getPlayer().getUniqueId());
        inputPending.remove(e.getPlayer().getUniqueId());
    }

    public void close() {
        closed = true;
        if (tick != null) tick.cancel();
        if (rewardTick != null) rewardTick.cancel();
        if (preparingReward != null) store.defer(preparingReward.delivery());
        preparingReward = null;
        for (QueuedReward queued : rewardQueue) store.defer(queued.delivery());
        rewardQueue.clear();
        for (QueuedReward queued : dispatchQueue) store.defer(queued.delivery());
        dispatchQueue.clear();
        if (discord != null) discord.close();
        wizards.clear();
        rejections.clear();
        for (Player p : Bukkit.getOnlinePlayers())
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu)
                p.closeInventory();
        HandlerList.unregisterAll(this);
        store.close();
    }
}
