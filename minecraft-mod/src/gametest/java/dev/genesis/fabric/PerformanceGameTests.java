package dev.genesis.fabric;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.fabric.live.LiveResourceIndex;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import java.util.Set;

public final class PerformanceGameTests implements FabricGameTest {
    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 100)
    public void runtimeSliceSharesTelemetryAndCannotResetItsParentAllowance(TestContext context) {
        var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(12);
        var slice = runtime.boundedSlice(java.util.Map.of(TickBudget.Kind.PATH_PROBE, 1));
        context.assertTrue(slice.config() == runtime.config() && slice.isServerShared() == runtime.isServerShared(), "Slice changed profile or host clock ownership");
        context.assertTrue(slice.budget().tryAcquire(TickBudget.Kind.PATH_PROBE), "Slice did not admit its first path");
        slice.beginTick(12);
        context.assertTrue(!slice.budget().tryAcquire(TickBudget.Kind.PATH_PROBE) && runtime.budget().remaining(TickBudget.Kind.PATH_PROBE) == 3,
                "Repeated same-tick slice reset its allowance or bypassed the root budget");
        slice.backlog("slice_test", 2);
        context.assertTrue(runtime.backlogs().get("slice_test") == 2 && slice.monitor("slice_test") == runtime.monitor("slice_test"), "Slice telemetry is detached from the parent");
        runtime.beginTick(13);
        context.assertTrue(slice.budget().remaining(TickBudget.Kind.PATH_PROBE) == 1 && slice.budget().tryAcquire(TickBudget.Kind.PATH_PROBE)
                && runtime.budget().remaining(TickBudget.Kind.PATH_PROBE) == 3, "Cached slice failed to renew on the actual next root tick");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void denseCandidateBatchesEventuallyReachLaterResources(TestContext context) {
        var origin = SettlementFixture.prepare(context);
        var excluded = new java.util.HashSet<net.minecraft.util.math.BlockPos>();
        for (int x = 14; x <= 33; x++) for (int z = 14; z <= 33; z++) {
            SettlementFixture.berries(context, x, z);
            excluded.add(context.getAbsolutePos(new net.minecraft.util.math.BlockPos(x, 1, z)));
        }
        var wanted = context.getAbsolutePos(new net.minecraft.util.math.BlockPos(33, 1, 33));
        excluded.remove(wanted);
        var index = new LiveResourceIndex(); index.configure(context.getWorld(), Set.of(origin));
        var budget = PerformanceConfig.low().createBudget();
        for (int tick = 0; tick < 60; tick++) { budget.reset(); index.advance(budget); }
        try (var ignored = index.activate()) {
            context.assertTrue(LiveEcology.findBerries(context.getWorld(), origin, 24, excluded).isEmpty(),
                    "First candidate batch unexpectedly evaluated beyond its cap");
            context.assertTrue(LiveEcology.findBerries(context.getWorld(), origin, 24, excluded).orElseThrow().equals(wanted),
                    "Candidate truncation permanently starved a later resource instead of resuming");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void incrementalDiscoveryFinishesUnderLowBudgetAndRechecksChangedResources(TestContext context) {
        var origin = SettlementFixture.prepare(context);
        SettlementFixture.berries(context, 29, 29);
        var berry = context.getAbsolutePos(new net.minecraft.util.math.BlockPos(29, 1, 29));
        var index = new LiveResourceIndex();
        index.configure(context.getWorld(), Set.of(origin));
        var budget = PerformanceConfig.low().createBudget();
        try (var ignored = index.activate()) {
            for (int tick = 0; tick < 60; tick++) {
                budget.reset();
                context.assertTrue(index.advance(budget) == 1024, "Low scan exceeded or ignored configured cap");
                context.assertTrue(budget.used().get(TickBudget.Kind.SCAN_CELL) == 1024, "Scan work escaped budget accounting");
            }
            context.assertTrue(index.firstPassComplete(), "Cursor failed to finish discovery across tick budgets");
            context.assertTrue(LiveEcology.findBerries(context.getWorld(), origin, 24, Set.of()).orElseThrow().equals(berry),
                    "Incremental search reported false absence after completing the region");
            context.getWorld().setBlockState(berry, Blocks.AIR.getDefaultState());
            context.assertTrue(LiveEcology.findBerries(context.getWorld(), origin, 24, Set.of()).isEmpty(),
                    "Cached berry was accepted after the actual block was removed");
        }
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 100)
    public void observationDoesNotLoadChunksAndSharedTickBudgetDoesNotResetForSecondSubsystem(TestContext context) {
        var far = context.getAbsolutePos(net.minecraft.util.math.BlockPos.ORIGIN).add(100_000, 0, 100_000);
        context.assertTrue(!context.getWorld().isChunkLoaded(far), "Fixture unexpectedly loaded remote chunk");
        var index = new LiveResourceIndex();
        index.configure(context.getWorld(), Set.of(far));
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        runtime.beginTick(1);
        context.assertTrue(runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION, 4), "Initial machine budget unavailable");
        runtime.beginTick(1);
        context.assertTrue(!runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION), "Second subsystem reset shared budget");
        for (int tick = 2; tick < 64; tick++) { runtime.beginTick(tick); index.advance(runtime.budget()); }
        context.assertTrue(!context.getWorld().isChunkLoaded(far), "Incremental discovery forced a remote chunk to load");
        context.assertTrue(index.firstPassComplete(), "Unloaded cells starved the scan cursor");
        context.complete();
    }
}
