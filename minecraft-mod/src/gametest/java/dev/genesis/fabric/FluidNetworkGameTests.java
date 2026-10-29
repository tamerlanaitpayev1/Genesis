package dev.genesis.fabric;

import dev.genesis.core.factory.fluid.FluidTank;
import dev.genesis.core.factory.fluid.FluidType;
import dev.genesis.fabric.factory.fluid.FabricFluidNetwork;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Exercises the native loaded-chunk boundary; registered factory recipes have separate integration tests. */
public final class FluidNetworkGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void nativeSnapshotReadsRegisteredBlocksOnceAndCopiesMutablePositions(TestContext context) {
        var world = context.getWorld();
        BlockPos root = SettlementFixture.prepare(context);
        List<BlockPos> positions = List.of(root, root.east(), root.south(), root.south().east());
        try {
            for (BlockPos pos : positions) world.setBlockState(pos, Blocks.COPPER_BLOCK.getDefaultState());
            Set<BlockPos> reads = new HashSet<>();
            BlockPos.Mutable mutableOrigin = root.mutableCopy();
            var snapshot = FabricFluidNetwork.inspect(world, mutableOrigin, pos -> {
                context.assertTrue(world.isChunkLoaded(pos), "Resolver observed an unloaded cell");
                context.assertTrue(reads.add(pos), "Resolver read a cyclic pipe twice");
                var state = world.getBlockState(pos);
                if (!state.isOf(Blocks.COPPER_BLOCK)) return null;
                return new FabricFluidNetwork.Node(Registries.BLOCK.getId(state.getBlock()).toString(),
                        EnumSet.allOf(Direction.class), pos.equals(root)
                        ? FluidTank.of(16_000, FluidType.WATER, 1_000) : FluidTank.empty(16_000));
            });
            mutableOrigin.move(40, 40, 40);
            context.assertTrue(snapshot.usable() && snapshot.nodes().size() == 4 && snapshot.edges().size() == 4,
                    "Native cyclic component did not preserve its four unique nodes and edges");
            context.assertTrue(snapshot.snapshots().containsKey(root)
                            && snapshot.snapshots().get(root).blockId().equals("minecraft:copper_block"),
                    "Snapshot kept a mutable coordinate or lost registered block provenance");
            world.setBlockState(root.east(), Blocks.AIR.getDefaultState());
            context.assertTrue(snapshot.nodes().size() == 4 && snapshot.snapshots().get(root).tank().amount() == 1_000,
                    "A world change rewrote an earlier fluid observation");
            context.assertTrue(reads.size() <= FabricFluidNetwork.MAX_OBSERVATIONS, "Observer exceeded its hard read limit");
            context.complete();
        } finally {
            for (BlockPos pos : positions) world.setBlockState(pos, Blocks.AIR.getDefaultState());
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void unknownNativeChunkNeverCallsResolverOrLoadsTheWorld(TestContext context) {
        var world = context.getWorld();
        BlockPos far = new BlockPos(20_000_000, 64, -20_000_000);
        context.assertTrue(!world.isChunkLoaded(far), "Fixture expected an initially unloaded far chunk");
        var snapshot = FabricFluidNetwork.inspect(world, far, pos -> {
            throw new AssertionError("A resolver call would have loaded an unknown chunk");
        });
        context.assertTrue(!snapshot.complete() && !snapshot.usable() && snapshot.nodes().isEmpty(),
                "Unknown fluid network did not stop work");
        context.assertTrue(!world.isChunkLoaded(far), "Inspection loaded the far chunk");
        context.complete();
    }
}
