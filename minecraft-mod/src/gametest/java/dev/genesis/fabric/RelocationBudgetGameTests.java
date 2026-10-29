package dev.genesis.fabric;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveRelocationPlanner;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

public final class RelocationBudgetGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void operatorCanCheckTenResidentsWithoutResettingTheLiveLowBudget(TestContext context) throws IOException {
        BlockPos source = prepare(context);
        var colony = LiveSettlement.create(context.getWorld(), source, 10, journal(context, "operator"));
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        colony.setPerformanceRuntime(runtime);
        colony.tick(); // Spawn and ground the paused cohort.
        context.runAtTick(5, () -> {
            try {
                context.assertTrue(runtime.budget().tryAcquire(TickBudget.Kind.PATH_PROBE, 4), "Fixture did not start with full budget");
                colony.relocate(source.add(0, 0, 16));
                context.assertTrue(!colony.snapshot().get("relocation").isJsonNull(), "Operator plan rejected the ninth or tenth resident");
                context.assertTrue(runtime.budget().remaining(TickBudget.Kind.PATH_PROBE) == 0,
                        "Operator planning reset or borrowed the live controller budget");
                colony.close(); context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void lowBudgetChecksResumeAtTheNextResidentAndExpireAfterTwoHundredTicks(TestContext context) throws IOException {
        BlockPos source = prepare(context), target = source.add(0, 0, 16);
        var colony = LiveSettlement.create(context.getWorld(), source, 10, journal(context, "resume"));
        colony.tick();
        context.runAtTick(5, () -> {
            try {
                var cache = new LiveRelocationPlanner.PlanningCache();
                var budget = PerformanceConfig.low().createBudget();
                expectPending(context, colony, source, target, cache, budget, 1);
                context.assertTrue(cache.rememberedRoutes() == 4, "First slice did not remember four successful resident routes");
                budget.reset();
                expectPending(context, colony, source, target, cache, budget, 202);
                context.assertTrue(cache.rememberedRoutes() == 4, "Expired route observations survived beyond 200 ticks");
                budget.reset();
                expectPending(context, colony, source, target, cache, budget, 203);
                context.assertTrue(cache.rememberedRoutes() == 8, "Second slice restarted at resident one instead of progressing");
                budget.reset();
                var plan = LiveRelocationPlanner.plan(context.getWorld(), source, target, 10, false, Set.of(source),
                        colony.residents(), cache, budget, 204);
                context.assertTrue(plan.target().equals(target), "Third slice did not finish the full ten-resident plan");
                context.assertTrue(budget.used().get(TickBudget.Kind.PATH_PROBE) == 2, "Completed plan recalculated cached paths");
                context.assertTrue(cache.rememberedRoutes() == 0, "Completed planning retained obsolete route cache");
                colony.close(); context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1300)
    public void automaticTenResidentRelocationContinuesPendingChecksUnderLowBudget(TestContext context) throws IOException {
        BlockPos source = prepare(context);
        var colony = LiveSettlement.create(context.getWorld(), source, 10, journal(context, "automatic"));
        var runtime = new PerformanceRuntime(PerformanceConfig.low()); colony.setPerformanceRuntime(runtime);
        var first = colony.snapshot().getAsJsonArray("shelterBlocks").get(0).getAsJsonObject();
        BlockPos occupied = new BlockPos(first.get("x").getAsInt(), first.get("y").getAsInt(), first.get("z").getAsInt());
        context.getWorld().setBlockState(occupied, Blocks.STONE.getDefaultState());
        colony.setPaused(false);
        boolean[] done = {false}, pendingSeen = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                context.assertTrue(runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4,
                        "Automatic relocation bypassed the live low path budget");
                var state = colony.snapshot();
                pendingSeen[0] |= colony.status().contains("Relocation route checks pending");
                if (state.get("relocation").isJsonNull()) return;
                context.assertTrue(state.get("tick").getAsLong() >= 600, "Automatic move skipped the grace period");
                context.assertTrue(pendingSeen[0], "Ten-resident low plan never exercised pending continuation");
                context.assertTrue(state.getAsJsonArray("residents").size() == 10, "Budget changed the population");
                context.assertTrue(context.getWorld().getBlockState(occupied).isOf(Blocks.STONE), "Planning modified old terrain");
                colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(1200, () -> context.assertTrue(done[0], "Automatic budgeted planning stalled: " + colony.status()));
    }

    private static void expectPending(TestContext context, LiveSettlement colony, BlockPos source, BlockPos target,
                                      LiveRelocationPlanner.PlanningCache cache, TickBudget budget, long tick) {
        boolean pending = false;
        try {
            LiveRelocationPlanner.plan(context.getWorld(), source, target, 10, false, Set.of(source), colony.residents(), cache, budget, tick);
        } catch (LiveRelocationPlanner.PlanningPending expected) { pending = true; }
        context.assertTrue(pending, "Exhausted budget was not reported as pending");
        context.assertTrue(budget.used().get(TickBudget.Kind.PATH_PROBE) == 4, "Path slice exceeded its budget or made no progress");
    }

    private static BlockPos prepare(TestContext context) {
        BlockPos source = SettlementFixture.prepare(context);
        context.getWorld().setBlockState(source, Blocks.BARREL.getDefaultState());
        context.getWorld().setBlockState(source.add(0, -1, -8), Blocks.WATER.getDefaultState());
        context.getWorld().setBlockState(source.add(0, -1, 22), Blocks.WATER.getDefaultState());
        return source;
    }
    private static Path journal(TestContext context, String name) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        return root.resolve("relocation-budget-" + name + "-" + java.util.UUID.randomUUID() + ".json");
    }
}
