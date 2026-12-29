package net.strafemc.probe;

import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.node.types.InheritanceNode;

import org.bukkit.*;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/** Localhost-only integration probe; never install this helper on a public server. */
public final class ClaimablesProbe extends JavaPlugin {
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
    private Object claims, economy;
    private Class<?> economyType;
    private Plugin core;
    private Player player;
    private ItemStack original;
    private double before;
    private long expiry;
    private int checks, ticks;
    private long stepReadyNanos;
    private BooleanSupplier waiting;
    private NamespacedKey payload;

    private Object call(Object target, String method) {
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
        getLogger().info("PASS " + label);
    }

    private boolean busy() {
        try {
            return (boolean)
                    claims.getClass()
                            .getMethod("busy", UUID.class)
                            .invoke(claims, player.getUniqueId());
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private void waitFor(BooleanSupplier condition) {
        waiting = condition;
        ticks = 0;
    }

    private void future(CompletableFuture<?> future) {
        waitFor(
                () -> {
                    if (!future.isDone()) return false;
                    future.join();
                    return true;
                });
    }

    private void issue(String arguments) {
        player.getInventory().clear();
        player.getInventory().setHeldItemSlot(0);
        Bukkit.dispatchCommand(
                Bukkit.getConsoleSender(), "strafe " + arguments + " " + player.getName());
        check(!player.getInventory().getItemInMainHand().isEmpty(), "command issues " + arguments);
        original = player.getInventory().getItemInMainHand().clone();
    }

    private void click() {
        Bukkit.getPluginManager()
                .callEvent(
                        new PlayerInteractEvent(
                                player,
                                Action.RIGHT_CLICK_AIR,
                                player.getInventory().getItemInMainHand(),
                                null,
                                BlockFace.SELF,
                                EquipmentSlot.HAND));
    }

    private double balance() {
        try {
            return (double)
                    economyType
                            .getMethod("getBalance", OfflinePlayer.class)
                            .invoke(economy, player);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private long expiry() {
        return LuckPermsProvider.get()
                .getUserManager()
                .getUser(player.getUniqueId())
                .data()
                .toCollection()
                .stream()
                .filter(
                        node ->
                                node instanceof InheritanceNode group
                                        && group.getGroupName().equals("strafe")
                                        && node.hasExpiry())
                .mapToLong(node -> node.getExpiry().getEpochSecond())
                .max()
                .orElse(0);
    }

    @Override
    public void onEnable() {
        // This is intentionally destructive to the disposable test player's inventory only.
        if (!"127.0.0.1".equals(Bukkit.getIp())) {
            getLogger().severe("Refusing non-localhost server");
            return;
        }
        core = Bukkit.getPluginManager().getPlugin("StrafeSMPCore");
        claims = call(core, "getClaimables");
        payload = new NamespacedKey(core, "claimable");
        steps.add(() -> waitFor(() -> Bukkit.getPlayerExact("ClaimTester") != null));
        steps.add(
                () -> {
                    player = Bukkit.getPlayerExact("ClaimTester");
                    player.setGameMode(GameMode.SURVIVAL);
                    player.setInvulnerable(true);
                    player.addAttachment(this, "strafesmpcore.claimables.redeem", true);
                    try {
                        Plugin vault = Bukkit.getPluginManager().getPlugin("Vault");
                        economyType =
                                Class.forName(
                                        "net.milkbowl.vault.economy.Economy",
                                        true,
                                        vault.getClass().getClassLoader());
                        var service = Bukkit.getServicesManager().getRegistration(economyType);
                        economy = service.getProvider();
                        setupKit();
                    } catch (Exception error) {
                        throw new IllegalStateException(error);
                    }
                    future(LuckPermsProvider.get().getGroupManager().createAndLoadGroup("strafe"));
                });
        steps.add(
                () -> {
                    var api = LuckPermsProvider.get();
                    future(
                            api.getUserManager()
                                    .modifyUser(
                                            player.getUniqueId(),
                                            user ->
                                                    user.data()
                                                            .clear(
                                                                    node ->
                                                                            node
                                                                                            instanceof
                                                                                            InheritanceNode
                                                                                                    n
                                                                                    && n.getGroupName()
                                                                                            .equals(
                                                                                                    "strafe"))));
                });
        steps.add(
                () -> {
                    issue("cashnote 1k");
                    before = balance();
                    check(original.getType() == Material.PAPER, "cash uses paper");
                    click();
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            Math.abs(balance() - before - 1000) < 0.001,
                            "repeated click deposits exactly once through Vault");
                    check(
                            player.getInventory().getItemInMainHand().isEmpty(),
                            "cash note consumed");
                    player.getInventory().setItemInMainHand(original.clone());
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            Math.abs(balance() - before - 1000) < 0.001,
                            "cloned spent serial cannot pay again");
                    check(
                            player.getInventory().getItemInMainHand().isEmpty(),
                            "spent copy expires");
                    issue("cashnote 1k");
                    ItemStack forged = original.clone();
                    var meta = forged.getItemMeta();
                    String value =
                            meta.getPersistentDataContainer()
                                    .get(payload, PersistentDataType.STRING);
                    meta.getPersistentDataContainer()
                            .set(
                                    payload,
                                    PersistentDataType.STRING,
                                    value.replace("|100000", "|900000"));
                    forged.setItemMeta(meta);
                    player.getInventory().setItemInMainHand(forged);
                    click();
                    check(!busy(), "forged amount rejected immediately");
                    check(
                            Math.abs(balance() - before - 1000) < 0.001,
                            "forged amount grants no money");
                });
        steps.add(
                () -> {
                    issue("kitvoucher strafe");
                    check(original.getType() == Material.RED_BUNDLE, "kit uses red bundle");
                    for (int slot = 1; slot < 36; slot++)
                        player.getInventory()
                                .setItem(slot, new ItemStack(Material.COBBLESTONE, 64));
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().getItemInMainHand().isSimilar(original),
                            "full inventory preserves voucher");
                    check(
                            !player.getInventory().contains(Material.DIAMOND),
                            "full inventory receives no partial kit");
                    player.getInventory().clear();
                    player.getInventory().setItemInMainHand(original.clone());
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().contains(Material.DIAMOND, 2)
                                    && player.getInventory().contains(Material.EMERALD, 3),
                            "real PlayerKits2 grants kit without permission");
                    check(
                            !player.getInventory().contains(Material.RED_BUNDLE),
                            "kit voucher consumed");
                    issue("ranktrials strafe 7d");
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    expiry = expiry();
                    check(
                            Math.abs(expiry - System.currentTimeMillis() / 1000 - 604800) < 15,
                            "LuckPerms receives seven-day trial");
                    issue("ranktrials strafe 2d");
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            Math.abs(expiry() - expiry - 172800) < 15,
                            "second trial adds two days to existing expiry");
                    future(
                            LuckPermsProvider.get()
                                    .getUserManager()
                                    .modifyUser(
                                            player.getUniqueId(),
                                            user -> {
                                                user.data()
                                                        .clear(
                                                                node ->
                                                                        node
                                                                                        instanceof
                                                                                        InheritanceNode
                                                                                                n
                                                                                && n.getGroupName()
                                                                                        .equals(
                                                                                                "strafe"));
                                                user.data()
                                                        .add(
                                                                InheritanceNode.builder("strafe")
                                                                        .build());
                                            }));
                });
        steps.add(
                () -> {
                    issue("ranktrials strafe 7d");
                    for (int slot = 1; slot < 36; slot++)
                        player.getInventory()
                                .setItem(slot, new ItemStack(Material.COBBLESTONE, 64));
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    ItemStack fallback = player.getInventory().getItemInMainHand();
                    check(
                            fallback.getType() == Material.RED_BUNDLE,
                            "permanent rank receives fallback voucher in full inventory");
                    check(
                            fallback.getItemMeta()
                                    .getPersistentDataContainer()
                                    .get(payload, PersistentDataType.STRING)
                                    .contains("|KIT|strafe|0"),
                            "fallback voucher has correct signed kit identity");
                    check(expiry() == 0, "permanent rank never downgraded to temporary");
                    addKitTests();
                });
        Bukkit.getScheduler()
                .runTaskTimer(
                        this,
                        () -> {
                            try {
                                if (waiting != null) {
                                    if (++ticks > 900)
                                        throw new AssertionError(
                                                "Timed out waiting for integration step");
                                    if (!waiting.getAsBoolean()) return;
                                    waiting = null;
                                }
                                if (System.nanoTime() < stepReadyNanos) return;
                                if (!steps.isEmpty()) {
                                    steps.removeFirst().run();
                                    stepReadyNanos = System.nanoTime() + 600_000_000L;
                                }
                            } catch (Throwable failure) {
                                getLogger()
                                        .log(
                                                java.util.logging.Level.SEVERE,
                                                "CLAIMABLES LIVE FAILED",
                                                failure);
                                Bukkit.shutdown();
                            }
                        },
                        40,
                        2);
    }

    private void setupKit() throws Exception {
        configure(
                List.of(new ItemStack(Material.DIAMOND, 2), new ItemStack(Material.EMERALD, 3)),
                List.of(),
                false);
    }

    private long countTokens(String kind) {
        return Arrays.stream(player.getInventory().getContents())
                .filter(Objects::nonNull)
                .filter(
                        item -> {
                            String text =
                                    item.getPersistentDataContainer()
                                            .get(payload, PersistentDataType.STRING);
                            return text != null && text.contains("|" + kind + "|");
                        })
                .count();
    }

    private void configureUnchecked(List<ItemStack> items, List<String> actions, boolean clear) {
        try {
            configure(items, actions, clear);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private void addKitTests() {
        steps.add(
                () -> {
                    configureUnchecked(
                            List.of(new ItemStack(Material.DIAMOND, 128)), List.of(), false);
                    issue("kitvoucher strafe");
                    for (int slot = 1; slot < 36; slot++)
                        player.getInventory()
                                .setItem(slot, new ItemStack(Material.COBBLESTONE, 64));
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().getItemInMainHand().isSimilar(original),
                            "128-diamond output cannot consume one-slot voucher");
                    check(
                            !player.getInventory().contains(Material.DIAMOND),
                            "oversized output grants nothing");
                    configureUnchecked(
                            Collections.nCopies(40, new ItemStack(Material.DIAMOND_CHESTPLATE)),
                            List.of(),
                            true);
                    issue("kitvoucher strafe");
                    player.getInventory().setItem(1, new ItemStack(Material.EMERALD, 7));
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().getItemInMainHand().isSimilar(original),
                            "overfull clear-inventory kit retains voucher");
                    check(
                            player.getInventory().contains(Material.EMERALD, 7),
                            "failed clear-inventory preflight preserves existing items");
                    check(
                            !player.getInventory().contains(Material.DIAMOND_CHESTPLATE),
                            "overfull clear-inventory kit has no partial rewards");
                    configureUnchecked(
                            List.of(new ItemStack(Material.DIAMOND, 2)),
                            List.of(
                                    "BEFORE console_command: strafe cashnote 1k %player%",
                                    "console_command: strafe kitvoucher strafe %player%",
                                    "console_command: strafe ranktrials strafe 7d %player%"),
                            true);
                    issue("kitvoucher strafe");
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().contains(Material.DIAMOND, 2),
                            "nested action kit grants its normal contents");
                    check(
                            countTokens("CASH") == 1,
                            "pre-item cash-note action delivered after clear-inventory kit");
                    check(countTokens("KIT") == 1, "nested kit-voucher action delivered");
                    check(countTokens("RANK") == 1, "nested rank-trial action delivered");
                    ItemStack cash =
                            Arrays.stream(player.getInventory().getContents())
                                    .filter(Objects::nonNull)
                                    .filter(
                                            item -> {
                                                String data =
                                                        item.getPersistentDataContainer()
                                                                .get(
                                                                        payload,
                                                                        PersistentDataType.STRING);
                                                return data != null && data.contains("|CASH|");
                                            })
                                    .findFirst()
                                    .orElseThrow()
                                    .clone();
                    player.getInventory().clear();
                    player.getInventory().setItemInMainHand(cash);
                    before = balance();
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            Math.abs(balance() - before - 1000) < .001,
                            "deferred cash note is valid and redeemable");
                    configureUnchecked(
                            List.of(new ItemStack(Material.DIAMOND, 2)),
                            List.of("console_command: give %player% diamond 100"),
                            false);
                    issue("kitvoucher strafe");
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().getItemInMainHand().isSimilar(original),
                            "opaque item-command kit retains voucher");
                    check(
                            !player.getInventory().contains(Material.DIAMOND),
                            "opaque command rejected before any kit effects");
                    configureUnchecked(
                            List.of(new ItemStack(Material.DIAMOND, 2)),
                            List.of("console_command: strafe cashnote 1k NotOnline"),
                            false);
                    issue("kitvoucher strafe");
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().getItemInMainHand().isSimilar(original),
                            "mismatched nested recipient retains voucher");
                    check(
                            !player.getInventory().contains(Material.DIAMOND),
                            "mismatched recipient grants no partial kit");
                    configureUnchecked(
                            List.of(new ItemStack(Material.DIAMOND, 2)),
                            List.of("console_command: strafe cashnote 1k %player% 36"),
                            false);
                    issue("kitvoucher strafe");
                    click();
                    waitFor(() -> !busy());
                });
        steps.add(
                () -> {
                    check(
                            player.getInventory().getItemInMainHand().isSimilar(original),
                            "nested mint outputs are included in capacity accounting");
                    check(
                            !player.getInventory().contains(Material.DIAMOND),
                            "nested capacity failure grants nothing");
                    getLogger().info("CLAIMABLES LIVE RESULT: " + checks + " passed");
                    Bukkit.shutdown();
                });
    }

    @SuppressWarnings("unchecked")
    private void configure(List<ItemStack> outputs, List<String> actions, boolean clear)
            throws Exception {
        Plugin kits = Bukkit.getPluginManager().getPlugin("PlayerKits2");
        ClassLoader loader = kits.getClass().getClassLoader();
        Class<?> type = Class.forName("pk.ajneb97.model.Kit", true, loader),
                item = Class.forName("pk.ajneb97.model.item.KitItem", true, loader),
                actionType = Class.forName("pk.ajneb97.model.KitAction", true, loader);
        Object manager = call(kits, "getKitsManager");
        List<Object> list = (List<Object>) call(manager, "getKits");
        list.removeIf(kit -> "strafe".equals(call(kit, "getName")));
        Object kit = type.getConstructor(String.class).newInstance("strafe");
        var contents = new ArrayList<Object>();
        for (ItemStack stack : outputs)
            contents.add(item.getConstructor(ItemStack.class).newInstance(stack.clone()));
        var actionList = new ArrayList<Object>();
        for (String text : actions) {
            boolean before = text.startsWith("BEFORE ");
            if (before) text = text.substring(7);
            actionList.add(
                    actionType
                            .getConstructor(String.class, item, boolean.class, boolean.class)
                            .newInstance(text, null, before, text.startsWith("console_command")));
        }
        type.getMethod("setItems", ArrayList.class).invoke(kit, contents);
        type.getMethod("setClaimActions", ArrayList.class).invoke(kit, actionList);
        type.getMethod("setErrorActions", ArrayList.class).invoke(kit, new ArrayList<>());
        type.getMethod("setPermissionRequired", boolean.class).invoke(kit, true);
        type.getMethod("setClearInventory", boolean.class).invoke(kit, clear);
        list.add(kit);
    }
}
