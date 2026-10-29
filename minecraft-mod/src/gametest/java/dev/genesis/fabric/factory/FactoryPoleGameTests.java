package dev.genesis.fabric.factory;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import java.util.ArrayList;
import java.util.UUID;

public final class FactoryPoleGameTests implements FabricGameTest {
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void sixBlockInsulatedPoleSpanResumesAndRemovedEndpointCannotLeakEnergy(TestContext context) throws Exception {
        var world = context.getWorld(); var consumer = context.getAbsolutePos(new BlockPos(12, 3, 16));
        BlockPos near = consumer.east(), far = near.east(6), generator = far.east(); var placed = new ArrayList<BlockPos>();
        try {
            for (var pos : java.util.List.of(consumer, near, far, generator)) {
                String kind = pos.equals(consumer) ? "assembler" : pos.equals(generator) ? "factory_generator" : "power_pole";
                world.setBlockState(pos, FactoryContent.block(kind).getDefaultState()); placed.add(pos);
            }
            world.setBlockState(near.east(3), Blocks.STONE.getDefaultState()); placed.add(near.east(3));
            var entity = (FactoryNodeEntity) world.getBlockEntity(generator); var state = entity.snapshot(); state.energy = 100; entity.restore(state);
            var runtime = new PerformanceRuntime(PerformanceConfig.low());
            try (var session = FactorySession.open(world, world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/pole-tests/" + UUID.randomUUID() + ".json"))) {
                runtime.beginTick(1); var partial = session.new Batch(runtime);
                context.assertTrue(!partial.spendEnergy(consumer, 10) && runtime.budget().used().get(TickBudget.Kind.STRUCTURE_NODE) == 64,
                        "Long pole rays did not preserve a budget-limited discovery"); partial.commit();
                context.assertTrue(entity.snapshot().energy == 100, "Partial remote network charged a source");
                world.setBlockState(far, Blocks.AIR.getDefaultState());
                runtime.beginTick(2); var disconnected = session.new Batch(runtime);
                context.assertTrue(!disconnected.spendEnergy(consumer, 10), "Removing a pole during partial discovery retained its old distant energy source"); disconnected.commit();
                context.assertTrue(entity.snapshot().energy == 100, "Disconnected pole span leaked energy");
                world.setBlockState(far, FactoryContent.block("power_pole").getDefaultState());
                boolean paid = false;
                for (int tick = 3; tick < 12; tick++) {
                    runtime.beginTick(tick); var batch = session.new Batch(runtime); paid = batch.spendEnergy(consumer, 10); batch.commit();
                    context.assertTrue(runtime.budget().used().get(TickBudget.Kind.STRUCTURE_NODE) <= 64, "Resumed pole ray bypassed shared budget");
                    if (paid) break;
                    context.assertTrue(entity.snapshot().energy == 100, "Unfinished range search consumed power");
                }
                context.assertTrue(paid && entity.snapshot().energy == 90 && !session.pending(), "Six-block paid pole span did not work through an intermediate solid block");
                world.setBlockState(far, Blocks.AIR.getDefaultState());
                world.setBlockState(far.east(), FactoryContent.block("power_pole").getDefaultState());
                world.setBlockState(far.east(2), FactoryContent.block("factory_generator").getDefaultState()); placed.add(far.east(2));
                var beyond = (FactoryNodeEntity) world.getBlockEntity(far.east(2)); state = beyond.snapshot(); state.energy = 100; beyond.restore(state);
                runtime.beginTick(20); var tooFar = session.new Batch(runtime);
                context.assertTrue(!tooFar.spendEnergy(consumer, 10) && beyond.snapshot().energy == 100, "Power bridged seven blocks beyond the declared pole reach");
            }
            context.complete();
        } finally { for (var pos : placed) { if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); } }
    }
}
