package dev.genesis.fabric.mixin;

import dev.genesis.fabric.factory.rail.RailCargoRevision;
import net.minecraft.entity.vehicle.StorageMinecartEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.StackReference;
import net.minecraft.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Tracks native inventory edits so a multi-tick observation is never accepted across a cargo change. */
@Mixin(StorageMinecartEntity.class)
public abstract class RailCargoRevisionMixin implements RailCargoRevision {
    @Unique private long genesis$revision;
    @Override public long genesis$cargoRevision() { return genesis$revision; }
    @Inject(method = {"setStack", "markDirty", "clear", "resetInventory", "readCustomDataFromNbt", "setLootTable"}, at = @At("HEAD"))
    private void genesis$invalidateCargo(CallbackInfo callback) { genesis$revision++; }
    @Inject(method = {"removeStack(I)Lnet/minecraft/item/ItemStack;", "removeStack(II)Lnet/minecraft/item/ItemStack;"}, at = @At("HEAD"))
    private void genesis$invalidateRemovedCargo(CallbackInfoReturnable<ItemStack> callback) { genesis$revision++; }
    @Inject(method = "getStackReference", at = @At("RETURN"), cancellable = true)
    private void genesis$trackCommandStackReference(int slot, CallbackInfoReturnable<StackReference> callback) {
        Inventory inventory = (Inventory) this;
        if (slot >= 0 && slot < inventory.size()) callback.setReturnValue(StackReference.of(inventory, slot));
    }
}
