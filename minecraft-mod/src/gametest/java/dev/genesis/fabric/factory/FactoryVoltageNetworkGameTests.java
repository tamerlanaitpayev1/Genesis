package dev.genesis.fabric.factory;

import dev.genesis.core.factory.power.VoltageRules;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Real directional topology and cached power checks; every structure stays inside 48x12x48. */
public final class FactoryVoltageNetworkGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void converterOutputIsFrontOnlyAndNeverAliasesItsInputOrBody(TestContext context) {
        var fixture = new Fixture(context); var converter = fixture.at(22, 3, 22);
        try {
            fixture.place(converter, "mv_lv_transformer", Direction.EAST);
            fixture.place(converter.east(), "assembler");
            fixture.place(converter.west(), "mv_cable");
            fixture.place(converter.north(), "mv_cable");
            fixture.energy(converter, 1234);
            var network = new FactoryPowerNetwork();
            context.assertTrue(network.discover(fixture.world, converter.east(), null).equals(List.of(converter))
                            && network.tier(converter.east()) == VoltageRules.Tier.LOW,
                    "The converter's buffered front output was not visible as the sole LV source");
            context.assertTrue(network.discover(fixture.world, converter.west(), null).isEmpty()
                            && network.tier(converter.west()) == VoltageRules.Tier.MEDIUM
                            && network.discover(fixture.world, converter.north(), null).isEmpty(),
                    "Converter output leaked to its rear or lateral MV conductor");
            context.assertTrue(network.discover(fixture.world, converter, null).isEmpty()
                            && network.tier(converter) == null && network.aliasCount() == 3
                            && fixture.energy(converter) == 1234,
                    "Converter body became a shared component alias or observation spent its buffer");
            context.complete();
        } finally { fixture.clear(); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void mixedCableTiersRefusePaidDrainAndRepairRestoresTheUnchangedLegacySource(TestContext context) throws Exception {
        var fixture = new Fixture(context); var consumer = fixture.at(22, 3, 22); var source = consumer.west();
        try {
            fixture.place(consumer, "assembler"); fixture.place(source, "factory_generator");
            fixture.place(consumer.east(), "mv_cable"); fixture.energy(source, 1000);
            var network = new FactoryPowerNetwork();
            context.assertTrue(network.discover(fixture.world, consumer, null) == null
                            && network.status(consumer).equals("voltage_mismatch") && network.tier(consumer) == null,
                    "LV machines and MV cable were accepted as one compatible component");
            try (var session = FactorySession.open(fixture.world, fixture.world.getServer().getSavePath(WorldSavePath.ROOT)
                    .resolve("genesis/voltage-network-tests/" + UUID.randomUUID() + ".json"))) {
                var batch = session.new Batch(null);
                context.assertTrue(!batch.spendEnergy(consumer, 100), "Mixed-voltage component authorized resource payment");
                batch.commit();
            }
            context.assertTrue(fixture.energy(source) == 1000, "Voltage protection consumed source energy");
            fixture.world.setBlockState(consumer.east(), Blocks.AIR.getDefaultState());
            context.assertTrue(network.discover(fixture.world, consumer, null).equals(List.of(source))
                            && network.status(consumer).equals("complete") && network.tier(consumer) == VoltageRules.Tier.LOW,
                    "Removing incompatible wiring did not invalidate the cached protection result");
            context.complete();
        } finally { fixture.clear(); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void wrongConverterOutputTierIsProtectedEvenWithoutAnOrdinaryGenerator(TestContext context) {
        var fixture = new Fixture(context); var converter = fixture.at(22, 3, 22);
        try {
            fixture.place(converter, "mv_hv_transformer", Direction.EAST);
            fixture.place(converter.east(), "mv_cable"); fixture.energy(converter, 3920);
            var network = new FactoryPowerNetwork();
            context.assertTrue(network.discover(fixture.world, converter.east(), null) == null
                            && network.status(converter.east()).equals("voltage_mismatch")
                            && fixture.energy(converter) == 3920,
                    "A front HV output was treated as an MV source or its buffered energy was lost");
            fixture.place(converter.east(), "hv_cable");
            context.assertTrue(network.discover(fixture.world, converter.east(), null).equals(List.of(converter))
                            && network.tier(converter.east()) == VoltageRules.Tier.HIGH,
                    "Replacing the wire with the correct tier did not restore the isolated output");
            context.complete();
        } finally { fixture.clear(); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void rotatingTheSameConverterInvalidatesItsCachedPortWithoutReplacingInventory(TestContext context) {
        var fixture = new Fixture(context); var converter = fixture.at(22, 3, 22);
        try {
            fixture.place(converter, "mv_lv_transformer", Direction.EAST);
            fixture.place(converter.east(), "assembler"); fixture.place(converter.west(), "assembler");
            fixture.energy(converter, 777);
            var entity = (FactoryNodeEntity) fixture.world.getBlockEntity(converter);
            String identity = entity.snapshot().identity;
            var network = new FactoryPowerNetwork();
            context.assertTrue(network.discover(fixture.world, converter.east(), null).equals(List.of(converter))
                            && network.discover(fixture.world, converter.west(), null).isEmpty(), "Initial converter direction is wrong");
            fixture.world.setBlockState(converter, fixture.world.getBlockState(converter).with(FactoryNodeBlock.FACING, Direction.WEST));
            context.assertTrue(network.discover(fixture.world, converter.east(), null).isEmpty()
                            && network.discover(fixture.world, converter.west(), null).equals(List.of(converter))
                            && entity == fixture.world.getBlockEntity(converter) && identity.equals(entity.snapshot().identity)
                            && fixture.energy(converter) == 777,
                    "Same-block rotation retained a stale cached front or replaced the paid buffer identity");
            context.complete();
        } finally { fixture.clear(); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void frontEndpointIsDiscoveredAfterAnEarlierRearEncounterAndRedstoneStopsItImmediately(TestContext context) {
        var fixture = new Fixture(context); var converter = fixture.at(22, 3, 22);
        try {
            fixture.place(converter, "lv_mv_transformer", Direction.EAST);
            for (var pos : List.of(converter.west(), converter.west().north(), converter.north(), converter.east().north(), converter.east()))
                fixture.place(pos, "mv_cable");
            fixture.energy(converter, 980);
            var network = new FactoryPowerNetwork();
            var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(1);
            context.assertTrue(network.discover(fixture.world, converter.west(), runtime).equals(List.of(converter))
                            && used(runtime) == 6 && network.aliasCount() == 5,
                    "An early rear encounter hid the later front source, or the endpoint was counted/aliased twice");
            fixture.world.setBlockState(converter.up(), Blocks.REDSTONE_BLOCK.getDefaultState()); fixture.placed.add(converter.up());
            runtime.beginTick(2);
            context.assertTrue(network.discover(fixture.world, converter.west(), runtime).isEmpty() && used(runtime) == 0,
                    "Cached converter output ignored its current redstone stop");
            fixture.world.setBlockState(converter.up(), Blocks.AIR.getDefaultState()); runtime.beginTick(3);
            context.assertTrue(network.discover(fixture.world, converter.west(), runtime).equals(List.of(converter))
                            && used(runtime) == 0 && fixture.energy(converter) == 980,
                    "Removing redstone did not restore the cached source without changing its energy");
            context.complete();
        } finally { fixture.clear(); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void converterEndpointsShareThe128NodeCapAndLowBudgetDiscoveryResumesWithoutPayment(TestContext context) {
        var fixture = new Fixture(context); var origin = fixture.at(12, 3, 12); var converter = origin.west();
        try {
            for (int i = 0; i < 127; i++) fixture.place(origin.add(i % 16, 0, i / 16), "mv_cable");
            fixture.place(converter, "lv_mv_transformer", Direction.EAST); fixture.energy(converter, 980);
            var network = new FactoryPowerNetwork(); var runtime = new PerformanceRuntime(PerformanceConfig.low());
            runtime.beginTick(1);
            context.assertTrue(network.discover(fixture.world, origin, runtime) == null && used(runtime) == 64,
                    "A 128-node component was authorized before its low-budget discovery finished");
            List<BlockPos> sources = null;
            for (int tick = 2; tick <= 5 && sources == null; tick++) {
                runtime.beginTick(tick); sources = network.discover(fixture.world, origin, runtime);
                context.assertTrue(used(runtime) <= 64 && fixture.energy(converter) == 980,
                        "Partial discovery exceeded its budget or consumed transformer output");
            }
            context.assertTrue(List.of(converter).equals(sources) && network.aliasCount() == 127
                            && network.tier(origin) == VoltageRules.Tier.MEDIUM,
                    "The 127 conductors plus one isolated endpoint did not finish as a bounded component");
            fixture.place(converter.south(), "lv_mv_transformer", Direction.EAST);
            context.assertTrue(network.discover(fixture.world, origin, null) == null
                            && network.status(origin).equals("oversized") && network.tier(origin) == null
                            && network.aliasCount() <= FactoryPowerNetwork.MAX_ALIASES,
                    "A second endpoint bypassed the strict 128-relevant-node cap");
            context.complete();
        } finally { fixture.clear(); }
    }

    private static int used(PerformanceRuntime runtime) { return runtime.budget().used().get(TickBudget.Kind.STRUCTURE_NODE); }
    private static final class Fixture {
        final TestContext context;
        final ServerWorld world;
        final List<BlockPos> placed = new ArrayList<>();
        Fixture(TestContext context) { this.context = context; world = context.getWorld(); }
        BlockPos at(int x, int y, int z) { return context.getAbsolutePos(new BlockPos(x, y, z)); }
        void place(BlockPos pos, String kind) { place(pos, kind, Direction.NORTH); }
        void place(BlockPos pos, String kind, Direction facing) {
            world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, facing));
            if (!placed.contains(pos)) placed.add(pos);
        }
        void energy(BlockPos pos, int value) {
            var entity = (FactoryNodeEntity) world.getBlockEntity(pos); var state = entity.snapshot(); state.energy = value; entity.restore(state);
        }
        int energy(BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot().energy; }
        void clear() {
            for (var pos : placed) {
                if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear();
                world.setBlockState(pos, Blocks.AIR.getDefaultState());
            }
        }
    }
}
