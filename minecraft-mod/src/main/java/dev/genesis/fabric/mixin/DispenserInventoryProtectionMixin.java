package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.LiveInventoryProtection;
import net.minecraft.block.BlockState;
import net.minecraft.block.DispenserBlock;
import net.minecraft.block.DropperBlock;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin({DispenserBlock.class,DropperBlock.class})
public abstract class DispenserInventoryProtectionMixin {
    @Inject(method="dispense",at=@At("HEAD"),cancellable=true)
    private void genesis$freezeDispensing(ServerWorld world,BlockState state,BlockPos pos,CallbackInfo callback) {
        if(LiveInventoryProtection.isProtected(world,pos))callback.cancel();
    }
}
