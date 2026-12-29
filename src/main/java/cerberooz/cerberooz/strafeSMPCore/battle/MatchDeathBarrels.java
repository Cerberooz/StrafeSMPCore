package cerberooz.cerberooz.strafeSMPCore.battle;

import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Match death drops live in ordinary world containers until the arena is reset. Main thread only. */
final class MatchDeathBarrels {
    private static final int SLOTS = 27;
    private static final int MAX_BARRELS = 64;
    private static final int SEARCH_HEIGHT = 64;
    private final JavaPlugin plugin;
    private final NamespacedKey marker;

    MatchDeathBarrels(JavaPlugin plugin) {
        this.plugin = plugin;
        marker = new NamespacedKey(plugin, "match_death_barrel");
    }

    boolean isDeathBarrel(BlockState state) {
        return state instanceof Barrel barrel
            && barrel.getPersistentDataContainer().has(marker, PersistentDataType.STRING);
    }

    void store(UUID matchId, PlayerDeathEvent event) {
        store(matchId, event, () -> true);
    }

    void store(UUID matchId, PlayerDeathEvent event, BooleanSupplier arenaStillInUse) {
        if (event.isCancelled() || event.getKeepInventory()) return;
        // Never copy a player's inventory: use only the final drops after death-item filters.
        // Paper requires plugins retaining individual items to remove those items from drops too.
        List<ItemStack> kept = event.getItemsToKeep().stream()
            .filter(item -> item != null && !item.isEmpty()).map(ItemStack::clone).toList();
        List<ItemStack> drops = event.getDrops();
        for (var iterator = drops.listIterator(); iterator.hasNext();) {
            ItemStack original = iterator.next();
            if (original == null || original.isEmpty()) { iterator.remove(); continue; }
            ItemStack drop = original.clone();
            for (ItemStack retained : kept) {
                if (retained.getAmount() <= 0 || !drop.isSimilar(retained)) continue;
                int amount = Math.min(drop.getAmount(), retained.getAmount());
                drop.setAmount(drop.getAmount() - amount);
                retained.setAmount(retained.getAmount() - amount);
                if (drop.getAmount() <= 0) break;
            }
            if (drop.getAmount() <= 0) iterator.remove();
            else iterator.set(drop);
        }
        if (drops.isEmpty()) return;
        long slots = 0;
        for (ItemStack drop : drops) {
            int maximum = Math.max(1, Math.min(64, drop.getMaxStackSize()));
            slots += ((long) drop.getAmount() + maximum - 1) / maximum;
        }
        if (slots > (long) MAX_BARRELS * SLOTS) {
            warn(matchId, "too many drops; leaving ordinary death drops"); return;
        }
        int count = (int) ((slots + SLOTS - 1) / SLOTS);
        List<BlockState> originals = findColumn(event.getEntity().getLocation(), count);
        if (originals.isEmpty()) {
            warn(matchId, "no safe barrel column; leaving ordinary death drops"); return;
        }
        // Use one normalized stack plan for both capacity and packing. Oversized/custom stacks
        // cannot make the overflow writer disagree with the number of reserved barrel slots.
        List<ItemStack> stacks = new ArrayList<>((int)slots);
        for (ItemStack drop : drops) {
            int maximum = Math.max(1, Math.min(64, drop.getMaxStackSize()));
            for (int remaining = drop.getAmount(); remaining > 0;) {
                ItemStack stack = drop.clone();
                stack.setAmount(Math.min(remaining, maximum));
                stacks.add(stack); remaining -= stack.getAmount();
            }
        }
        drops.clear(); drops.addAll(stacks);
        int completed = 0;
        String stage = "placement";
        try {
            // Create the complete empty column before putting loot in any block. Updating
            // neighbouring blocks during overflow placement must never touch a filled barrel.
            for (int index = originals.size() - 1; index >= 0; index--)
                originals.get(index).getBlock().setType(Material.BARREL, false);
            for (BlockState original : originals) {
                Block block = original.getBlock();
                stage = "snapshot";
                if (!(block.getState() instanceof Barrel barrel)) throw new IllegalStateException("created block has no barrel state");
                int stored = Math.min(SLOTS, drops.size());
                ItemStack[] contents = new ItemStack[SLOTS];
                for (int slot = 0; slot < stored; slot++) contents[slot] = drops.get(slot).clone();
                barrel.customName(Component.text(event.getEntity().getName() + "'s Loot"));
                barrel.getPersistentDataContainer().set(marker, PersistentDataType.STRING, matchId.toString());
                stage = "commit";
                if (!barrel.update(true, false)) throw new IllegalStateException("barrel update failed");
                // Fill the actual world inventory after the metadata update. A successful
                // BlockState.update alone does not prove its snapshot inventory reached the world.
                stage = "fill";
                if (!(block.getState(false) instanceof Barrel live)) throw new IllegalStateException("barrel disappeared during commit");
                Inventory inventory = live.getInventory();
                if (inventory.getSize() != SLOTS) throw new IllegalStateException("unexpected barrel size: " + inventory.getSize());
                inventory.setContents(contents);
                stage = "verify";
                if (!(block.getState(false) instanceof Barrel verified)
                    || !matchId.toString().equals(verified.getPersistentDataContainer().get(marker, PersistentDataType.STRING))
                    || !sameContents(contents, verified.getInventory().getContents()))
                    throw new IllegalStateException("barrel contents did not remain in the world");
                // Consume drops only after verifying the actual block and its contents.
                stage = "remove-drops";
                drops.subList(0, stored).clear();
                completed++;
            }
        } catch (RuntimeException error) {
            // Earlier committed barrels keep their loot. Undo only attempted, uncommitted blocks;
            // their items remain in the death event, so a failed overflow never deletes loot.
            restoreEmpty(originals, completed);
            plugin.getLogger().log(java.util.logging.Level.WARNING,
                "Match death barrels: match=" + matchId + ", barrel=" + (completed + 1) + "/" + count + ", stage=" + stage
                    + "; remaining loot kept as ordinary drops", error);
        }
        if (completed > 0) {
            if (count > 1) plugin.getLogger().info("Match death barrels: match=" + matchId
                + ", verified=" + completed + "/" + count + ", stored-stacks=" + (stacks.size() - drops.size())
                + ", ground-stacks=" + drops.size());
            auditOverflow(matchId, originals.subList(0, completed), drops, arenaStillInUse);
        }
    }

