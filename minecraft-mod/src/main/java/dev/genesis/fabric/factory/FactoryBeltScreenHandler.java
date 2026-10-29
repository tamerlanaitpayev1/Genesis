package dev.genesis.fabric.factory;

import dev.genesis.core.factory.transport.BeltLanes;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.collection.DefaultedList;

/** Three visible rows, with eight bounded lane cells and extraction-only saved overflow. */
public final class FactoryBeltScreenHandler extends GenericContainerScreenHandler {
    private final FactoryNodeEntity entity;
    private final String identity;
    private final DefaultedList<ItemStack> confirmedItems = DefaultedList.ofSize(BeltLanes.INVENTORY_SIZE, ItemStack.EMPTY);
    /** Client inventory; the same slot rules apply before the server's authoritative update. */
    public FactoryBeltScreenHandler(int syncId, PlayerInventory player) {
        this(syncId, player, new SimpleInventory(BeltLanes.INVENTORY_SIZE));
    }

    public FactoryBeltScreenHandler(int syncId, PlayerInventory player, Inventory inventory) {
        super(FactoryContent.BELT_SCREEN, syncId, player, inventory, 3);
        entity = inventory instanceof FactoryNodeEntity node ? node : null;
        identity = entity == null ? "" : entity.identity();
        for (int index = 0; index < BeltLanes.INVENTORY_SIZE; index++) {
            Slot previous = slots.get(index);
            Slot bounded = new BeltSlot(inventory, index, previous.x, previous.y);
            bounded.id = previous.id;
            // Preserve the existing indices in ScreenHandler's tracking lists and every saved stack.
            slots.set(index, bounded);
        }
        for (int index = 0; index < BeltLanes.INVENTORY_SIZE; index++) visibleStack(index);
    }

    private boolean protectedInventory() {
        return LiveInventoryProtection.isProtected(getInventory()) || entity != null && entity.getWorld() instanceof ServerWorld world
                && (entity.isRemoved() || !identity.equals(entity.identity()) || !world.isChunkLoaded(entity.getPos())
                || WorldMutationProtection.isProtected(world, entity.getPos()));
    }
    private ItemStack visibleStack(int index) {
        if (protectedInventory()) return confirmedItems.get(index);
        ItemStack current = getInventory().getStack(index);
        if (entity != null && !ItemStack.areEqual(confirmedItems.get(index), current)) confirmedItems.set(index, current.copy());
        return current;
    }
    @Override public void onSlotClick(int slot, int button, SlotActionType type, PlayerEntity player) {
        if (!protectedInventory()) super.onSlotClick(slot, button, type, player);
    }

    @Override
    public ItemStack quickMove(PlayerEntity player, int slotIndex) {
        if (slotIndex < 0 || slotIndex >= slots.size() || !slots.get(slotIndex).canTakeItems(player)
                || protectedInventory()) return ItemStack.EMPTY;
        return super.quickMove(player, slotIndex);
    }

    /** Vanilla's occupied-slot merge skips canInsert, so both passes must enforce the belt rules here. */
    @Override
    protected boolean insertItem(ItemStack stack, int startIndex, int endIndex, boolean fromLast) {
        if (stack.isEmpty()) return false;
        if (startIndex < 0 || endIndex > slots.size() || startIndex > endIndex) {
            throw new IllegalArgumentException("Invalid belt transfer slot range");
        }
        boolean changed = false;
        for (int pass = 0; pass < 2 && !stack.isEmpty(); pass++) {
            int step = fromLast ? -1 : 1;
            for (int index = fromLast ? endIndex - 1 : startIndex;
                 index >= startIndex && index < endIndex && !stack.isEmpty(); index += step) {
                Slot slot = slots.get(index);
                if (!slot.canInsert(stack)) continue;
                ItemStack current = slot.getStack();
                if (pass == 0 ? current.isEmpty() : !current.isEmpty()) continue;
                if (!current.isEmpty() && !ItemStack.areItemsAndComponentsEqual(current, stack)) continue;
                int limit = Math.min(slot.getMaxItemCount(stack), stack.getMaxCount());
                int count = Math.min(stack.getCount(), Math.max(0, limit - current.getCount()));
                if (count == 0) continue;
                if (current.isEmpty()) slot.setStack(stack.split(count));
                else { current.increment(count); stack.decrement(count); slot.markDirty(); }
                changed = true;
            }
        }
        return changed;
    }

    private final class BeltSlot extends Slot {
        private final boolean laneCell;

        private BeltSlot(Inventory inventory, int index, int x, int y) {
            super(inventory, index, x, y);
            laneCell = BeltLanes.laneOfSlot(index) >= 0;
        }

        // Covers incremental packets, full resyncs and rejected-click synchronization alike.
        @Override public ItemStack getStack() { return visibleStack(getIndex()); }

        @Override public boolean canInsert(ItemStack stack) {
            // Vanilla Slot.insertStack does not clamp negative room. A saved stack above eight
            // must stay extraction-only until it has drained below the cell limit.
            return laneCell && getStack().getCount() < getMaxItemCount(stack)
                    && !protectedInventory() && inventory.isValid(getIndex(), stack);
        }

        @Override public int getMaxItemCount() {
            return laneCell ? Math.min(BeltLanes.SLOT_CAPACITY, inventory.getMaxCountPerStack()) : 64;
        }

        @Override public boolean canTakeItems(PlayerEntity player) {
            return !protectedInventory() && super.canTakeItems(player);
        }

        @Override public boolean canTakePartial(PlayerEntity player) {
            return canTakeItems(player);
        }
    }
}
