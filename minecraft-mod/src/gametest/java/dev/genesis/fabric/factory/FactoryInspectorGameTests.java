package dev.genesis.fabric.factory;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import java.util.UUID;

public final class FactoryInspectorGameTests implements FabricGameTest {
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void exactCraftDiagnosisIsReadOnlyAndUsesRealModuleCostAndOutputSpace(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = context.getAbsolutePos(new BlockPos(16, 2, 16)); var source = pos.west();
        world.setBlockState(pos, FactoryContent.block("assembler").getDefaultState());
        world.setBlockState(source, FactoryContent.block("factory_generator").getDefaultState());
        var entity = (FactoryNodeEntity) world.getBlockEntity(pos); var generator = (FactoryNodeEntity) world.getBlockEntity(source);
        try (var session = FactorySession.open(world, world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/inspector-tests/" + UUID.randomUUID() + ".json"))) {
            var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(1);
            expect(context, session, pos, runtime, "recipe_missing");
            var node = entity.snapshot(); node.recipe = "genesis:circuit"; entity.restore(node);
            expect(context, session, pos, runtime, "research_missing");
            node.recipe = "genesis:iron_plate"; entity.restore(node); expect(context, session, pos, runtime, "ingredient_missing");
            node.items.set(0, new ItemStack(Items.IRON_INGOT));
            for (int i = 9; i < 18; i++) node.items.set(i, new ItemStack(Items.COBBLESTONE, 64));
            entity.restore(node); expect(context, session, pos, runtime, "output_full");
            node.items.set(9, ItemStack.EMPTY); entity.restore(node); expect(context, session, pos, runtime, "job_ready_to_start");
            node.items.set(18, new ItemStack(Registries.ITEM.get(Identifier.of("genesis:speed_module"))));
            node.job = "craft/genesis:iron_plate/1,0,0"; node.readyAt = 0; entity.restore(node);
            var energy = generator.snapshot(); energy.energy = 124; generator.restore(energy);
            var before = entity.snapshot(); var global = session.snapshot();
            var reading = FactoryInspector.inspect(session, pos, runtime);
            context.assertTrue(reading.reason().equals("energy_missing") && reading.detail().contains("required=125"), "Inspector ignored the real speed-module energy cost: " + reading);
            energy.energy = 125; generator.restore(energy); expect(context, session, pos, runtime, "ready");
            context.assertTrue(before.sameAs(entity.snapshot()) && generator.snapshot().energy == 125 && global.equals(session.snapshot()) && !session.pending(),
                    "Inspection mutated resources, started a job or wrote statistics");
            node.readyAt = world.getTime() + 40; entity.restore(node); expect(context, session, pos, runtime, "processing");
            context.complete();
        } finally { entity.clear(); generator.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); world.setBlockState(source, Blocks.AIR.getDefaultState()); }
    }
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void exhaustedSharedPowerBudgetReportsPendingNotMissingEnergy(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = context.getAbsolutePos(new BlockPos(16, 2, 16));
        world.setBlockState(pos, FactoryContent.block("assembler").getDefaultState()); var entity = (FactoryNodeEntity) world.getBlockEntity(pos);
        try (var session = FactorySession.open(world, world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/inspector-tests/" + UUID.randomUUID() + ".json"))) {
            var node = entity.snapshot(); node.recipe = "genesis:iron_plate"; node.items.set(0, new ItemStack(Items.IRON_INGOT)); node.job = "craft/genesis:iron_plate/0,0,0"; entity.restore(node);
            var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(1);
            runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE, runtime.budget().remaining(TickBudget.Kind.STRUCTURE_NODE));
            expect(context, session, pos, runtime, "power_pending");
            context.assertTrue(runtime.budget().remaining(TickBudget.Kind.STRUCTURE_NODE) == 0 && node.sameAs(entity.snapshot()), "Inspection bypassed the exhausted shared budget");
            runtime.beginTick(2); expect(context, session, pos, runtime, "energy_missing");
            context.complete();
        } finally { entity.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }
    private static void expect(TestContext context, FactorySession session, BlockPos pos, PerformanceRuntime runtime, String reason) {
        var actual = FactoryInspector.inspect(session, pos, runtime); context.assertTrue(actual.reason().equals(reason), "Expected " + reason + "; got " + actual);
    }
}
