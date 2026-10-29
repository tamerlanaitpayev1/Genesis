package dev.genesis.fabric.mixin;

import dev.genesis.core.factory.transport.BeltLanes;
import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import dev.genesis.fabric.factory.FactorySession;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Amount-aware factory port quotas and eight-item belt cells for native bulk insertion. */
@Mixin(HopperBlockEntity.class)
public abstract class FactoryBeltHopperMixin {
    @Inject(method = "transfer(Lnet/minecraft/inventory/Inventory;Lnet/minecraft/inventory/Inventory;Lnet/minecraft/item/ItemStack;Lnet/minecraft/util/math/Direction;)Lnet/minecraft/item/ItemStack;",
            at = @At("HEAD"), cancellable = true)
    private static void genesis$boundedBeltInsertion(Inventory source, Inventory destination, ItemStack stack,
                                                    Direction side, CallbackInfoReturnable<ItemStack> callback) {
        if (!(destination instanceof FactoryNodeEntity belt)) return;
        boolean isBelt = FactorySession.isBelt(FactoryContent.kind(belt.getCachedState()));
        if (source == destination || LiveInventoryProtection.isProtected(source) || LiveInventoryProtection.isProtected(destination)
                || genesis$worldProtected(source) || genesis$worldProtected(destination)) {
            callback.setReturnValue(stack);
            return;
        }
        // A null side is the vanilla neutral insertion API. It may use either tail, never other cells.
        Direction port = side == null && isBelt ? Direction.UP : side;
        int[] available = port == null ? FactorySession.range(0, belt.size()) : belt.getAvailableSlots(port);
        boolean changed = false;
        for (int slot : available) {
            if (stack.isEmpty()) break;
            if (isBelt && slot != BeltLanes.tailSlot(0) && slot != BeltLanes.tailSlot(1)
                    || !belt.isValid(slot, stack) || port != null && !belt.canInsert(slot, stack, port)) continue;
            ItemStack current = belt.getStack(slot);
            if (!current.isEmpty() && !ItemStack.areItemsAndComponentsEqual(current, stack)) continue;
            int capacity = Math.min(belt.getMaxCountPerStack(), stack.getMaxCount());
            if (isBelt) capacity = Math.min(BeltLanes.SLOT_CAPACITY, capacity);
            int inserted = Math.min(belt.insertionAllowance(slot, stack, stack.getCount()), Math.max(0, capacity - current.getCount()));
            if (inserted == 0) continue;
            // Never rely on setStack to clamp: it must preserve legitimate large legacy stacks on rollback.
            belt.setStack(slot, stack.copyWithCount(current.getCount() + inserted));
            stack.decrement(inserted);
            changed = true;
        }
        if (changed) belt.markDirty();
        callback.setReturnValue(stack.isEmpty() ? ItemStack.EMPTY : stack);
    }

    @Unique
    private static boolean genesis$worldProtected(Inventory inventory) {
        return inventory instanceof BlockEntity entity && entity.getWorld() instanceof ServerWorld world
                && WorldMutationProtection.isProtected(world, entity.getPos());
    }
}
