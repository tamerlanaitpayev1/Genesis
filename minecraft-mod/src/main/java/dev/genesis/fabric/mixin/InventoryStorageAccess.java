package dev.genesis.fabric.mixin;

import net.fabricmc.fabric.impl.transfer.item.InventoryStorageImpl;
import net.minecraft.inventory.Inventory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Accesses the backing inventory of the pinned Fabric Transfer API wrapper. */
@Mixin(value = InventoryStorageImpl.class, remap = false)
public interface InventoryStorageAccess {
    @Accessor("inventory")
    Inventory genesis$getInventory();
}
