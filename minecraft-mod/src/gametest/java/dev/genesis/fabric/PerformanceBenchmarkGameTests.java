package dev.genesis.fabric;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.industry.IndustrySession;
import dev.genesis.fabric.live.LiveResourceIndex;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceMonitor;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Set;

/** Reproducible bounded workloads, not a claimed FPS benchmark or low-end hardware emulation. */
public final class PerformanceBenchmarkGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void oneThousandIdleMachinesAndResourceDiscoveryHaveFiniteWorkInBothProfiles(TestContext context) throws IOException {
        var world = context.getWorld();
        BlockPos anchor = SettlementFixture.prepare(context);
        var positions = new ArrayList<BlockPos>();
        var root = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/performance-benchmark");
        Files.createDirectories(root);
        JsonObject report = new JsonObject();
        report.addProperty("scope", "Server-thread Genesis idle industry cycles plus live discovery; no rendering, native entity ticks, or active WAL I/O");
        report.addProperty("idleMachines", 1000);
        report.addProperty("measuredCyclesPerProfile", 600);
        report.addProperty("warmupCyclesPerProfile", 40);
        report.addProperty("jvm", System.getProperty("java.version"));
        report.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory());
        report.addProperty("availableProcessors", Runtime.getRuntime().availableProcessors());
        report.addProperty("heapMeasurement", "JVM used heap before/after; includes other server allocations and GC, not retained-size attribution or process RSS");
        JsonArray profiles = new JsonArray();
        report.add("profiles", profiles);
        IndustrySession session = null;
        try {
            // These have no adjacent barrels: each queue visit checks a real idle machine and stops.
            for (int i = 0; i < 1000; i++) {
                BlockPos pos = context.getAbsolutePos(new BlockPos(2 + i % 32, 2, 2 + i / 32));
                world.setBlockState(pos, IndustryContent.ELECTRIC_FURNACE.getDefaultState());
                positions.add(pos);
            }
            session = IndustrySession.open(world, Files.createTempDirectory(root, "run-").resolve("industry.json"));
            for (BlockPos pos : positions) session.track(pos, true);
            for (PerformanceConfig config : java.util.List.of(PerformanceConfig.low(), PerformanceConfig.balanced())) {
                var runtime = new PerformanceRuntime(config);
                var scan = new LiveResourceIndex(); scan.configure(world, Set.of(anchor));
                var monitor = new PerformanceMonitor(600);
                long heapBefore = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
                long scans = 0, attempts = 0;
                for (int tick = 0; tick < 640; tick++) {
                    runtime.beginTick(tick);
                    var token = monitor.start();
                    session.cycle(runtime);
                    int cells = scan.advance(runtime.budget());
                    if (tick >= 40) {
                        monitor.end(token);
                        scans += cells;
                        attempts += runtime.budget().used().get(TickBudget.Kind.MACHINE_OPERATION);
                    }
                    context.assertTrue(runtime.budget().used().get(TickBudget.Kind.MACHINE_OPERATION) <= config.machineOperationsPerTick(),
                            "Industry exceeded machine-operation cap");
                    context.assertTrue(cells <= config.scanCellsPerTick(), "Resource discovery exceeded scan cap");
                }
                context.assertTrue(scan.firstPassComplete(), "Low-budget scan did not make progress");
                context.assertTrue(session.queued() == 1000 && session.operations() == 0,
                        "Idle workload mutated resources or lost tracked machines");
                var profile = new JsonObject();
                profile.addProperty("profile", config.profile());
                profile.addProperty("primaryScanCells", scans);
                profile.addProperty("machineQueueVisits", attempts);
                profile.addProperty("queuedMachines", session.queued());
                profile.addProperty("heapUsedBeforeBytes", heapBefore);
                profile.addProperty("heapUsedAfterBytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
                profile.add("timings", new GsonBuilder().create().toJsonTree(monitor.snapshot()));
                profiles.add(profile);
            }
            Files.writeString(root.resolve("results.json"), new GsonBuilder().setPrettyPrinting().create().toJson(report) + "\n");
        } finally {
            if (session != null) session.close();
            for (BlockPos pos : positions) world.setBlockState(pos, Blocks.AIR.getDefaultState());
        }
        context.complete();
    }
}
