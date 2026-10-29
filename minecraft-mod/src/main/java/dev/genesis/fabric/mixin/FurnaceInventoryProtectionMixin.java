package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.LiveInventoryProtection;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractFurnaceBlockEntity.class)
public abstract class FurnaceInventoryProtectionMixin {
    @Inject(method="tick",at=@At("HEAD"),cancellable=true)
    private static void genesis$freezeProcessing(World world,BlockPos pos,BlockState state,AbstractFurnaceBlockEntity furnace,CallbackInfo callback) {
        if(LiveInventoryProtection.isProtected(furnace))callback.cancel();
    }
}