    private static boolean sameContents(ItemStack[] expected, ItemStack[] actual) {
        if (expected.length != actual.length) return false;
        for (int index = 0; index < expected.length; index++) {
            ItemStack wanted = expected[index], found = actual[index];
            if (wanted == null || wanted.isEmpty()) {
                if (found != null && !found.isEmpty()) return false;
            } else if (found == null || !wanted.equals(found)) return false;
        }
        return true;
    }

    /** Brief diagnostics only: never respawn a removed barrel and risk duplicating its drops. */
    private void auditOverflow(UUID matchId, List<BlockState> committed, List<ItemStack> drops,
                               BooleanSupplier arenaStillInUse) {
        List<Block> blocks = committed.stream().map(BlockState::getBlock).toList();
        int remainingAtPlacement = drops.size();
        boolean[] reported = {false};
        for (long delay : new long[]{1L, 5L, 20L}) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (reported[0] || !plugin.isEnabled() || !arenaStillInUse.getAsBoolean()) return;
                List<String> changed = new ArrayList<>();
                try {
                    for (int index = 0; index < blocks.size(); index++) {
                        Block block = blocks.get(index);
                        // The check must never load a chunk just for diagnostics.
                        if (!block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)) continue;
                        BlockState current = block.getState(false); // Read marker without cloning the inventory/NBT.
                        if (!(current instanceof Barrel barrel)) changed.add((index + 1) + ":" + block.getType());
                        else if (!matchId.toString().equals(barrel.getPersistentDataContainer().get(marker, PersistentDataType.STRING)))
                            changed.add((index + 1) + ":marker-changed");
                    }
                    int added = drops.size() - remainingAtPlacement;
                    if (!changed.isEmpty() || added > 0) {
                        reported[0] = true;
                        warn(matchId, "overflow audit after " + delay + " ticks: committed=" + blocks.size()
                            + ", changed-barrels=" + changed + ", added-drop-stacks=" + Math.max(0, added)
                            + "; placement completed before this change (possible mining, other plugin or world update)");
                    }
                } catch (RuntimeException error) {
                    reported[0] = true;
                    plugin.getLogger().log(java.util.logging.Level.WARNING,
                        "Match death barrels: match=" + matchId + ", overflow audit failed", error);
                }
            }, delay);
        }
    }

    private List<BlockState> findColumn(Location death, int count) {
        World world = death.getWorld();
        if (world == null || count <= 0 || count > world.getMaxHeight() - world.getMinHeight()
            || !world.isChunkLoaded(death.getBlockX() >> 4, death.getBlockZ() >> 4)) return List.of();
        int start = Math.max(world.getMinHeight(), Math.min(death.getBlockY(), world.getMaxHeight() - count));
        int end = Math.min(world.getMaxHeight() - count, start + SEARCH_HEIGHT);
        for (int y = start; y <= end; y++) {
            List<BlockState> column = new ArrayList<>(count);
            for (int offset = 0; offset < count; offset++) {
                Block block = world.getBlockAt(death.getBlockX(), y + offset, death.getBlockZ());
                BlockState state = block.getState();
                // Never erase an existing container, another death barrel or an unbreakable block.
                if (state instanceof InventoryHolder || state instanceof TileState || block.getType().getHardness() < 0) break;
                column.add(state);
            }
            if (column.size() == count) return column;
        }
        return List.of();
    }

    private void restoreEmpty(List<BlockState> originals, int first) {
        for (int i = originals.size() - 1; i >= first; i--) {
            try {
                // A live inventory write can fail after filling some slots. Empty that
                // uncommitted barrel before replacing it, or Minecraft can drop those
                // contents in addition to the same loot still owned by the death event.
                if (originals.get(i).getBlock().getState(false) instanceof Barrel barrel)
                    barrel.getInventory().clear();
                if (!originals.get(i).update(true, false)) plugin.getLogger().warning("Could not restore an empty death barrel block.");
            } catch (RuntimeException error) { plugin.getLogger().warning("Could not restore an empty death barrel block: " + error.getClass().getSimpleName()); }
        }
    }

    private void warn(UUID matchId, String reason) {
        plugin.getLogger().warning("Match death barrels: match=" + matchId + ", " + reason);
    }
}
