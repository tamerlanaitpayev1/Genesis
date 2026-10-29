package dev.genesis.fabric;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryNodeBlock;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import dev.genesis.fabric.factory.FactorySession;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceMonitor;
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

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Local measurements include actual synchronous WAL/chunk flushes, not an FPS or hardware guarantee. */
public final class FactoryPerformanceGameTests implements FabricGameTest {
    private static final int IDLE_MACHINES = 1_000;
    private static final int IDLE_WARMUP = 32;
    private static final int IDLE_SAMPLES = 256;
    private static final int ACTIVE_SAMPLES = 30;

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void thousandIdleMachinesAndAnActiveHundredItemLoopRespectBothProfilesAndReportRealFlushTime(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos anchor = SettlementFixture.prepare(context);
        Path root = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-performance");
        Files.createDirectories(root);
        var report = new JsonObject();
        report.addProperty("schemaVersion", 2);
        report.addProperty("workloadId", "factory-bounded-batches-held-arms-1");
        report.addProperty("scope", "Direct FactorySession server-thread batches. Active measurements include inventory encoding, WAL persistence and checked synchronous chunk flushes. No client rendering, native entity ticking or hardware emulation.");
        report.addProperty("measurementUnit", "One synchronous FactorySession.cycle call with a fresh deterministic budget; not one complete Minecraft server tick or a throughput-per-second measurement.");
        report.addProperty("coverageLimit", "Idle queue and a small copper transport loop only; not an all-system factory or megabase benchmark. Does not measure production recipes, mining, rail or vehicle movement, robots, circuits, pollution, defense, equipment, colonists, concurrent dimensions or client rendering.");
        report.addProperty("cpuScope", "Current server-thread CPU only when JVM monitoring is already enabled; chunk worker CPU and I/O wait are not CPU attribution.");
        report.addProperty("heapScope", "JVM heap used before/after includes unrelated server allocations and GC; not retained-size attribution, native memory or process RSS.");
        report.addProperty("jvm", System.getProperty("java.version"));
        report.addProperty("availableProcessors", Runtime.getRuntime().availableProcessors());
        report.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory());
        report.addProperty("idleMachines", IDLE_MACHINES);
        report.addProperty("idleWarmupBatches", IDLE_WARMUP);
        report.addProperty("idleMeasuredBatches", IDLE_SAMPLES);
        report.addProperty("idleConfiguration", "One thousand real assembler block entities, all with no recipe or inventory, processed by the bounded queue.");
        report.addProperty("activeBelts", 8);
        report.addProperty("activeInserters", 3);
        report.addProperty("activeInitialItems", 100);
        report.addProperty("activeInitialEnergy", 32_000);
        report.addProperty("activeInitialDistribution", "36 copper ingots in the provider and one in each of the eight lane cells of each of eight belts; no items are added during measurement");
        report.addProperty("transferCounterScope", "The durable global operations counter: successful internal lane-cell shifts, endpoint transfers, paid inserter pickups and subsequent held-hand deliveries. Pickup and delivery count separately. Not unique items delivered or throughput, and not directly comparable to earlier buffer or pre-held-arm benchmarks.");
        report.addProperty("conservationScope", "Every sample totals copper in every participating inventory, including all three inserter hands, the untracked power source and the vanilla barrel; expected total is exactly 100.");
        report.addProperty("checkedWalBatchScope", "A sampled cycle increased the durable operation counter and returned without a pending journal transaction. The elapsed timer covers the synchronous checkpoint; this field is not a separate filesystem-call counter.");
        report.addProperty("activeMeasuredBatches", ACTIVE_SAMPLES);
        report.addProperty("activeWarmupBatches", 0);
        report.addProperty("inserterTimeFixture", "Before each active sample, only future held-arm deadlines are rebased to current world time. No items, energy or positions are added/removed. Fixture rebasing is excluded from measured batch time and does not simulate real elapsed server ticks. Paid pickup and later delivery still require distinct queue visits.");
        var profiles = new JsonArray(); report.add("profiles", profiles);
        var idlePositions = new ArrayList<BlockPos>();
        try {
            for (int index = 0; index < IDLE_MACHINES; index++) {
                BlockPos pos = context.getAbsolutePos(new BlockPos(2 + index % 32, 2, 2 + index / 32));
                place(world, pos, "assembler", Direction.EAST); idlePositions.add(pos);
            }
            for (PerformanceConfig config : List.of(PerformanceConfig.low(), PerformanceConfig.balanced())) {
                var profile = new JsonObject(); profile.addProperty("profile", config.profile()); profiles.add(profile);
                profile.addProperty("machineOperationsPerTick", config.machineOperationsPerTick());
                profile.addProperty("scanCellsPerTick", config.scanCellsPerTick());
                profile.addProperty("pathProbesPerTick", config.pathProbesPerTick());
                profile.addProperty("structureNodesPerTick", config.structuralNodesPerTick());
                var runtime = new PerformanceRuntime(config);
                var monitor = new PerformanceMonitor(IDLE_SAMPLES);
                long heapBefore = heapUsed();
                long queueVisits = 0;
                try (var session = FactorySession.open(world, freshPath(root, "idle-" + config.profile()))) {
                    for (BlockPos pos : idlePositions) session.track(pos);
                    for (int sample = 0; sample < IDLE_WARMUP + IDLE_SAMPLES; sample++) {
                        runtime.beginTick(sample);
                        var started = monitor.start(); session.cycle(runtime);
                        if (sample >= IDLE_WARMUP) {
                            monitor.end(started);
                            queueVisits += runtime.budget().used().get(TickBudget.Kind.MACHINE_OPERATION);
                        }
                        caps(context, config, runtime);
                    }
                    context.assertTrue(session.queued() == IDLE_MACHINES && session.snapshot().get("operations").getAsLong() == 0
                                    && !session.pending(), "Idle factory workload lost nodes or changed resources");
                }
                var idle = new JsonObject(); idle.addProperty("queueVisits", queueVisits);
                idle.addProperty("heapUsedBeforeBytes", heapBefore); idle.addProperty("heapUsedAfterBytes", heapUsed());
                idle.add("timings", new GsonBuilder().create().toJsonTree(monitor.snapshot())); profile.add("idle", idle);
            }
        } finally { remove(world, idlePositions); }

