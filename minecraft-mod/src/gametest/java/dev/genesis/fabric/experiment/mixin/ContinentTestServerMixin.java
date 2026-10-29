package dev.genesis.fabric.experiment.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.SaveLoading;
import net.minecraft.test.TestServer;
import net.minecraft.world.dimension.DimensionOptions;
import net.minecraft.world.dimension.DimensionOptionsRegistryHolder;
import net.minecraft.world.level.LevelInfo;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla TestServer discards decoded data-pack dimensions by passing an empty registry to the flat preset.
 * Retain its real flat fixture and merge the already decoded registry through the normal dimension merge.
 * This changes only the test harness: no synthetic world, generator or hand-filled chunk is substituted.
 */
@Mixin(TestServer.class)
public abstract class ContinentTestServerMixin {
    @WrapOperation(method = "method_40377", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/dimension/DimensionOptionsRegistryHolder;toConfig(Lnet/minecraft/registry/Registry;)Lnet/minecraft/world/dimension/DimensionOptionsRegistryHolder$DimensionsConfig;"))
    private static DimensionOptionsRegistryHolder.DimensionsConfig genesis$keepDecodedDimensions(
            DimensionOptionsRegistryHolder flatPreset, Registry<DimensionOptions> ignoredEmptyRegistry,
            Operation<DimensionOptionsRegistryHolder.DimensionsConfig> original,
            LevelInfo levelInfo, SaveLoading.LoadContextSupplierContext context) {
        Registry<DimensionOptions> dimensions = context.dimensionsRegistryManager().get(RegistryKeys.DIMENSION);
        LoggerFactory.getLogger("genesis-tests").info("GameTest preserves decoded data-pack dimensions alongside its flat fixture: {}",
                dimensions.getIds());
        return original.call(flatPreset, dimensions);
    }
}
