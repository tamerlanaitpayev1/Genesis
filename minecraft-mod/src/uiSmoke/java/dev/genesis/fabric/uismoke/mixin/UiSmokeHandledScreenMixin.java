package dev.genesis.fabric.uismoke.mixin;

import dev.genesis.fabric.client.FactoryMachineScreen;
import dev.genesis.fabric.uismoke.UiSmokeClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla's final tick dereferences the player; isolated render fixtures intentionally have none. */
@Mixin(HandledScreen.class)
public abstract class UiSmokeHandledScreenMixin {
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void genesisUiSmokeNoWorldTick(CallbackInfo ci) {
        if (UiSmokeClient.active() && (Object) this instanceof FactoryMachineScreen
                && MinecraftClient.getInstance().player == null) ci.cancel();
    }
}
