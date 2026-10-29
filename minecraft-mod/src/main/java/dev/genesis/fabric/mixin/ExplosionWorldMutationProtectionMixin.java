package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.AbstractBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.explosion.Explosion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BiConsumer;

/** Vanilla explosion drops are calculated before setBlockState; guard the common state entry first. */
@Mixin(AbstractBlock.AbstractBlockState.class)
public abstract class ExplosionWorldMutationProtectionMixin {
    @Inject(method = "onExploded", at = @At("HEAD"), cancellable = true)
    private void genesis$protectJournalExplosion(World world, BlockPos position, Explosion explosion,
                                                 BiConsumer<ItemStack, BlockPos> dropConsumer, CallbackInfo callback) {
        if (world instanceof ServerWorld serverWorld && WorldMutationProtection.isBlocked(serverWorld, position)) callback.cancel();
    }
}
