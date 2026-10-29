package dev.genesis.fabric.experiment;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.fluid.Fluids;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;

/** Separate opt-in full-chunk check: two requested chunks plus Minecraft's ordinary feature-generation dependencies. */
public final class ContinentChunkGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 600)
    public void fullyGeneratedNativeChunksContainLandAndSurroundingSea(TestContext context) {
        var world = context.getWorld().getServer().getWorld(ExperimentWorld.KEY);
        context.assertTrue(world != null, "Continent dimension missing");
        world.getChunk(0, 0);
        var origin = world.getTopPosition(Heightmap.Type.MOTION_BLOCKING, BlockPos.ORIGIN);
        context.assertTrue(origin.getY() > ContinentTerrain.SEA_LEVEL
                        && world.getFluidState(origin.down()).isEmpty()
                        && !world.getBlockState(origin.down()).isAir(), "Generated center has no dry land: top=" + origin.toShortString()
                        + ", below=" + world.getBlockState(origin.down()) + ", fluid=" + world.getFluidState(origin.down())
                        + ", loaded=" + world.isChunkLoaded(origin) + ", seed=" + world.getSeed());
        int oceanX = 1152;
        world.getChunk(oceanX >> 4, 0);
        int waterColumns = 0;
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            if (world.getFluidState(new BlockPos(oceanX + x, 62, z)).isOf(Fluids.WATER)) waterColumns++;
        }
        context.assertTrue(waterColumns >= 192, "Outside terrain is not a surrounding ocean after real features generate: waterColumns="
                + waterColumns + "/256, sample=" + world.getBlockState(new BlockPos(oceanX, 62, 0))
                + ", fluid=" + world.getFluidState(new BlockPos(oceanX, 62, 0)) + ", seed=" + world.getSeed());
        context.complete();
    }
}
