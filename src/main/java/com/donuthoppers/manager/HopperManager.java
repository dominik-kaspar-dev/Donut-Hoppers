package com.donuthoppers.manager;

import com.donuthoppers.config.ConfigManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Hopper;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.FurnaceInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.CrafterInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

public final class HopperManager implements Listener {

    private final Plugin plugin;
    private final ConfigManager configManager;
    private final Set<Location> trackedHoppers = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<Chunk, Integer> chunkHopperCounts = new ConcurrentHashMap<>();
    private final Map<Chunk, Set<Location>> hoppersByChunk = new ConcurrentHashMap<>();
    private final Map<Class<?>, List<Integer>> slotCache = new ConcurrentHashMap<>();
    private final int[] emptyIntArray = new int[0];
    private int transferLimit;
    private BukkitTask task;

    public HopperManager(Plugin plugin, ConfigManager configManager) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.transferLimit = Math.max(1, (int) Math.round(configManager.getSpeedMultiplier()));
    }

    public void initialize() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        loadExistingHoppers();
        scheduleProcessingTask();
    }

    public void shutdown() {
        if (task != null) {
            task.cancel();
        }
        trackedHoppers.clear();
        chunkHopperCounts.clear();
        hoppersByChunk.clear();
        slotCache.clear();
    }

    public void addHopper(Block block) {
        if (block.getType() != Material.HOPPER) {
            return;
        }
        Location location = block.getLocation();
        if (trackedHoppers.add(location)) {
            Chunk chunk = block.getChunk();
            chunkHopperCounts.merge(chunk, 1, Integer::sum);
            hoppersByChunk.computeIfAbsent(chunk, k -> ConcurrentHashMap.newKeySet()).add(location);
        }
    }

    public void removeHopper(Block block) {
        if (block.getType() != Material.HOPPER) {
            return;
        }
        LocaChunk chunk = block.getChunk();
            chunkHopperCounts.computeIfPresent(chunk, (c, count) -> count > 1 ? count - 1 : null);
            Set<Location> hoppers = hoppersByChunk.get(chunk);
            if (hoppers != null) {
                hoppers.remove(location);
            }
        if (trackedHoppers.remove(location)) {
            chunkHopperCounts.computeIfPresent(block.getChunk(), (chunk, count) -> count > 1 ? count - 1 : null);
        }
    }

    public int getHopperCount(Chunk chunk) {
        return chunkHopperCounts.getOrDefault(chunk, 0);
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!event.isNewChunk()) {
            for (BlockState tile : event.getChunk().getTileEntities()) {
                if (tile instanceof Hopper) {
                    addHopper(tile.getBlock());
                }
            }
        }
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        Set<Location> hoppers = hoppersByChunk.remove(chunk);
        if (hoppers != null) {
            trackedHoppers.removeAll(hoppers);
        }
        chunkHopperCounts.remove(chunk);
    }

    @EventHandler(ignoreCancelled = true)
    public void onInventoryMoveItem(InventoryMoveItemEvent event) {
        InventoryHolder sourceHolder = event.getSource().getHolder();
        InventoryHolder destinationHolder = event.getDestination().getHolder();
        if (sourceHolder instanceof Hopper || destinationHolder instanceof Hopper) {
            event.setCancelled(true);
        }
    }

    private void loadExistingHoppers() {
        for (var world : plugin.getServer().getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                for (BlockState tile : chunk.getTileEntities()) {
                    if (tile instanceof Hopper) {
                        addHopper(tile.getBlock());
                    }
                }
            }
        }
    }

    private void scheduleProcessingTask() {
        task = new BukkitRunnable() {
            @Override
            public void run() {
                processHoppers();
            }
        }.runTaskTimer(plugin, configManager.getProcessIntervalTicks(), configManager.getProcessIntervalTicks());
    }

    private void processHoppers() {
        if (trackedHoppers.isEmpty()) {
            return;
        }

        for (Location location : trackedHoppers) {
            Chunk chunk = location.getChunk();
            if (chunk == null || !chunk.isLoaded()) {
                removeHopper(location.getBlock());
                continue;
            }

            Block block = location.getBlock();
            if (block.getType() != Material.HOPPER) {
                removeHopper(block);
                continue;
            }

            BlockState state = block.getState();
            if (!(state instanceof Hopper)) {
                removeHopper(block);
                continue;
            }

            Hopper hopper = (Hopper) state;
            if (!isHopperEnabled(hopper.getBlock())) {
                continue;
            }

            if (!processHopper(hopper)) {
                attemptPullFromAbove(hopper);
            }
        }
    }

    private boolean processHopper(Hopper hopper) {
        return attemptPushToTarget(hopper);
    }

    private boolean attemptPushToTarget(Hopper hopper) {
        Inventory sourceInventory = hopper.getInventory();
        Inventory targetInventory = getTargetInventory(hopper);
        if (targetInventory == null) {
            return false;
        }

        int remaining = transferLimit;
        BlockFace incomingFace = getHopperFacing(hopper.getBlock()).getOppositeFace();
        int[] allowedTargetSlots = getAllowedTargetSlotsArray(targetInventory, incomingFace);

        for (int slot = 0; slot < sourceInventory.getSize() && remaining > 0; slot++) {
            ItemStack current = sourceInventory.getItem(slot);
            if (current == null || current.getAmount() == 0) {
                continue;
            }

            int amountToMove = Math.min(current.getAmount(), remaining);
            int moved = moveItemsToInventoryDirect(targetInventory, current, amountToMove, allowedTargetSlots);
            if (moved <= 0) {
                continue;
            }

            int newAmount = current.getAmount() - moved;
            if (newAmount > 0) {
                current.setAmount(newAmount);
            } else {
                sourceInventory.setItem(slot, null);
            }
            remaining -= moved;
        }

        return remaining < transferLimit;
    }

    private boolean attemptPullFromAbove(Hopper hopper) {
        Block above = hopper.getBlock().getRelative(BlockFace.UP);
        Inventory sourceInventory = getInventoryFromBlock(above);
        if (sourceInventory == null) {
            return false;
        }

        int remaining = transferLimit;
        int[] allowedSourceSlots = getAllowedSourceSlotsArray(sourceInventory, BlockFace.DOWN);
        int[] hopperSlots = getAllowedTargetSlotsArray(hopper.getInventory(), BlockFace.UP);

        boolean movedAny = false;
        for (int slot : allowedSourceSlots) {
            if (remaining <= 0) {
                break;
            }
            ItemStack current = sourceInventory.getItem(slot);
            if (current == null || current.getAmount() == 0) {
                continue;
            }

            int amountToMove = Math.min(current.getAmount(), remaining);
            int moved = moveItemsToInventoryDirect(hopper.getInventory(), current, amountToMove, hopperSlots);
            if (moved <= 0) {
                continue;
            }

            int newAmount = current.getAmount() - moved;
            if (newAmount > 0) {
                current.setAmount(newAmount);
            } else {
                sourceInventory.setItem(slot, null);
            }
            remaining -= moved;
            movedAny = true;
        }

        return movedAny;
    }

    private Inventory getTargetInventory(Hopper hopper) {
        BlockFace facing = getHopperFacing(hopper.getBlock());
        Block targetBlock = hopper.getBlock().getRelative(facing);
        return getInventoryFromBlock(targetBlock);
    }

    private BlockFace getHopperFacing(Block block) {
        var data = block.getBlockData();
        if (data instanceof org.bukkit.block.data.type.Hopper hopperData) {
            return hopperData.getFacing();
        }
        return BlockFace.DOWN;
    }

    private boolean isHopperEnabled(Block block) {
        var data = block.getBlockData();
        if (data instanceof org.bukkit.block.data.type.Hopper hopperData) {
            return hopperData.isEnabled();
        }
        return true;
    }

    private Inventory getInventoryFromBlock(Block block) {
        BlockState state = block.getState();
        if (state instanceof InventoryHolder) {
            return ((InventoryHolder) state).getInventory();
        }
        return null;
    }

    private int getTransferLimit() {
        return Math.max(1, (int) Math.round(configManager.getSpeedMultiplier()));
    }

    private List<Integer> getAllowedTargetSlots(Inventory targetInventory, BlockFace incomingFace) {
        if (tar[] getAllowedTargetSlotsArray(Inventory targetInventory, BlockFace incomingFace) {
        if (targetInventory instanceof FurnaceInventory) {
            if (incomingFace == BlockFace.UP) {
                return new int[]{0};
            } else if (incomingFace == BlockFace.NORTH || incomingFace == BlockFace.EAST || 
                       incomingFace == BlockFace.SOUTH || incomingFace == BlockFace.WEST) {
                return new int[]{1};
            }
            return emptyIntArray;
        }

        if (targetInventory instanceof CrafterInventory) {
            int size = targetInventory.getSize();
            int[] slots = new int[size];
            int count = 0;
            for (int slot = 0; slot < size; slot++) {
                if (targetInventory.getItem(slot) == null) {
                    slots[count++] = slot;
                }
            }
            if (count == 0) {
                for (int slot = 0; slot < size; slot++) {
                    slots[count++] = slot;
                }
            }
            int[] result = new int[count];
            System.arraycopy(slots, 0, result, 0, count);
            return result;
        }

        int size = targetInventory.getSize();
        int[] slots = new int[size];
        for (int i = 0; i < size; i++) {
            slots[i] = i;
        }
        return slots;
    }int moveItemsToInventoryDirect(Inventory inventory, ItemStack sourceStack, int amountToMove, int[] allowedSlots) {
        if (sourceStack == null || amountToMove <= 0 || allowedSlots.length == 0) {
            return 0;
        }

        int remaining = amountToMove;
        int maxStackSize = sourceStack.getMaxStackSize();

        for (int slot : allowedSlots) {
            if (remaining <= 0) {
                break;
            }
            ItemStack existing = inventory.getItem(slot);
            if (existing == null || existing.getType().isAir()) {
                int transferAmount = Math.min(remaining, maxStackSize);
                ItemStack toInsert = sourceStack.clone();
                toInsert.setAmount(transferAmount);
                inventory.setItem(slot, toInsert);
                remaining -= transferAmount;
                continue;
            }
            if (!existing.isSimilar(sourceStack)) {
                continue;
            }
            int availableSpace = maxStackSize - existing.getAmount();
            if (availableSpace <= 0) {
                continue;
            }
            int transferAmount = Math.min(remaining, availableSpace);
            existing.setAmount(existing.getAmount() + transferAmount);
            remaining -= transferAmount;
        }

        return amountToMove - remaining
            if (!existing.isSimilar(stack)) {
                continue;
            }
            int availableSpace = existing.getMaxStackSize() - existing.getAmount();
            if (availableSpace <= 0) {
                continue;
            }
            int transferAmount = Math.min(remaining, availableSpace);
            existing.setAmount(existing.getAmount() + transferAmount);
            inventory.setItem(slot, existing);
            remaining -= transferAmount;
        }

        if (remaining <= 0) {
            return null;
        }

        ItemStack remainder = stack.clone();
        remainder.setAmount(remaining);
        return remainder;
    }
}
