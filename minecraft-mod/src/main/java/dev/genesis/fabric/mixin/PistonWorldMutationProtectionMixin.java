package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.piston.PistonHandler;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/** Reject the whole vanilla piston plan before it can create moving block entities from frozen blocks. */
@Mixin(PistonHandler.class)
public abstract class PistonWorldMutationProtectionMixin {
    @Shadow @Final private World world;
    @Shadow @Final private BlockPos posFrom;
    @Shadow @Final private Direction motionDirection;
    @Shadow @Final private Direction pistonDirection;
    @Shadow @Final private List<BlockPos> movedBlocks;
    @Shadow @Final private List<BlockPos> brokenBlocks;

    @Inject(method = "calculatePush", at = @At("RETURN"), cancellable = true)
    private void genesis$rejectJournalPistonPlan(CallbackInfoReturnable<Boolean> callback) {
        if (!callback.getReturnValueZ() || !(world instanceof ServerWorld serverWorld)) return;
        if (WorldMutationProtection.isProtected(serverWorld, posFrom)
                || WorldMutationProtection.isProtected(serverWorld, posFrom.offset(pistonDirection))) {
            callback.setReturnValue(false); return;
        }
        for (BlockPos pos : movedBlocks) {
            if (WorldMutationProtection.isProtected(serverWorld, pos)
                    || WorldMutationProtection.isProtected(serverWorld, pos.offset(motionDirection))) {
                callback.setReturnValue(false); return;
            }
        }
        for (BlockPos pos : brokenBlocks) if (WorldMutationProtection.isProtected(serverWorld, pos)) {
            callback.setReturnValue(false); return;
        }
    }
}