        for (int index = 0; index < profiles.size(); index++) {
            PerformanceConfig config = index == 0 ? PerformanceConfig.low() : PerformanceConfig.balanced();
            JsonObject profile = profiles.get(index).getAsJsonObject();
            var all = new ArrayList<BlockPos>();
            try {
                var tracked = new ArrayList<BlockPos>();
                BlockPos provider = anchor, requester = anchor.add(2, 0, 2), generator = anchor.add(1, 0, 1);
                BlockPos feed = anchor.east(), retrieve = anchor.add(1, 0, 2), returnItems = anchor.south();
                place(world, provider, "provider_chest", Direction.EAST); all.add(provider);
                place(world, requester, "requester_chest", Direction.EAST); all.add(requester);
                place(world, generator, "factory_generator", Direction.EAST); all.add(generator);
                put(world, provider, 0, new ItemStack(Items.COPPER_INGOT, 36));
                var charged = ((FactoryNodeEntity) world.getBlockEntity(generator)).snapshot(); charged.energy = 32_000;
                ((FactoryNodeEntity) world.getBlockEntity(generator)).restore(charged);
                place(world, feed, "fast_inserter", Direction.EAST); all.add(feed); tracked.add(feed);
                int[][] cells = {{2, 0}, {3, 0}, {4, 0}, {5, 0}, {5, 1}, {5, 2}, {4, 2}, {3, 2}};
                Direction[] directions = {Direction.EAST, Direction.EAST, Direction.EAST, Direction.SOUTH,
                        Direction.SOUTH, Direction.WEST, Direction.WEST, Direction.WEST};
                for (int belt = 0; belt < cells.length; belt++) {
                    BlockPos pos = anchor.add(cells[belt][0], 0, cells[belt][1]);
                    place(world, pos, "express_belt", directions[belt]); all.add(pos); tracked.add(pos);
                    for (int cell = 0; cell < 8; cell++) put(world, pos, cell, new ItemStack(Items.COPPER_INGOT));
                }
                place(world, retrieve, "fast_inserter", Direction.WEST); all.add(retrieve); tracked.add(retrieve);
                place(world, returnItems, "fast_inserter", Direction.NORTH); all.add(returnItems); tracked.add(returnItems);
                tracked.add(provider); tracked.add(requester);
                BlockPos buffer = anchor.south(2); world.setBlockState(buffer, Blocks.BARREL.getDefaultState()); all.add(buffer);
                var runtime = new PerformanceRuntime(config); var monitor = new PerformanceMonitor(ACTIVE_SAMPLES);
                long heapBefore = heapUsed(); long visits = 0; long operations; int checkedBatches = 0, rebasedDeadlines = 0;
                try (var session = FactorySession.open(world, freshPath(root, "active-" + config.profile()))) {
                    for (BlockPos pos : tracked) session.track(pos);
                    for (int sample = 0; sample < ACTIVE_SAMPLES; sample++) {
                        rebasedDeadlines += elapseArms(world, tracked);
                        runtime.beginTick(sample);
                        long before = session.snapshot().get("operations").getAsLong();
                        var started = monitor.start(); session.cycle(runtime); monitor.end(started);
                        if (session.snapshot().get("operations").getAsLong() > before) checkedBatches++;
                        caps(context, config, runtime);
                        visits += runtime.budget().used().get(TickBudget.Kind.MACHINE_OPERATION);
                        context.assertTrue(copper(world, all) == 100, "The active conveyor loop lost or duplicated one of its initial hundred items");
                        context.assertTrue(!session.pending(), "A measured active batch did not complete its checked checkpoint");
                    }
                    operations = session.snapshot().get("operations").getAsLong();
                    context.assertTrue(operations > 0 && checkedBatches == ACTIVE_SAMPLES,
                            "An active measurement skipped actual inventory mutations and checked WAL I/O");
                }
                var active = new JsonObject(); active.addProperty("queueVisits", visits); active.addProperty("completedTransfers", operations);
                active.addProperty("trackedNodes", tracked.size()); active.addProperty("participatingInventories", all.size());
                active.addProperty("fixtureRebasedArmDeadlines", rebasedDeadlines);
                active.addProperty("copperHeldInInserterHandsAfter", copper(world, List.of(feed, retrieve, returnItems)));
                active.addProperty("batchesWithCheckedWalCommit", checkedBatches);
                active.addProperty("itemsAfter", copper(world, all));
                active.addProperty("energyAfter", ((FactoryNodeEntity) world.getBlockEntity(generator)).snapshot().energy);
                active.addProperty("heapUsedBeforeBytes", heapBefore); active.addProperty("heapUsedAfterBytes", heapUsed());
                active.add("timings", new GsonBuilder().create().toJsonTree(monitor.snapshot())); profile.add("active", active);
            } finally { remove(world, all); }
        }
        Files.writeString(root.resolve("results.json"), new GsonBuilder().setPrettyPrinting().create().toJson(report) + "\n");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void oversizedPowerAndSharedStructureBudgetFailClosedWhileUnloadedMachinesStayUnloaded(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos consumer = SettlementFixture.prepare(context);
        var positions = new ArrayList<BlockPos>();
        try {
            place(world, consumer, "inserter", Direction.EAST); positions.add(consumer);
            world.setBlockState(consumer.west(), Blocks.BARREL.getDefaultState());
            world.setBlockState(consumer.east(), Blocks.BARREL.getDefaultState());
            var source = (BarrelBlockEntity) world.getBlockEntity(consumer.west());
            var target = (BarrelBlockEntity) world.getBlockEntity(consumer.east());
            source.setStack(0, new ItemStack(Items.COPPER_INGOT, 32));
            BlockPos generator = null;
            for (int index = 0; index < 128; index++) {
                BlockPos pos = consumer.add(index % 4, 1 + index / 16, index / 4 % 4);
                boolean last = index == 127;
                place(world, pos, last ? "factory_generator" : "power_pole", Direction.EAST); positions.add(pos);
                if (last) generator = pos;
            }
            var powered = ((FactoryNodeEntity) world.getBlockEntity(generator)).snapshot(); powered.energy = 1_000;
            ((FactoryNodeEntity) world.getBlockEntity(generator)).restore(powered);
            Path root = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-performance");
            Files.createDirectories(root);
            try (var session = FactorySession.open(world, freshPath(root, "power-bounds"))) {
                BlockPos unknown = new BlockPos(-20_000_000, 64, 20_000_000);
                context.assertTrue(!world.isChunkLoaded(unknown), "Fixture expected an unloaded remote chunk");
                session.track(unknown); session.track(consumer);
                var balanced = new PerformanceRuntime(PerformanceConfig.balanced()); boolean settled = false;
                for (int slice = 1; slice <= 80; slice++) {
                    balanced.beginTick(slice); session.cycle(balanced); caps(context, PerformanceConfig.balanced(), balanced);
                    context.assertTrue(source.getStack(0).getCount() == 32 && target.isEmpty()
                                    && ((FactoryNodeEntity) world.getBlockEntity(consumer)).getStack(0).isEmpty()
                                    && ((FactoryNodeEntity) world.getBlockEntity(generator)).snapshot().energy == 1_000,
                            "An incomplete or 129-conductor component was allowed to pay for cargo");
                    if (slice > 1 && balanced.budget().used().get(TickBudget.Kind.STRUCTURE_NODE) == 0) { settled = true; break; }
                }
                context.assertTrue(settled, "Oversized pole topology never reached its bounded cached failure");
                context.assertTrue(!world.isChunkLoaded(unknown) && session.queued() == 2,
                        "An unavailable factory machine forced its chunk to load or disappeared from the bounded queue");

                remove(world, new ArrayList<>(positions.subList(1, positions.size())));
                BlockPos nearby = consumer.up(); place(world, nearby, "factory_generator", Direction.EAST);
                var smallPower = ((FactoryNodeEntity) world.getBlockEntity(nearby)).snapshot(); smallPower.energy = 1_000;
                ((FactoryNodeEntity) world.getBlockEntity(nearby)).restore(smallPower);
                var config = new PerformanceConfig("custom", 64, 1, 4, 16, 32);
                var shared = new PerformanceRuntime(config); shared.beginTick(2);
                context.assertTrue(shared.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE, 15), "Could not reserve another subsystem's budget");
                session.cycle(shared);
                context.assertTrue(shared.budget().used().get(TickBudget.Kind.STRUCTURE_NODE) == 16
                                && shared.budget().denied().get(TickBudget.Kind.STRUCTURE_NODE) > 0
                                && source.getStack(0).getCount() == 32 && target.isEmpty(),
                        "Factory bypassed the shared structure cap or mutated an incomplete power observation");
                shared.beginTick(3); session.cycle(shared);
                context.assertTrue(source.getStack(0).getCount() == 31 && target.isEmpty()
                                && ((FactoryNodeEntity) world.getBlockEntity(consumer)).getStack(0).getCount() == 1
                                && ((FactoryNodeEntity) world.getBlockEntity(nearby)).snapshot().energy == 990,
                        "Factory did not resume one exactly paid held pickup after the shared budget reset");
                session.configure(consumer, node -> node.readyAt = 0); shared.beginTick(4); session.cycle(shared);
                context.assertTrue(target.getStack(0).getCount() == 1 && ((FactoryNodeEntity) world.getBlockEntity(nearby)).snapshot().energy == 990,
                        "Paid hand delivery billed energy again after its deadline");
                caps(context, config, shared);
            }
            context.complete();
        } finally { remove(world, positions); }
    }

    private static void caps(TestContext context, PerformanceConfig config, PerformanceRuntime runtime) {
        var used = runtime.budget().used();
        context.assertTrue(used.get(TickBudget.Kind.MACHINE_OPERATION) <= config.machineOperationsPerTick()
                        && used.get(TickBudget.Kind.SCAN_CELL) <= config.scanCellsPerTick()
                        && used.get(TickBudget.Kind.PATH_PROBE) <= config.pathProbesPerTick()
                        && used.get(TickBudget.Kind.STRUCTURE_NODE) <= config.structuralNodesPerTick(),
                "Factory exceeded a shared deterministic work cap");
    }
    private static long heapUsed() { return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(); }
    private static Path freshPath(Path root, String name) { return root.resolve(name + "-" + UUID.randomUUID() + ".json"); }
    private static void place(ServerWorld world, BlockPos pos, String kind, Direction facing) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, facing));
    }
    private static void put(ServerWorld world, BlockPos pos, int slot, ItemStack item) {
        var entity = (FactoryNodeEntity) world.getBlockEntity(pos); var state = entity.snapshot(); state.items.set(slot, item); entity.restore(state);
    }
    private static int elapseArms(ServerWorld world, List<BlockPos> positions) {
        int rebased = 0;
        for (BlockPos pos : positions) if (world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) {
            var state = entity.snapshot();
            if (state.job.equals("transport/held") && state.readyAt > world.getTime()) { state.readyAt = Math.max(0, world.getTime()); entity.restore(state); rebased++; }
        }
        return rebased;
    }
    private static int copper(ServerWorld world, List<BlockPos> positions) {
        int result = 0;
        for (BlockPos pos : positions) if (world.getBlockEntity(pos) instanceof Inventory inventory) {
            for (int slot = 0; slot < inventory.size(); slot++) {
                var stack = inventory.getStack(slot); if (stack.isOf(Items.COPPER_INGOT)) result += stack.getCount();
            }
        }
        return result;
    }
    private static void remove(ServerWorld world, List<BlockPos> positions) {
        for (BlockPos pos : positions) {
            if (world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) {
                var state = entity.snapshot(); for (int slot = 0; slot < 27; slot++) state.items.set(slot, ItemStack.EMPTY); entity.restore(state);
            }
            world.setBlockState(pos, Blocks.AIR.getDefaultState());
        }
    }
}
