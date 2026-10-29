package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.fabricmc.fabric.impl.transfer.item.InventoryStorageImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Checks every slot operation, including wrappers cached before the port became frozen. */
@Mixin(targets = "net.fabricmc.fabric.impl.transfer.item.InventorySlotWrapper", remap = false)
public abstract class TransferInventoryProtectionMixin {
    @Shadow @Final private InventoryStorageImpl storage;
    @Shadow @Final int slot;

    @ModifyVariable(method = "insert(Lnet/fabricmc/fabric/api/transfer/v1/item/ItemVariant;JLnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;)J",
            at = @At("HEAD"), argsOnly = true, ordinal = 0, remap = false)
    private long genesis$limitInsertion(long maximum, ItemVariant variant, long originalMaximum, TransactionContext transaction) {
        if (maximum <= 0 || variant == null || variant.isBlank()) return maximum;
        if (((InventoryStorageAccess) storage).genesis$getInventory() instanceof FactoryNodeEntity node)
            return node.insertionAllowance(slot, variant.toStack(), (int) Math.min(Integer.MAX_VALUE, maximum));
        return maximum;
    }

    @ModifyVariable(method = "extract(Lnet/fabricmc/fabric/api/transfer/v1/item/ItemVariant;JLnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;)J",
            at = @At("HEAD"), argsOnly = true, ordinal = 0, remap = false)
    private long genesis$limitExtraction(long maximum, ItemVariant variant, long originalMaximum, TransactionContext transaction) {
        if (maximum <= 0 || variant == null || variant.isBlank()) return maximum;
        if (((InventoryStorageAccess) storage).genesis$getInventory() instanceof FactoryNodeEntity node)
            return node.extractionAllowance(variant.toStack(), (int) Math.min(Integer.MAX_VALUE, maximum));
        return maximum;
    }

    @Inject(method = {
            "insert(Lnet/fabricmc/fabric/api/transfer/v1/item/ItemVariant;JLnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;)J",
            "extract(Lnet/fabricmc/fabric/api/transfer/v1/item/ItemVariant;JLnet/fabricmc/fabric/api/transfer/v1/transaction/TransactionContext;)J"
    }, at = @At("HEAD"), cancellable = true, remap = false)
    private void genesis$blockTransfer(ItemVariant variant, long maximum, TransactionContext transaction,
                                       CallbackInfoReturnable<Long> callback) {
        if (LiveInventoryProtection.isProtected(((InventoryStorageAccess) storage).genesis$getInventory())) {
            callback.setReturnValue(0L);
        }
    }
}
