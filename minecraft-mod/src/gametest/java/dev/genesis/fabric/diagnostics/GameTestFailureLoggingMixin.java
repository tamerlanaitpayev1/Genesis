package dev.genesis.fabric.diagnostics;

import net.minecraft.test.GameTestState;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Test-only diagnostics: long suites should report the first failure without waiting for all batches. */
@Mixin(GameTestState.class)
public abstract class GameTestFailureLoggingMixin {
    @Inject(method = "fail", at = @At("HEAD"))
    private void genesis$logFailure(Throwable failure, CallbackInfo callback) {
        LoggerFactory.getLogger("genesis-tests").error("GameTest failed: {}", ((GameTestState) (Object) this).getTemplatePath(), failure);
    }
}
