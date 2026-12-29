package cerberooz.cerberooz.strafeSMPCore.claimables;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.*;
import java.util.function.Function;

/** Conservative, fully split capacity validation before invoking PlayerKits2's direct grant API. */
final class KitClaims {
    static final String SPACE = "Please clear your inventory before claiming";
    private static final Set<String> SAFE_ACTIONS =
            Set.of(
                    "message",
                    "playsound",
                    "playsound_resource_pack",
                    "actionbar",
                    "title",
                    "firework");

    record Mint(Claimables.Issue issue, List<ItemStack> items) {}

    record Plan(
            Object manager, Object options, Class<?> instructions, String name, List<Mint> mints) {}

    private KitClaims() {}

    static Plan prepare(Player player, String name, Function<String, Mint> mintFactory)
            throws Exception {
        var plugin = Bukkit.getPluginManager().getPlugin("PlayerKits2");
        if (plugin == null || !plugin.isEnabled())
            throw new IllegalArgumentException("Kits unavailable.");
        Object manager = call(plugin, "getKitsManager");
        Object kit =
                manager.getClass().getMethod("getKitByName", String.class).invoke(manager, name);
        if (kit == null) throw new IllegalArgumentException("Kit unavailable.");
        List<?> entries = (List<?>) call(kit, "getItems");
        if (entries == null || entries.size() > 128)
            throw new IllegalArgumentException("Kit is too large.");
        List<?> actions = (List<?>) call(kit, "getClaimActions");
        if (actions == null) actions = List.of();
        if (actions.size() > 64) throw new IllegalArgumentException("Kit has too many actions.");
        ClassLoader loader = plugin.getClass().getClassLoader();
        var mints = new ArrayList<Mint>();
        // PlayerKits2 executes before-item actions first, then after-item actions.
        for (boolean before : new boolean[] {true, false})
            for (Object action : actions) {
                if ((boolean) call(action, "isExecuteBeforeItems") != before) continue;
                String text = (String) call(action, "getAction");
                if (text == null) throw new IllegalArgumentException("Invalid kit action.");
                if (text.equals("close_inventory")) continue;
                int colon = text.indexOf(':');
                if (colon < 1) throw new IllegalArgumentException("Unsupported kit action.");
                String type = text.substring(0, colon).trim();
                if (type.equals("console_command")) {
                    String command = text.substring(colon + 1).trim();
                    Class<?> utils = Class.forName("pk.ajneb97.utils.OtherUtils", true, loader);
                    command =
                            (String)
                                    utils.getMethod(
                                                    "replaceGlobalVariables",
                                                    String.class,
                                                    Player.class,
                                                    plugin.getClass())
                                            .invoke(null, command, player, plugin);
                    mints.add(mintFactory.apply(command));
                } else if (!SAFE_ACTIONS.contains(type)) {
                    throw new IllegalArgumentException("Kit contains unsupported command rewards.");
                }
            }
        Object generator = call(plugin, "getKitItemManager");
        List<ItemStack> outputs = new ArrayList<>();
        for (Object entry : entries) {
            ItemStack item =
                    (ItemStack)
                            generator
                                    .getClass()
                                    .getMethod(
                                            "createItemFromKitItem",
                                            entry.getClass(),
                                            Player.class,
                                            kit.getClass())
                                    .invoke(generator, entry, player, kit);
            if (item == null || item.isEmpty() || item.getAmount() <= 0)
                throw new IllegalArgumentException("Invalid kit item.");
            outputs.add(item);
        }
        int extra = mints.stream().mapToInt(mint -> mint.items().size()).sum();
        if (!hasSpace(player, kit, outputs, extra)) throw new IllegalArgumentException(SPACE);
        Class<?> instructions =
                Class.forName("pk.ajneb97.model.internal.GiveKitInstructions", true, loader);
        Object options =
                instructions
                        .getConstructor(boolean.class, boolean.class, boolean.class, boolean.class)
                        .newInstance(true, false, true, true);
        return new Plan(manager, options, instructions, name, List.copyOf(mints));
    }

