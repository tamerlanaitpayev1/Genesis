package dev.genesis.fabric;

import dev.genesis.core.mechanics.MechanicalNetwork;
import dev.genesis.fabric.live.LiveMechanicalNetwork;
import dev.genesis.fabric.live.LiveSawmill;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.Block;
import net.minecraft.block.FluidBlock;
import net.minecraft.block.PillarBlock;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.LinkedHashMap;
import java.util.Map;

/** The pure power budget must match loaded, supported and physically connected vanilla blocks. */
public final class MechanicalNetworkGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void shaftsTurnThroughGearboxAndBranchesShareLoadAndIndependentWaterSources(TestContext context) {
        BlockPos station = SettlementFixture.prepare(context).add(-8, 0, -8);
        var world = context.getWorld();
        world.setBlockState(station, Blocks.STONECUTTER.getDefaultState());
        for (int distance = 1; distance <= 3; distance++) shaft(context, station.east(distance), Direction.Axis.X);
        BlockPos gearbox = station.east(4);
        gearbox(context, gearbox);
        for (int distance = 1; distance <= 3; distance++) shaft(context, gearbox.south(distance), Direction.Axis.Z);
        BlockPos water = gearbox.south(4);
        flow(context, water);

        var single = LiveMechanicalNetwork.inspect(world, station);
        context.assertTrue(single.network().assembled() && single.network().complete() && single.network().powered()
                        && single.network().connected().size() == 8 && single.network().capacity() == 8 && single.network().load() == 4,
                "Power did not reach a remote sawmill through a straight shaft and right-angle gearbox");
        context.assertTrue(single.footprint().contains(water) && single.footprint().contains(water.down())
                        && single.footprint().contains(gearbox) && single.footprint().contains(gearbox.down()),
                "Protected footprint omitted a remote transmission or its water/foundation");

        shaft(context, gearbox.east(), Direction.Axis.X);
        BlockPos second = gearbox.east(2);
        world.setBlockState(second, Blocks.STONECUTTER.getDefaultState());
        var paired = LiveSawmill.inspect(world, station);
        context.assertTrue(paired.powered() && paired.capacity() == 8 && paired.load() == 8 && paired.machines() == 2,
                "Two connected physical consumers must share the same eight-unit source");

        shaft(context, gearbox.north(), Direction.Axis.Z);
        BlockPos third = gearbox.north(2);
        world.setBlockState(third, Blocks.STONECUTTER.getDefaultState());
        var overloaded = LiveMechanicalNetwork.inspect(world, station).network();
        context.assertTrue(overloaded.overloaded() && !overloaded.powered() && overloaded.capacity() == 8 && overloaded.load() == 12,
                "An idle third physical sawmill must still overload the shared drive");

