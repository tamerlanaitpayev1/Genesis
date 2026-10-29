package dev.genesis.fabric.mixin;

import net.minecraft.inventory.DoubleInventory;
import net.minecraft.inventory.Inventory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(DoubleInventory.class)
public interface DoubleInventoryAccess {
    @Accessor("first") Inventory genesis$first();
    @Accessor("second") Inventory genesis$second();
}
