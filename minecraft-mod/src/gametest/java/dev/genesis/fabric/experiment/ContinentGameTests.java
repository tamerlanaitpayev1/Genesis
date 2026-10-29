package dev.genesis.fabric.experiment;

import dev.genesis.fabric.industry.IndustryContent;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.world.gen.chunk.NoiseChunkGenerator;
import net.minecraft.world.gen.noise.NoiseConfig;

/** Actual registered Minecraft generators and biome features; column queries do not create or force-load chunks. */
public final class ContinentGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void nativeGeneratorCreatesDryCenterAndOceanOnEveryOutsideAxis(TestContext context) {
        ServerWorld world = continent(context);
        var generator = world.getChunkManager().getChunkGenerator();
        var noise = world.getChunkManager().getNoiseConfig();
        var center = generator.getColumnSample(0, 0, world, noise);
        context.assertTrue(!center.getState(70).isAir() && center.getState(70).getFluidState().isEmpty(), "Origin is not dry solid land");
        context.assertTrue(center.getState(120).isAir(), "Profile exceeded its bounded height");
        for (int[] point : new int[][] {{1104, 0}, {-1104, 0}, {0, 1104}, {0, -1104}}) {
            var ocean = generator.getColumnSample(point[0], point[1], world, noise);
            context.assertTrue(ocean.getState(50).isOf(Blocks.WATER) && ocean.getState(62).isOf(Blocks.WATER)
                    && ocean.getState(64).isAir(), "Ocean is missing outside the finite continental shore");
        }
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void rebuildingNoiseFromSavedWorldSeedReproducesNativeColumns(TestContext context) {
        ServerWorld world = continent(context);
        var generator = (NoiseChunkGenerator) world.getChunkManager().getChunkGenerator();
        var reconstructed = NoiseConfig.create(generator.getSettings().value(),
                world.getRegistryManager().getWrapperOrThrow(RegistryKeys.NOISE_PARAMETERS), world.getSeed());
        for (int[] point : new int[][] {{0, 0}, {704, 64}, {1104, 0}}) {
            var original = generator.getColumnSample(point[0], point[1], world, world.getChunkManager().getNoiseConfig());
            var restored = generator.getColumnSample(point[0], point[1], world, reconstructed);
            for (int y = -64; y < 128; y++) context.assertTrue(original.getState(y).equals(restored.getState(y)),
                    "Same saved seed/profile did not reproduce the native terrain column");
        }
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void boundedProfileKeepsNativeMineralFeaturesAndDoesNotTouchOverworld(TestContext context) {
        ServerWorld world = continent(context), overworld = world.getServer().getOverworld();
        var border = overworld.getWorldBorder();
        double originalSize = border.getSize(), x = border.getCenterX(), z = border.getCenterZ();
        context.assertTrue(!ExperimentWorld.configureBoundary(overworld), "Configuration accepted an unrelated world");
        context.assertTrue(border != world.getWorldBorder() && border.getSize() == originalSize
                && border.getCenterX() == x && border.getCenterZ() == z, "Experiment altered the overworld border");
        context.assertTrue(world.getWorldBorder().getSize() == ExperimentWorld.BOUNDARY_DIAMETER
                        && world.getWorldBorder().getCenterX() == 0 && world.getWorldBorder().getCenterZ() == 0,
                "Finite play area was overwritten during startup border restoration");
        int loaded = world.getChunkManager().getLoadedChunkCount();
        var source = world.getChunkManager().getChunkGenerator().getBiomeSource();
        var center = source.getBiome(0, 20, 0, world.getChunkManager().getNoiseConfig().getMultiNoiseSampler()).value();
        var features = world.getRegistryManager().get(RegistryKeys.PLACED_FEATURE);
        context.assertTrue(center.getGenerationSettings().isFeatureAllowed(features.getOrThrow(IndustryContent.TIN_FEATURE))
                && center.getGenerationSettings().isFeatureAllowed(features.getOrThrow(IndustryContent.LEAD_FEATURE))
                && center.getGenerationSettings().isFeatureAllowed(features.getOrThrow(IndustryContent.URANIUM_FEATURE)),
                "Continent discarded Genesis mineral generation");
        ExperimentWorld.description(world);
        context.assertTrue(world.getChunkManager().getLoadedChunkCount() == loaded, "Inspecting the profile generated chunks");
        context.complete();
    }

    private static ServerWorld continent(TestContext context) {
        ServerWorld world = context.getWorld().getServer().getWorld(ExperimentWorld.KEY);
        context.assertTrue(world != null, "Registered continent dimension was not loaded from the data pack");
        context.assertTrue(world.getChunkManager().getChunkGenerator() instanceof NoiseChunkGenerator, "Continent does not use native noise generation");
        context.assertTrue(world.getChunkManager().getChunkGenerator().getBiomeSource() instanceof ContinentBiomes, "Continent biome source missing");
        return world;
    }
}
