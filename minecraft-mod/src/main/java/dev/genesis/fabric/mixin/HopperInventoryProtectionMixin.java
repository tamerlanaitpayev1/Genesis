package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.LiveInventoryProtection;
import net.minecraft.block.entity.Hopper;
import net.minecraft.block.BlockState;
import net.minecraft.entity.ItemEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Reject native hopper transfers before either inventory is decremented. */
@Mixin(HopperBlockEntity.class)
public abstract class HopperInventoryProtectionMixin {
    @Inject(method="serverTick",at=@At("HEAD"),cancellable=true)
    private static void genesis$freezeTick(World world,BlockPos pos,BlockState state,HopperBlockEntity hopper,CallbackInfo callback) {
        if(LiveInventoryProtection.isProtected(hopper))callback.cancel();
    }
    @Inject(method="extract(Lnet/minecraft/inventory/Inventory;Lnet/minecraft/entity/ItemEntity;)Z",at=@At("HEAD"),cancellable=true)
    private static void genesis$freezeEntityPickup(Inventory inventory,ItemEntity entity,CallbackInfoReturnable<Boolean> callback) {
        if(LiveInventoryProtection.isProtected(inventory))callback.setReturnValue(false);
    }
    @Shadow
    private static Inventory getOutputInventory(World world, BlockPos pos, HopperBlockEntity hopper) {
        throw new AssertionError();
    }

    @Inject(method = "insert(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/entity/HopperBlockEntity;)Z",
            at = @At("HEAD"), cancellable = true)
    private static void genesis$blockPush(World world, BlockPos pos, HopperBlockEntity hopper,
                                          CallbackInfoReturnable<Boolean> callback) {
        if (LiveInventoryProtection.isProtected(hopper)
                || LiveInventoryProtection.isProtected(getOutputInventory(world, pos, hopper))) {
            callback.setReturnValue(false);
        }
    }

    @Inject(method = "extract(Lnet/minecraft/block/entity/Hopper;Lnet/minecraft/inventory/Inventory;ILnet/minecraft/util/math/Direction;)Z",
            at = @At("HEAD"), cancellable = true)
    private static void genesis$blockPull(Hopper hopper, Inventory source, int slot, Direction side,
                                          CallbackInfoReturnable<Boolean> callback) {
        if (LiveInventoryProtection.isProtected(source) || LiveInventoryProtection.isProtected(hopper)) {
            callback.setReturnValue(false);
        }
    }

    @Inject(method = "transfer(Lnet/minecraft/inventory/Inventory;Lnet/minecraft/inventory/Inventory;Lnet/minecraft/item/ItemStack;Lnet/minecraft/util/math/Direction;)Lnet/minecraft/item/ItemStack;",
            at = @At("HEAD"), cancellable = true)
    private static void genesis$blockTransfer(Inventory source, Inventory destination, ItemStack stack, Direction side,
                                              CallbackInfoReturnable<ItemStack> callback) {
        if (LiveInventoryProtection.isProtected(source) || LiveInventoryProtection.isProtected(destination)) {
            callback.setReturnValue(stack);
        }
    }
}