        shaft(context, second.east(), Direction.Axis.X);
        flow(context, second.east(2));
        for (BlockPos consumer : new BlockPos[]{station, second, third}) {
            var balanced = LiveMechanicalNetwork.inspect(world, consumer).network();
            context.assertTrue(balanced.powered() && !balanced.overloaded() && balanced.capacity() == 16
                            && balanced.load() == 12 && balanced.sourceCells().size() == 2 && balanced.machines().size() == 3,
                    "The second physical source must power the same complete component from every consumer");
        }
        context.assertTrue(world.getBlockState(gearbox).isOf(Blocks.STRIPPED_OAK_WOOD)
                        && world.getBlockState(station.east()).get(PillarBlock.AXIS) == Direction.Axis.X
                        && world.getBlockState(water).get(FluidBlock.LEVEL) == 1,
                "Network inspection changed its physical parts or water");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void wrongAxesMissingSupportsAndNonSourcesCannotTransmitOrCreatePower(TestContext context) {
        BlockPos station = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(station, Blocks.STONECUTTER.getDefaultState());
        shaft(context, station.east(), Direction.Axis.X);
        shaft(context, station.east(2), Direction.Axis.X);
        flow(context, station.east(3));
        context.assertTrue(LiveSawmill.inspect(world, station).powered(), "Straight endpoint-drive fixture is not powered");
        shaft(context, station.east(), Direction.Axis.Z);
        var crossed = LiveMechanicalNetwork.inspect(world, station).network();
        context.assertTrue(!crossed.assembled() && !crossed.powered() && crossed.connected().size() == 1,
                "A non-reciprocal shaft axis transmitted across its closed side");
        shaft(context, station.east(), Direction.Axis.X);
        world.setBlockState(station.east(2).down(), Blocks.AIR.getDefaultState());
        context.assertTrue(!LiveSawmill.inspect(world, station).powered(), "A floating shaft continued to transmit power");
        world.setBlockState(station.east(2).down(), Blocks.DIRT.getDefaultState());
        context.assertTrue(LiveSawmill.inspect(world, station).powered(), "Restoring support did not restore a freshly observed network");

        world.setBlockState(station.east(), Blocks.STRIPPED_OAK_WOOD.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
        context.assertTrue(!LiveSawmill.inspect(world, station).powered(), "A sideways decorative wood block was treated as a gearbox");
        gearbox(context, station.east());
        context.assertTrue(LiveSawmill.inspect(world, station).powered(), "A vertical gearbox failed to connect the straight shaft");
        world.setBlockState(station.east(3), Blocks.WATER.getDefaultState());
        var still = LiveSawmill.inspect(world, station);
        context.assertTrue(still.assembled() && still.complete() && !still.powered() && still.capacity() == 0,
                "Source water supplied mechanical energy");
        flow(context, station.east().north());
        context.assertTrue(LiveSawmill.inspect(world, station).capacity() == 0, "A gearbox generated power directly from adjacent water");
        world.setBlockState(station.east(2), Blocks.OAK_LOG.getDefaultState());
        context.assertTrue(LiveMechanicalNetwork.inspect(world, station).network().connected().size() == 2,
                "A vertical natural trunk became a mechanical shaft");

        BlockPos unknown = new BlockPos(750008, 80, 750008);
        context.assertTrue(!world.isChunkLoaded(unknown), "Unknown network fixture is already loaded");
        var absent = LiveMechanicalNetwork.inspect(world, unknown);
        context.assertTrue(!absent.network().complete() && !absent.network().powered() && absent.footprint().isEmpty(),
                "An unloaded network was treated as an observed power source");
        context.assertTrue(!world.isChunkLoaded(unknown), "Mechanical inspection forced an unknown chunk to load");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void RadiusAndNodeBudgetsStopOtherwisePoweredNetworksWithoutTruncatingTheirLoadSilently(TestContext context) {
        SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos station = context.getAbsolutePos(new BlockPos(1, 1, 24));
        world.setBlockState(station, Blocks.STONECUTTER.getDefaultState());
        flow(context, station.west());
        for (int distance = 1; distance <= LiveMechanicalNetwork.RADIUS + 1; distance++) {
            shaft(context, station.east(distance), Direction.Axis.X);
        }
        var distant = LiveMechanicalNetwork.inspect(world, station);
        context.assertTrue(distant.network().capacity() == 8 && distant.network().assembled()
                        && !distant.network().complete() && !distant.network().powered(),
                "A connected open port outside the observation radius was silently ignored");
        context.assertTrue(!distant.footprint().contains(station.east(LiveMechanicalNetwork.RADIUS + 1)),
                "The observed footprint extends beyond its explicit radius");

        BlockPos dense = context.getAbsolutePos(new BlockPos(24, 1, 12));
        for (int dx = -6; dx <= 6; dx++) for (int dz = -6; dz <= 6; dz++) gearbox(context, dense.add(dx, 0, dz));
        world.setBlockState(dense, Blocks.STONECUTTER.getDefaultState());
        shaft(context, dense.east(), Direction.Axis.X);
        flow(context, dense.west());
        var limited = LiveMechanicalNetwork.inspect(world, dense).network();
        context.assertTrue(limited.connected().size() == MechanicalNetwork.MAX_NODES && limited.capacity() == 8
                        && limited.assembled() && !limited.complete() && !limited.powered(),
                "A network larger than 128 parts gained power by dropping unseen consumers from its budget");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void physicalCycleCountsSharedWaterOnceFromEveryConsumer(TestContext context) {
        BlockPos corner = SettlementFixture.prepare(context).add(-4, 0, -4);
        var world = context.getWorld();
        for (int offset = 1; offset <= 3; offset++) {
            shaft(context, corner.east(offset), Direction.Axis.X);
            shaft(context, corner.south(4).east(offset), Direction.Axis.X);
            shaft(context, corner.south(offset), Direction.Axis.Z);
            shaft(context, corner.east(4).south(offset), Direction.Axis.Z);
        }
        for (BlockPos position : new BlockPos[]{corner, corner.east(4), corner.south(4), corner.east(4).south(4),
                corner.south(2), corner.east(4).south(2)}) gearbox(context, position);
        world.setBlockState(corner, Blocks.STONECUTTER.getDefaultState());
        BlockPos water = corner.east(2).south(2);
        shaft(context, water.west(), Direction.Axis.X);
        shaft(context, water.east(), Direction.Axis.X);
        flow(context, water);
        var single = LiveMechanicalNetwork.inspect(world, corner).network();
        context.assertTrue(single.complete() && single.powered() && single.connected().size() == 18
                        && single.sourceCells().size() == 1 && single.capacity() == 8 && single.load() == 4,
                "A physical cycle or two opposite shafts counted the same water block more than once");
        BlockPos second = corner.south(4).east(2);
        world.setBlockState(second, Blocks.STONECUTTER.getDefaultState());
        for (BlockPos consumer : new BlockPos[]{corner, second}) {
            var report = LiveMechanicalNetwork.inspect(world, consumer).network();
            context.assertTrue(report.complete() && report.powered() && report.connected().size() == 18
                            && report.sourceCells().size() == 1 && report.capacity() == 8 && report.load() == 8,
                    "The cyclic component has a different power budget from another consumer");
        }
        world.setBlockState(corner.east(2), Blocks.STONECUTTER.getDefaultState());
        var overloaded = LiveMechanicalNetwork.inspect(world, second).network();
        context.assertTrue(overloaded.complete() && overloaded.overloaded() && !overloaded.powered()
                        && overloaded.capacity() == 8 && overloaded.load() == 12,
                "Shared water bypassed a three-consumer overload in a cyclic physical network");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void loadedPoweredRootStopsAtUnloadedRemoteBranchWithoutLoadingIt(TestContext context) {
        var world = context.getWorld();
        // Loading this one distant fixture chunk is test setup, never adapter behavior. Find the
        // actual loaded frontier because vanilla may also prepare neighboring chunks during setup.
        int chunkZ = 54000;
        world.getChunk(54000, chunkZ);
        int unknownX = 54001;
        while (unknownX < 54009 && world.isChunkLoaded(unknownX, chunkZ)) unknownX++;
        context.assertTrue(unknownX < 54009, "Could not find an unloaded edge beside the fixture chunk");
        BlockPos boundary = new BlockPos(unknownX * 16, 80, chunkZ * 16 + 8);
        BlockPos station = boundary.west(8);
        for (int offset = -1; offset <= 7; offset++) {
            BlockPos position = station.east(offset);
            context.assertTrue(world.isChunkLoaded(position), "Fixture unexpectedly crossed its loaded chunk");
            // Suppress neighbor updates: preparation must not itself probe the unknown open port.
            world.setBlockState(position.down(), Blocks.DIRT.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            world.setBlockState(position, offset == -1 ? Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 1)
                    : offset == 0 ? Blocks.STONECUTTER.getDefaultState()
                    : Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        }
        Map<Long, Boolean> loadedBefore = new LinkedHashMap<>();
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            int x = unknownX + dx, z = chunkZ + dz;
            loadedBefore.put(net.minecraft.util.math.ChunkPos.toLong(x, z), world.isChunkLoaded(x, z));
        }
        context.assertTrue(!world.isChunkLoaded(boundary), "Unknown remote branch was already loaded by fixture setup");
        for (int repetition = 0; repetition < 10; repetition++) {
            var observation = LiveMechanicalNetwork.inspect(world, station);
            var report = observation.network();
            context.assertTrue(report.assembled() && report.capacity() == 8 && report.load() == 4
                            && report.connected().size() == 8 && !report.complete() && !report.powered(),
                    "A locally powered root ignored a connected remote branch in an unloaded chunk");
            context.assertTrue(!observation.footprint().contains(boundary), "Unknown blocks entered the observed footprint");
        }
        loadedBefore.forEach((encoded, loaded) -> {
            var chunk = new net.minecraft.util.math.ChunkPos(encoded);
            context.assertTrue(world.isChunkLoaded(chunk.x, chunk.z) == loaded,
                    "Network inspection changed chunk availability at " + chunk);
        });
        context.complete();
    }

    private static void shaft(TestContext context, BlockPos position, Direction.Axis axis) {
        context.getWorld().setBlockState(position, Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, axis));
    }

    private static void gearbox(TestContext context, BlockPos position) {
        context.getWorld().setBlockState(position, Blocks.STRIPPED_OAK_WOOD.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.Y));
    }

    private static void flow(TestContext context, BlockPos position) {
        context.getWorld().setBlockState(position, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 1));
    }
}
