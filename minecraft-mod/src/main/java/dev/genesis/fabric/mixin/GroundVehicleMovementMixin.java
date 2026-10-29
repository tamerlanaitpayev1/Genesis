package dev.genesis.fabric.mixin;

import dev.genesis.fabric.factory.vehicle.GroundVehicleEntity;
import net.minecraft.network.NetworkThreadUtils;
import net.minecraft.network.packet.c2s.play.VehicleMoveC2SPacket;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Inputs remain vanilla; client-supplied vehicle coordinates never authorize unpaid server movement. */
@Mixin(ServerPlayNetworkHandler.class)
public abstract class GroundVehicleMovementMixin {
    @Shadow public ServerPlayerEntity player;
    @Inject(method = "onVehicleMove", at = @At("HEAD"), cancellable = true)
    private void genesis$serverOwnsGroundVehiclePosition(VehicleMoveC2SPacket packet, CallbackInfo callback) {
        NetworkThreadUtils.forceMainThread(packet, (ServerPlayNetworkHandler) (Object) this, player.getServerWorld());
        if (player.getRootVehicle() instanceof GroundVehicleEntity) callback.cancel();
    }
}
