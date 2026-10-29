package dev.genesis.fabric;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Real low-profile colony work, including synchronous resource WAL and real native navigation. */
public final class PerformanceSettlementGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 24100)
    public void tenResidentsBuildAndLiveForOneDayUnderLowProfileWithMeasuredCheckpoints(TestContext context) throws IOException {
        var world = context.getWorld();
        BlockPos barrel = SettlementFixture.prepare(context);
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.WHEAT_SEEDS, 64));
        for (int x : new int[]{8, 14, 20, 26, 32, 38}) {
            SettlementFixture.oak(context, x, 8);
            SettlementFixture.oak(context, x, 14);
        }
        for (int x : new int[]{20, 26, 32}) SettlementFixture.oak(context, x, 2);
        for (int x = 12; x <= 36; x += 3) for (int z : new int[]{38, 40, 41, 44}) SettlementFixture.berries(context, x, z);
        for (int x : new int[]{12, 15, 33, 36}) SettlementFixture.berries(context, x, 35);
        for (int x : new int[]{8, 11, 14, 17, 35, 38}) for (int z : new int[]{27, 30, 33}) SettlementFixture.berries(context, x, z);
        for (int z : new int[]{27, 30}) SettlementFixture.berries(context, 41, z);
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        var bushes = new ArrayList<BlockPos>();
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) {
            BlockPos pos = context.getAbsolutePos(new BlockPos(x, 1, z));
            if (world.getBlockState(pos).isOf(Blocks.SWEET_BERRY_BUSH)) bushes.add(pos);
        }
        var directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        var journal = directory.resolve("low-colony-" + java.util.UUID.randomUUID() + ".json");
        var colony = LiveSettlement.create(world, barrel, 10, journal);
        var originalShelters = colony.snapshot().getAsJsonArray("shelterBlocks").deepCopy();
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        colony.setPerformanceRuntime(runtime);
        colony.develop();
        colony.setPaused(false);
        var random = new Random(2026);
        var harvested = new HashSet<BlockPos>();
        var renewed = new HashSet<BlockPos>();
        var harvestCounts = new HashMap<BlockPos, Integer>();
        var previousAges = new HashMap<BlockPos, Integer>();
        for (BlockPos bush : bushes) previousAges.put(bush, world.getBlockState(bush).get(SweetBerryBushBlock.AGE));
        var windows = new JsonArray();
        var gson = new GsonBuilder().setPrettyPrinting().create();
        long[] ticks = {0}, nativePlantTicks = {0}, queuePeak = {0}, lastWindowTick = {0};
        long[] heapPeak = {ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed()};
        long heapBefore = heapPeak[0];
        double[] maximumElapsed = {0}, maximumCpu = {0};
        int[] maximumScans = {0}, maximumPaths = {0};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                ticks[0]++;
                var used = runtime.budget().used();
                int scanned = used.get(TickBudget.Kind.SCAN_CELL), paths = used.get(TickBudget.Kind.PATH_PROBE);
                context.assertTrue(scanned <= 1024 && paths <= 4, "Low-profile controller exceeded its operation caps");
                maximumScans[0] = Math.max(maximumScans[0], scanned);
                maximumPaths[0] = Math.max(maximumPaths[0], paths);
                queuePeak[0] = Math.max(queuePeak[0], runtime.backlogs().getOrDefault("resource_scan_cells", 0));
                JsonObject state = colony.snapshot();
                assertConserved(context, barrel, state);
                // No player activates random ticking in TestServer. Match the ordinary expected
                // 3/4096 calls per plant per tick, using vanilla growth and actual daylight.
                for (BlockPos bush : bushes) {
                    var block = world.getBlockState(bush);
                    if (!block.isOf(Blocks.SWEET_BERRY_BUSH)) continue;
                    if (previousAges.getOrDefault(bush, -1) == 3 && block.get(SweetBerryBushBlock.AGE) < 3)
                        harvestCounts.merge(bush, 1, Integer::sum);
                    if (block.get(SweetBerryBushBlock.AGE) < 3) harvested.add(bush);
                    if (random.nextInt(4096) < 3) { block.randomTick(world, bush, world.random); nativePlantTicks[0]++; }
                    if (harvested.contains(bush) && world.getBlockState(bush).get(SweetBerryBushBlock.AGE) == 3) renewed.add(bush);
                    previousAges.put(bush, world.getBlockState(bush).get(SweetBerryBushBlock.AGE));
                }
                for (var entry : state.getAsJsonArray("farmPlots")) {
                    var p = entry.getAsJsonObject();
                    BlockPos crop = new BlockPos(p.get("x").getAsInt(), p.get("y").getAsInt() + 1, p.get("z").getAsInt());
                    if (world.getBlockState(crop).isOf(Blocks.WHEAT) && random.nextInt(4096) < 3) {
                        world.getBlockState(crop).randomTick(world, crop, world.random); nativePlantTicks[0]++;
                    }
                }
                if (ticks[0] % 256 == 0 || ticks[0] == 24000) {
                    var sample = runtime.monitor("live").snapshot();
                    var window = new JsonObject();
                    window.addProperty("throughColonyTick", ticks[0]);
                    window.addProperty("registeredPopulation", state.getAsJsonArray("residents").size());
                    window.addProperty("windowNote", ticks[0] - lastWindowTick[0] < 256 ? "Last rolling window overlaps preceding window" : "Disjoint 256-tick window");
                    window.add("controllerTimings", gson.toJsonTree(sample));
                    windows.add(window);
                    lastWindowTick[0] = ticks[0];
                    maximumElapsed[0] = Math.max(maximumElapsed[0], sample.elapsed().maxMillis());
                    maximumCpu[0] = Math.max(maximumCpu[0], sample.cpu().maxMillis());
                    heapPeak[0] = Math.max(heapPeak[0], ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
                }
                if (ticks[0] < 24000) return;
                int population = state.getAsJsonArray("residents").size();
                context.assertTrue(population >= 10 && population <= 32, "Low profile exceeded the bounded family population");
                var ids = new HashSet<String>();
                for (var entry : state.getAsJsonArray("residents")) {
                    var person = entry.getAsJsonObject();
                    ids.add(person.get("id").getAsString());
                    context.assertTrue(person.get("health").getAsDouble() > 90, "Low-budget resident did not survive: " + person);
                    context.assertTrue(person.get("hunger").getAsDouble() < 85 && person.get("thirst").getAsDouble() < 85,
                            "Low-budget resident has an unresolved critical need: " + person);
                }
                for (int founder = 1; founder <= 10; founder++)
                    context.assertTrue(ids.contains("resident-" + founder), "Low profile lost original founder resident-" + founder);
                context.assertTrue(colony.residents().size() == population && colony.residents().stream().allMatch(net.minecraft.entity.Entity::isAlive),
                        "Low profile has a healthy record without a living physical resident");
                int births = 0;
                for (var entry : state.getAsJsonObject("society").getAsJsonArray("people")) {
                    var biography = entry.getAsJsonObject();
                    if (biography.get("bornAtTick").getAsLong() < 0) continue;
                    births++;
                    context.assertTrue(biography.getAsJsonArray("parents").size() == 2 && biography.get("alive").getAsBoolean(),
                            "Low-profile population growth lacks a living child's birth record");
                }
                context.assertTrue(births == population - 10, "Low profile added residents without recorded births");
                long harvestedAgain = harvestCounts.values().stream().filter(count -> count >= 2).count();
                context.assertTrue(!renewed.isEmpty() && harvestedAgain > 0,
                        "Low profile never collected a second harvest from a renewed bush");
                context.assertTrue(count(state, "consumed", "minecraft:sweet_berries") >= 70, "Repeated meals were not exercised");
                int built = state.getAsJsonArray("built").size(), planned = state.getAsJsonArray("shelterBlocks").size();
                context.assertTrue(built >= 36 && built <= planned && planned <= 96, "Low profile left initial housing unfinished or exceeded its bounds");
                for (var cell : originalShelters) {
                    var pos = cell.getAsJsonObject();
                    BlockPos block = new BlockPos(pos.get("x").getAsInt(), pos.get("y").getAsInt(), pos.get("z").getAsInt());
                    context.assertTrue(state.getAsJsonArray("built").contains(cell)
                            && world.getBlockState(block).isOf(Blocks.OAK_LOG), "Low profile left an original shelter cell unfinished in the real world");
                }
                context.assertTrue(count(state, "crafted", "minecraft:oak_planks") > 0 && state.getAsJsonArray("developmentBuilt").size() > 0,
                        "Low profile did not exercise paid crafting and development WAL");
                context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Completed tick left a non-durable transaction");
                var report = new JsonObject();
                report.addProperty("profile", "low"); report.addProperty("colonyTicks", ticks[0]);
                report.addProperty("residents", population); report.addProperty("realProductionWALIncluded", true);
                report.addProperty("initialPopulation", 10); report.addProperty("currentPopulation", population);
                report.addProperty("births", births); report.addProperty("completedShelterCells", built);
                report.addProperty("plannedShelterCells", planned);
                report.addProperty("timingScope", "LiveSettlement.tick including resource scan, task/controller work, enabled family growth and care, journal writes and checked world flush; initial population 10, actual population recorded in each window; excludes test assertions, native world/entity tick and renderer");
                report.addProperty("growth", "Seed2026; vanilla randomTick at expected default rate 3/4096 per real plant per tick, no inserted food or forced ages");
                report.addProperty("nativePlantRandomTickCalls", nativePlantTicks[0]);
                report.addProperty("renewedBerryBushes", renewed.size());
                report.addProperty("berryBushesHarvestedAtLeastTwice", harvestedAgain);
                report.addProperty("maximumScanCellsPerTick", maximumScans[0]); report.addProperty("maximumPathCallsPerTick", maximumPaths[0]);
                report.addProperty("peakPendingResourceCells", queuePeak[0]); report.add("finalBacklogs", gson.toJsonTree(runtime.backlogs()));
                report.addProperty("maximumControllerElapsedMillis", maximumElapsed[0]); report.addProperty("maximumControllerCpuMillis", maximumCpu[0]);
                report.addProperty("cpuTimeAvailable", runtime.monitor("live").snapshot().cpu().samples() > 0);
                report.addProperty("heapUsedBeforeBytes", heapBefore); report.addProperty("sampledPeakHeapUsedBytes", heapPeak[0]);
                report.addProperty("heapUsedAfterBytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
                report.addProperty("heapScope", "Entire GameTest JVM used heap, sampled every256ticks; not processRSS or isolated Genesis retained size");
                report.add("timingWindows", windows); report.add("finalState", state);
                Files.writeString(directory.resolve("low-colony-performance.json"), gson.toJson(report) + "\n");
                colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void injectedStandaloneRuntimeResetsBetweenDirectTicksWithinOneServerTick(TestContext context) throws IOException {
        var world = context.getWorld();
        BlockPos barrel = SettlementFixture.prepare(context);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        var root = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest"); Files.createDirectories(root);
        try (var colony = LiveSettlement.create(world, barrel, 1, root.resolve("performance-clock-" + java.util.UUID.randomUUID() + ".json"))) {
            var runtime = new PerformanceRuntime(PerformanceConfig.low());
            colony.setPerformanceRuntime(runtime); colony.setPaused(false);
            long hostTick = world.getServer().getTicks();
            colony.tick(); int remaining = runtime.backlogs().get("resource_scan_cells");
            colony.tick();
            context.assertTrue(world.getServer().getTicks() == hostTick, "Fixture advanced the host clock");
            context.assertTrue(runtime.backlogs().get("resource_scan_cells") == remaining - 1024,
                    "Standalone injected runtime reused the exhausted server-clock budget");
        }
        context.complete();
    }

    private static void assertConserved(TestContext context, BlockPos barrel, JsonObject state) {
        Map<String, Integer> actual = new HashMap<>();
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        for (int i = 0; i < inventory.size(); i++) {
            var stack = inventory.getStack(i);
            if (!stack.isEmpty()) actual.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        for (var entry : state.getAsJsonArray("residents")) {
            var person = entry.getAsJsonObject();
            person.getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            person.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        Set<String> items = new HashSet<>(actual.keySet());
        for (String field : Set.of("initialItems", "produced", "crafted", "imported", "consumed", "exported")) items.addAll(state.getAsJsonObject(field).keySet());
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item) + count(state, "crafted", item)
                    + count(state, "imported", item) - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Low-profile resource imbalance: " + item);
        }
    }
    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field);
        return values.has(item) ? values.get(item).getAsInt() : 0;
    }
}
