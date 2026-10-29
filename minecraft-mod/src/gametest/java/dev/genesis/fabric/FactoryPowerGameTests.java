package dev.genesis.fabric;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryNodeBlock;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import dev.genesis.fabric.factory.FactoryPowerNetwork;
import dev.genesis.fabric.factory.FactorySession;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Real paid transfers across multi-tick topology discovery; no accelerated world time or forced loads. */
public final class FactoryPowerGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void eightyConductorsResumeUnderLowBudgetAndRespectDynamicGeneratorRedstone(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos consumer = SettlementFixture.prepare(context);
        var positions = new ArrayList<BlockPos>();
        BlockPos generator = network(world, consumer, positions);
        var source = barrel(world, consumer.west()); var target = barrel(world, consumer.east());
        source.setStack(0, new ItemStack(Items.IRON_INGOT, 8));
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        try (var session = FactorySession.open(world, path(context, "low-progress"))) {
            session.track(consumer); runtime.beginTick(1); session.cycle(runtime);
            context.assertTrue(used(runtime) == 64 && source.getStack(0).getCount() == 8 && target.isEmpty()
                            && energy(world, generator) == 1_000,
                    "Partial low-profile scan exceeded its cap or charged energy before discovering the whole network");
            session.cycle(runtime);
            context.assertTrue(used(runtime) == 64 && target.isEmpty(), "Repeated call bypassed the shared per-tick structure cap");
            int finished = awaitTransfer(context, session, runtime, 2, source, target, world, generator, consumer);
            world.setBlockState(generator.east(), Blocks.REDSTONE_BLOCK.getDefaultState());
            runtime.beginTick(finished + 1); session.cycle(runtime);
            context.assertTrue(used(runtime) == 0 && target.getStack(0).getCount() == 1 && energy(world, generator) == 990,
                    "Cached topology ignored a generator's current redstone output stop");
            world.setBlockState(generator.east(), Blocks.AIR.getDefaultState());
            runtime.beginTick(finished + 2); session.cycle(runtime);
            context.assertTrue(used(runtime) == 0 && target.getStack(0).getCount() == 1 && source.getStack(0).getCount() == 6
                            && ((FactoryNodeEntity) world.getBlockEntity(consumer)).getStack(0).getCount() == 1
                            && energy(world, generator) == 980,
                    "Cached network lost its dynamic power source or failed to reserve one paid held item");
            session.configure(consumer, node -> node.readyAt = 0); runtime.beginTick(finished + 3); session.cycle(runtime);
            context.assertTrue(used(runtime) == 0 && target.getStack(0).getCount() == 2 && energy(world, generator) == 980,
                    "Inserter delivery spent energy a second time");
            context.complete();
        } finally { remove(world, positions); remove(world, List.of(consumer.west(), consumer.east(), generator.east())); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void breakingBridgeBetweenPartialScansInvalidatesProgressBeforeAnyEnergyLeaves(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos consumer = SettlementFixture.prepare(context);
        var positions = new ArrayList<BlockPos>();
        BlockPos generator = network(world, consumer, positions);
        var source = barrel(world, consumer.west()); var target = barrel(world, consumer.east());
        source.setStack(0, new ItemStack(Items.IRON_INGOT, 8));
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        try (var session = FactorySession.open(world, path(context, "topology-change"))) {
            session.track(consumer); runtime.beginTick(1); session.cycle(runtime);
            context.assertTrue(used(runtime) == 64 && target.isEmpty(), "Expected an unfinished 80-node observation");
            world.setBlockState(consumer.up(), Blocks.AIR.getDefaultState());
            runtime.beginTick(2); session.cycle(runtime);
            context.assertTrue(used(runtime) == 1 && target.isEmpty() && source.getStack(0).getCount() == 8
                            && energy(world, generator) == 1_000,
                    "Power crossed a bridge removed after partial discovery");
            place(world, consumer.up(), "power_pole");
            runtime.beginTick(3); session.cycle(runtime);
            context.assertTrue(used(runtime) == 64 && target.isEmpty() && energy(world, generator) == 1_000,
                    "Reconnected topology reused an incomplete or stale source list");
            awaitTransfer(context, session, runtime, 4, source, target, world, generator, consumer);
            context.complete();
        } finally { remove(world, positions); remove(world, List.of(consumer.west(), consumer.east())); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void topologyMetadataStaysBoundedAndUnloadedDiscoveriesDoNotRequestChunks(TestContext context) {
        var world = context.getWorld(); SettlementFixture.prepare(context);
        var positions = new ArrayList<BlockPos>();
        for (int i = 0; i < 100; i++) {
            var pos = context.getAbsolutePos(new BlockPos(5 + (i % 10) * 3, 2, 5 + (i / 10) * 3));
            place(world, pos, "factory_generator"); positions.add(pos);
        }
        try {
            var network = new FactoryPowerNetwork();
            var runtime = new PerformanceRuntime(PerformanceConfig.low());
            for (int i = 0; i < positions.size(); i++) {
                runtime.beginTick(i); var sources = network.discover(world, positions.get(i), runtime);
                context.assertTrue(sources != null && sources.equals(List.of(positions.get(i))) && used(runtime) == 1,
                        "Independent one-node power component did not complete within its exact discovery cost");
                boolean immutable = false;
                try { sources.add(positions.get(i)); } catch (UnsupportedOperationException expected) { immutable = true; }
                context.assertTrue(immutable, "Power discovery exposed a mutable cached source list");
                bounds(context, network);
            }
            context.assertTrue(network.cachedCount() == FactoryPowerNetwork.MAX_CACHED,
                    "Completed component cache did not enforce its 64-entry bound");
            for (int i = 0; i < 100; i++) {
                BlockPos unknown = new BlockPos(-20_000_000 + i * 32, 64, 20_000_000);
                context.assertTrue(!world.isChunkLoaded(unknown), "Expected an unloaded remote power frontier");
                runtime.beginTick(100 + i);
                context.assertTrue(network.discover(world, unknown, runtime) == null && !world.isChunkLoaded(unknown),
                        "Power discovery requested an unloaded chunk or invented a complete network");
                bounds(context, network);
            }
            context.assertTrue(network.pendingCount() == FactoryPowerNetwork.MAX_PENDING,
                    "Suspended discovery metadata did not remain within its finite admission bound");
            context.complete();
        } finally { remove(world, positions); }
    }

    private static void bounds(TestContext context, FactoryPowerNetwork network) {
        context.assertTrue(network.pendingCount() <= FactoryPowerNetwork.MAX_PENDING
                        && network.cachedCount() <= FactoryPowerNetwork.MAX_CACHED
                        && network.aliasCount() <= FactoryPowerNetwork.MAX_ALIASES,
                "Factory topology metadata exceeded its configured hard bounds");
    }
    private static int awaitTransfer(TestContext context, FactorySession session, PerformanceRuntime runtime, int firstTick,
                                     Inventory source, Inventory target, ServerWorld world, BlockPos generator, BlockPos consumer) throws Exception {
        // A pole now probes at most 36 range cells in addition to its conductor visit. The finite 128-node component
        // therefore needs at most 75 fresh low-budget slices, rather than the old adjacency-only 64+16 visits.
        for (int tick = firstTick; tick < firstTick + 80; tick++) {
            runtime.beginTick(tick); session.cycle(runtime);
            context.assertTrue(used(runtime) <= 64, "Resumed pole rays bypassed the low structure budget");
            if (source.getStack(0).getCount() == 7) {
                context.assertTrue(target.isEmpty() && ((FactoryNodeEntity) world.getBlockEntity(consumer)).getStack(0).getCount() == 1 && energy(world, generator) == 990,
                        "Complete power topology did not reserve exactly one paid item in the inserter hand");
                session.configure(consumer, node -> node.readyAt = 0); runtime.beginTick(tick + 1); session.cycle(runtime);
                context.assertTrue(target.getStack(0).getCount() == 1 && ((FactoryNodeEntity) world.getBlockEntity(consumer)).getStack(0).isEmpty() && energy(world, generator) == 990,
                        "Paid hand delivery lost cargo or billed energy again");
                return tick + 1;
            }
            context.assertTrue(source.getStack(0).getCount() == 8 && energy(world, generator) == 1000,
                    "Partial pole discovery moved items or spent source energy");
        }
        throw new IllegalStateException("Bounded power-pole discovery never completed its saved cursors");
    }
    private static BlockPos network(ServerWorld world, BlockPos consumer, List<BlockPos> positions) {
        place(world, consumer, "inserter"); positions.add(consumer);
        BlockPos generator = null;
        for (int i = 0; i < 79; i++) {
            BlockPos pos = consumer.add(i % 4, 1 + i / 16, i / 4 % 4);
            place(world, pos, i == 78 ? "factory_generator" : "power_pole"); positions.add(pos);
            if (i == 78) generator = pos;
        }
        var entity = (FactoryNodeEntity) world.getBlockEntity(generator);
        var state = entity.snapshot(); state.energy = 1_000; entity.restore(state); return generator;
    }
    private static BarrelBlockEntity barrel(ServerWorld world, BlockPos pos) {
        world.setBlockState(pos, Blocks.BARREL.getDefaultState()); return (BarrelBlockEntity) world.getBlockEntity(pos);
    }
    private static int energy(ServerWorld world, BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot().energy; }
    private static int used(PerformanceRuntime runtime) { return runtime.budget().used().get(TickBudget.Kind.STRUCTURE_NODE); }
    private static void place(ServerWorld world, BlockPos pos, String kind) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST));
    }
    private static void remove(ServerWorld world, List<BlockPos> positions) {
        for (BlockPos pos : positions) {
            if (world.getBlockEntity(pos) instanceof Inventory inventory) inventory.clear();
            world.setBlockState(pos, Blocks.AIR.getDefaultState());
        }
    }
    private static Path path(TestContext context, String name) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT)
                .resolve("genesis/factory-power-gametest/" + name + "-" + UUID.randomUUID() + ".json");
    }
}
