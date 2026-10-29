package dev.genesis.fabric.mixin;

import dev.genesis.fabric.factory.rail.RailRuntime;
import net.minecraft.entity.vehicle.AbstractMinecartEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractMinecartEntity.class)
public abstract class RailMinecartControlMixin {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void genesis$gateControlledTrainBeforeMovement(CallbackInfo callback) {
        if (!RailRuntime.beforeNativeTick((AbstractMinecartEntity) (Object) this)) callback.cancel();
    }
}
