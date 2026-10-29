package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Reject external changes before vanilla can remove a block or emit its break drops. */
@Mixin(World.class)
public abstract class WorldMutationProtectionMixin {
    @Inject(method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
            at = @At("HEAD"), cancellable = true)
    private void genesis$protectJournalWrite(BlockPos position, BlockState state, int flags, int maxUpdateDepth,
                                             CallbackInfoReturnable<Boolean> callback) {
        if ((Object) this instanceof ServerWorld world && WorldMutationProtection.isBlocked(world, position)) callback.setReturnValue(false);
    }

    @Inject(method = "breakBlock(Lnet/minecraft/util/math/BlockPos;ZLnet/minecraft/entity/Entity;I)Z",
            at = @At("HEAD"), cancellable = true)
    private void genesis$protectJournalBreak(BlockPos position, boolean drop, Entity breakingEntity, int maxUpdateDepth,
                                             CallbackInfoReturnable<Boolean> callback) {
        if ((Object) this instanceof ServerWorld world && WorldMutationProtection.isBlocked(world, position)) callback.setReturnValue(false);
    }
}