    static void give(Player player, Plan plan) throws Exception {
        Object result =
                plan.manager()
                        .getClass()
                        .getMethod("giveKit", Player.class, String.class, plan.instructions())
                        .invoke(plan.manager(), player, plan.name(), plan.options());
        if (result == null
                || (boolean) call(result, "isError")
                || (boolean) call(result, "isProceedToBuy"))
            throw new IllegalStateException("PlayerKits2 did not confirm delivery");
    }

    /** Reserve empty slots rather than depending on merges that dynamic placeholders may change. */
    static boolean hasSpace(Player player, Object kit, List<ItemStack> outputs, int deferred)
            throws Exception {
        boolean clear = (boolean) call(kit, "isClearInventory"),
                auto = (boolean) call(kit, "isAutoArmor");
        List<?> entries = (List<?>) call(kit, "getItems");
        if (entries.size() != outputs.size() || deferred < 0) return false;
        int free = clear ? 36 : 0;
        if (!clear)
            for (ItemStack item : player.getInventory().getStorageContents())
                if (empty(item)) free++;
        boolean helmet = entries.stream().anyMatch(item -> itemType(item).contains("_HELMET"));
        boolean chest = entries.stream().anyMatch(item -> itemType(item).contains("_CHESTPLATE"));
        Set<String> equipped = new HashSet<>();
        int required = deferred, legacy = 0;
        for (int index = 0; index < entries.size(); index++) {
            Object entry = entries.get(index);
            ItemStack output = outputs.get(index);
            String id = itemType(entry), slot = "";
            if (auto) {
                if (id.contains("_HELMET")
                        || !helmet && (id.contains("PLAYER_HEAD") || id.contains("SKULL_ITEM")))
                    slot = "helmet";
                else if (id.contains("_CHESTPLATE") || !chest && id.contains("ELYTRA"))
                    slot = "chestplate";
                else if (id.contains("_LEGGINGS")) slot = "leggings";
                else if (id.contains("_BOOTS")) slot = "boots";
            }
            ItemStack current =
                    clear
                            ? null
                            : switch (slot) {
                                case "helmet" -> player.getInventory().getHelmet();
                                case "chestplate" -> player.getInventory().getChestplate();
                                case "leggings" -> player.getInventory().getLeggings();
                                case "boots" -> player.getInventory().getBoots();
                                default -> null;
                            };
            if (!slot.isEmpty() && empty(current) && equipped.add(slot)) {
                if (output.getAmount() != 1) return false;
                continue;
            }
            if ((boolean) call(entry, "isOffhand")
                    && (clear || empty(player.getInventory().getItemInOffHand()))
                    && equipped.add("offhand")) {
                if (output.getAmount() > output.getMaxStackSize()) return false;
                continue;
            }
            int maximum =
                    Math.min(
                            output.getMaxStackSize(),
                            Math.max(1, player.getInventory().getMaxStackSize()));
            required = Math.addExact(required, slotsFor(output.getAmount(), maximum));
            legacy++;
            if (required > free) return false;
        }
        List<?> actions = (List<?>) call(kit, "getClaimActions");
        if (actions != null)
            for (Object action : actions) if ((boolean) call(action, "isCountAsItem")) legacy++;
        return required <= free && (clear || legacy <= free);
    }

    static int slotsFor(int amount, int maximum) {
        if (amount <= 0 || maximum <= 0)
            throw new IllegalArgumentException("Invalid kit stack size.");
        return Math.toIntExact((amount + (long) maximum - 1) / maximum);
    }

    private static boolean empty(ItemStack item) {
        return item == null || item.isEmpty();
    }

    private static String itemType(Object item) {
        try {
            ItemStack original = (ItemStack) call(item, "getOriginalItem");
            return original == null ? (String) call(item, "getId") : original.getType().name();
        } catch (Exception error) {
            throw new IllegalStateException("Unsupported PlayerKits2 item format", error);
        }
    }

    private static Object call(Object target, String method) throws Exception {
        return target.getClass().getMethod(method).invoke(target);
    }
}
