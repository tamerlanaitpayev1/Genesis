package dev.genesis.fabric;

import net.minecraft.block.Blocks;
import net.minecraft.block.LeavesBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;

/** Real, walkable Minecraft blocks. No grants are made to the settlement inventory. */
final class SettlementFixture {
    static final String TEMPLATE = "genesis-gametest:settlement";

    private SettlementFixture() { }

    static BlockPos prepare(TestContext context) {
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) {
            context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        }
        return context.getAbsolutePos(new BlockPos(24, 1, 24));
    }

    static void oak(TestContext context, int x, int z) {
        for (int y = 1; y <= 4; y++) context.setBlockState(new BlockPos(x, y, z), Blocks.OAK_LOG);
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            if (dx == 0 && dz == 0) continue;
            context.setBlockState(new BlockPos(x + dx, 4, z + dz),
                    Blocks.OAK_LEAVES.getDefaultState().with(LeavesBlock.PERSISTENT, false));
        }
        context.setBlockState(new BlockPos(x, 5, z), Blocks.OAK_LEAVES.getDefaultState());
    }

    static void berries(TestContext context, int x, int z) {
        context.setBlockState(new BlockPos(x, 1, z),
                Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
    }
}
