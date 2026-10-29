package dev.genesis.fabric;

import dev.genesis.fabric.live.LiveAgentConstruction;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;

import java.util.LinkedHashMap;
import java.util.Map;

/** Physical, read-only support checks; fixture blocks are placed explicitly by each test. */
public final class LiveAgentConstructionGameTests implements FabricGameTest {
    private static final String LOG = "minecraft:oak_log", PLANKS = "minecraft:oak_planks";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_construction")
    public void disconnectedUnloadedRecordDoesNotBlockAnchoredPlacement(TestContext context) {
        var world = context.getWorld();
        BlockPos target = SettlementFixture.prepare(context);
        BlockPos remote = new BlockPos(28_900_000, target.getY(), 28_900_000);
        context.assertTrue(!world.isChunkLoaded(remote), "Disconnected test record unexpectedly loaded");
        var known = Map.of(remote, LOG);
        context.assertTrue(LiveAgentConstruction.canPlace(world, known, target, LOG),
                "A distant unloaded record blocked a grounded local block");
        context.assertTrue(world.getBlockState(target).isAir() && !world.isChunkLoaded(remote),
                "A read-only construction check changed the world or loaded a remote chunk");
        context.assertTrue(!LiveAgentConstruction.canPlace(world, known, target, "minecraft:diamond_block"),
                "An unsupported block escaped the construction allowlist");
        context.assertTrue(!LiveAgentConstruction.allowed(null), "Null material was permitted");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_construction")
    public void floatingConnectedCubeHasNoGroundAnchor(TestContext context) {
        var world = context.getWorld();
        BlockPos base = SettlementFixture.prepare(context).up(5);
        BlockPos proposed = base.up().east().south();
        var known = new LinkedHashMap<BlockPos, String>();
        for (int x = 0; x < 2; x++) for (int y = 0; y < 2; y++) for (int z = 0; z < 2; z++) {
            BlockPos cell = base.add(x, y, z);
            known.put(cell, LOG);
            if (!cell.equals(proposed)) world.setBlockState(cell, Blocks.OAK_LOG.getDefaultState());
        }
        context.assertTrue(!LiveAgentConstruction.canPlace(world, known, proposed, LOG),
                "A cycle of floating blocks became its own anchor");
        context.assertTrue(!LiveAgentConstruction.supportsExisting(world, known, base),
                "An unsupported existing block qualified as a supported roof");
        context.assertTrue(world.getBlockState(proposed).isAir(), "Read-only check placed the floating block");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_construction")
    public void realPostSupportsRoofButMissingOrForeignRootsDoNot(TestContext context) {
        var world = context.getWorld();
        BlockPos base = SettlementFixture.prepare(context);
        BlockPos upper = base.up(), roof = upper.east();
        var known = new LinkedHashMap<BlockPos, String>();
        known.put(base, LOG); known.put(upper, LOG); known.put(roof, PLANKS);
        BlockPos remote = new BlockPos(28_900_000, base.getY(), 28_900_000);
        known.put(remote, LOG);
        world.setBlockState(base, Blocks.OAK_LOG.getDefaultState());
        world.setBlockState(upper, Blocks.OAK_LOG.getDefaultState());
        context.assertTrue(LiveAgentConstruction.canPlace(world, known, roof, PLANKS),
                "A real grounded post did not support the short connected roof");
        context.assertTrue(world.getBlockState(roof).isAir(), "Support query mutated the candidate");
        world.setBlockState(roof, Blocks.OAK_PLANKS.getDefaultState());
        context.assertTrue(LiveAgentConstruction.supportsExisting(world, known, roof),
                "A supported local roof was blocked by a distant record");
        context.assertTrue(!LiveAgentConstruction.canPlace(world, known, roof, LOG),
                "Construction was allowed to overwrite an occupied block");
        world.setBlockState(base, Blocks.AIR.getDefaultState());
        context.assertTrue(!LiveAgentConstruction.supportsExisting(world, known, roof),
                "Removing the real foundation left the roof supported");
        world.setBlockState(base, Blocks.STONE.getDefaultState());
        context.assertTrue(!LiveAgentConstruction.supportsExisting(world, known, roof),
                "A foreign replacement of a known post became an external terrain anchor");
        context.assertTrue(!world.isChunkLoaded(remote), "Roof checks loaded a distant record");
        context.complete();
    }
}
