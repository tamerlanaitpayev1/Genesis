package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveFarming;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveResourceIndex;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
import net.minecraft.block.FarmlandBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Finite native fixtures. Grass loot is allowed to be zero; these do not establish food sustainability. */
public final class SeedForagingRangeGameTests implements FabricGameTest {
    private static final String SEED = ProductionCatalog.WHEAT_SEEDS;
    private static final String[] LEDGERS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void grassReaches24ButNot25WithoutExpandingWheatOrPlotRadius(TestContext context) {
        BlockPos anchor = prepare(context);
        var world = context.getWorld();
        BlockPos near = anchor.east(17), edge = anchor.east(24), outside = anchor.east(25);
        for (BlockPos pos : Set.of(near, edge, outside)) world.setBlockState(pos, Blocks.SHORT_GRASS.getDefaultState());
        context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 16, Set.of()).isEmpty(), "Caller radius 16 was ignored");
        context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 17, Set.of()).orElseThrow().equals(near), "Grass at 17 was hidden");
        context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of(near)).orElseThrow().equals(edge), "Reserved grass hid the valid 24-block frontier");
        context.assertTrue(LiveFarming.findSeedGrass(world, anchor, Integer.MAX_VALUE, Set.of(near, edge)).isEmpty(), "Search escaped the finite 24-block cap");
        world.setBlockState(near, Blocks.AIR.getDefaultState());
        world.setBlockState(edge, Blocks.STONE.getDefaultState());
        context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of()).isEmpty(), "Removed or replaced grass was accepted");
        context.assertTrue(LiveFarming.planSeedGrass(world, near, null).isEmpty()
                && LiveFarming.planSeedGrass(world, edge, null).isEmpty(), "Unavailable grass produced a mutation plan");

        world.setBlockState(near.down(), Blocks.FARMLAND.getDefaultState().with(FarmlandBlock.MOISTURE, 7));
        world.setBlockState(near, Blocks.WHEAT.getDefaultState().with(CropBlock.AGE, 7));
        world.setBlockState(anchor.add(18, -1, 0), Blocks.WATER.getDefaultState());
        context.assertTrue(LiveFarming.findMatureWheat(world, anchor, Integer.MAX_VALUE, Set.of()).isEmpty(), "Wheat gathering expanded beyond 16");
        var plots = LiveFarming.findPlots(world, anchor, Integer.MAX_VALUE, Set.of());
        context.assertTrue(!plots.isEmpty() && plots.stream().allMatch(pos -> pos.getSquaredDistance(anchor) <= 16 * 16)
                && !plots.contains(near.down()), "Grass reach expanded crop planning");
        BlockPos far = anchor.add(1_000_000, 0, 1_000_000);
        context.assertTrue(!world.isChunkLoaded(far), "Remote fixture is already loaded");
        context.assertTrue(LiveFarming.findSeedGrass(world, far, 24, Set.of()).isEmpty()
                && LiveFarming.planSeedGrass(world, far, null).isEmpty() && !world.isChunkLoaded(far),
                "Seed foraging loaded an unknown chunk or invented a resource");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 120)
    public void indexedOuterGrassKeepsSixteenCandidateCapAndRevalidatesStaleObservations(TestContext context) {
        BlockPos anchor = prepare(context);
        var world = context.getWorld();
        Set<BlockPos> grass = new HashSet<>();
        for (int x = 17; x <= 20; x++) for (int z = -2; z <= 2; z++) {
            BlockPos pos = anchor.add(x, 0, z);
            world.setBlockState(pos, Blocks.SHORT_GRASS.getDefaultState()); grass.add(pos);
        }
        var index = new LiveResourceIndex();
        index.configure(world, Set.of(anchor));
        var budget = PerformanceConfig.low().createBudget();
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            budget.reset(); index.advance(budget);
            context.assertTrue(budget.used().get(TickBudget.Kind.SCAN_CELL) <= 1024, "Index exceeded its low-profile scan budget");
            if (!index.firstPassComplete()) return;
            context.assertTrue(index.observedCounts(anchor).get(LiveResourceIndex.Kind.SEED_GRASS) == 20,
                    "Outer grass was not observed by the existing colony index");
            try (var ignored = index.activate()) {
                int[] calls = {0};
                context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of(), pos -> { calls[0]++; return false; }).isEmpty()
                        && calls[0] == 16, "Seed search no longer bounds costly reachability candidates to sixteen");
                // Deliberately keep the observations stale: the adapter must recheck the real blocks.
                for (BlockPos pos : grass) world.setBlockState(pos, Blocks.AIR.getDefaultState());
                context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of(), pos -> {
                    throw new AssertionError("Stale grass reached the expensive path probe");
                }).isEmpty(), "Stale indexed grass was accepted");
            }
            done[0] = true; context.complete();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 40)
    public void nativeUnreachableOuterGrassIsSkippedWithinSharedPathBudget(TestContext context) {
        BlockPos anchor = prepare(context);
        var world = context.getWorld();
        BlockPos enclosed = anchor.east(17), available = anchor.east(24);
        // A closed, three-block-high ring leaves walkable inner approaches but no entrance.
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            if (Math.abs(x) != 2 && Math.abs(z) != 2) continue;
            for (int y = 0; y < 3; y++) world.setBlockState(enclosed.add(x, y, z), Blocks.STONE.getDefaultState());
        }
        world.setBlockState(enclosed, Blocks.SHORT_GRASS.getDefaultState());
        world.setBlockState(available, Blocks.SHORT_GRASS.getDefaultState());
        var worker = new LiveResident(world, "seed-range-probe", "Range probe", Vec3d.ofBottomCenter(anchor));
        world.spawnEntity(worker);
        context.runAtTick(5, () -> {
            try {
                var budget = PerformanceConfig.low().createBudget();
                worker.setPathBudget(budget);
                context.assertTrue(!worker.canReach(enclosed, 2.4), "Closed ring had a native path into grass reach");
                context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of(), pos -> worker.canReach(pos, 2.4))
                        .orElseThrow().equals(available), "Unreachable grass blocked reachable outer grass");
                int remaining = budget.remaining(TickBudget.Kind.PATH_PROBE);
                if (remaining > 0) budget.tryAcquire(TickBudget.Kind.PATH_PROBE, remaining);
                context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of(), pos -> worker.canReach(pos, 2.4)).isEmpty()
                        && worker.pathDeferred() && budget.used().get(TickBudget.Kind.PATH_PROBE) == 4,
                        "Seed search bypassed the exhausted shared path budget");
                context.complete();
            } finally { worker.discard(); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 3000)
    public void nativeGrassAt17And24IsHarvestedAndDepositedOnceAcrossDiskReopen(TestContext context) throws IOException {
        BlockPos anchor = prepare(context);
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        Set<BlockPos> harvestable = Set.of(anchor.east(17), anchor.east(24));
        BlockPos outside = anchor.east(25);
        for (BlockPos pos : harvestable) world.setBlockState(pos, Blocks.SHORT_GRASS.getDefaultState());
        world.setBlockState(outside, Blocks.SHORT_GRASS.getDefaultState());
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("seed-foraging-range-" + UUID.randomUUID() + ".json");
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        LiveSettlement[] colony = {LiveSettlement.create(world, anchor, 1, journal)};
        Set<BlockPos> removed = new HashSet<>(), worked = new HashSet<>();
        boolean[] interrupted = {false}, done = {false};
        try {
            colony[0].setPerformanceRuntime(runtime); colony[0].setPaused(true);
            colony[0].configureNeeds(LiveNeeds.Profile.NATIVE_LONG); colony[0].develop();
            context.assertTrue(colony[0].snapshot().getAsJsonObject("initialItems").isEmpty(), "Native fixture granted inventory");
            colony[0].setPaused(false);
        } catch (IOException | RuntimeException | Error failure) {
            failed(context, colony[0], journal, anchor, harvestable, failure); throw failure;
        }
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                JsonObject resident = before.getAsJsonArray("residents").get(0).getAsJsonObject();
                if (resident.get("task").getAsString().equals("SEEDS") && resident.get("work").getAsInt() > 0) {
                    BlockPos target = position(resident.getAsJsonObject("target"));
                    context.assertTrue(harvestable.contains(target) && colony[0].residents().getFirst().near(target, 2.4),
                            "Grass work started outside native action reach or the permitted frontier");
                    worked.add(target);
                    if (!interrupted[0]) { reopen(context, colony, journal, runtime, anchor, removed, harvestable); interrupted[0] = true; }
                }
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertBalance(context, anchor, state);
                context.assertTrue(runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4
                        && runtime.budget().used().get(TickBudget.Kind.SCAN_CELL) <= 1024, "Native outer foraging exceeded low-profile budgets");
                context.assertTrue(world.getBlockState(outside).isOf(Blocks.SHORT_GRASS), "Resident harvested grass outside radius 24");
                int priorRemoved = removed.size();
                for (BlockPos pos : harvestable) {
                    if (world.getBlockState(pos).isOf(Blocks.SHORT_GRASS)) context.assertTrue(!removed.contains(pos), "Committed grass reappeared");
                    else { context.assertTrue(world.getBlockState(pos).isAir(), "Grass was replaced instead of harvested"); removed.add(pos); }
                }
                int increment = count(state, "produced", SEED) - count(before, "produced", SEED);
                context.assertTrue(increment >= 0 && increment <= removed.size() - priorRemoved
                        && count(state, "produced", SEED) <= removed.size(), "Seeds exceeded actual native grass loot bounds");
                long events = state.getAsJsonArray("history").asList().stream()
                        .filter(value -> value.getAsString().contains(" harvested SEEDS: ")).count();
                context.assertTrue(events == removed.size(), "Grass removal lacked its committed harvest event");
                context.assertTrue(world.getEntitiesByClass(ItemEntity.class, new Box(anchor).expand(26), item -> true).isEmpty(),
                        "Committed seed loot also spawned as loose item entities");
                boolean emptyCargo = state.getAsJsonArray("residents").asList().stream()
                        .allMatch(value -> value.getAsJsonObject().getAsJsonObject("cargo").isEmpty());
                if (removed.size() != 2 || !emptyCargo) return;
                context.assertTrue(interrupted[0] && worked.equals(harvestable), "Both outer targets were not physically worked, with an interrupted task");
                int produced = count(state, "produced", SEED);
                context.assertTrue(stock(context, anchor).getOrDefault(SEED, 0) == produced, "Real seed loot was not deposited");
                reopen(context, colony, journal, runtime, anchor, removed, harvestable);
                context.assertTrue(count(colony[0].snapshot(), "produced", SEED) == produced, "Disk reopen rerolled committed seed loot");
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException failure) {
                done[0] = true; failed(context, colony[0], journal, anchor, harvestable, failure); throw new RuntimeException(failure);
            } catch (RuntimeException | Error failure) {
                done[0] = true; failed(context, colony[0], journal, anchor, harvestable, failure); throw failure;
            }
        });
        context.runAtTick(2900, () -> {
            if (done[0]) return;
            done[0] = true;
            try { context.assertTrue(false, "Outer seed foraging stalled: removed=" + removed.size() + "; " + colony[0].status()); }
            catch (RuntimeException | Error failure) { failed(context, colony[0], journal, anchor, harvestable, failure); throw failure; }
        });
    }

    private static BlockPos prepare(TestContext context) {
        SettlementFixture.prepare(context);
        // 17, 24 and 25 east all fit on the existing 48-block-wide native fixture floor.
        return context.getAbsolutePos(new BlockPos(22, 1, 24));
    }

    private static void reopen(TestContext context, LiveSettlement[] colony, Path journal, PerformanceRuntime runtime,
                               BlockPos anchor, Set<BlockPos> removed, Set<BlockPos> grass) throws IOException {
        Map<String, Integer> stockBefore = stock(context, anchor);
        colony[0].close();
        var store = WorldTransactionStore.open(journal);
        context.assertTrue(store.pending().isEmpty(), "Ordinary seed-range checkpoint left pending world changes");
        JsonObject saved = store.state(); saved.addProperty("paused", true);
        colony[0] = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(colony[0].snapshot().equals(saved) && stock(context, anchor).equals(stockBefore),
                "Disk reopen changed tasks, real stock, cargo or resource ledgers");
        for (BlockPos pos : grass) context.assertTrue(removed.contains(pos) ? context.getWorld().getBlockState(pos).isAir()
                : context.getWorld().getBlockState(pos).isOf(Blocks.SHORT_GRASS), "Disk reopen changed grass");
        assertBalance(context, anchor, colony[0].snapshot());
        colony[0].setPerformanceRuntime(runtime); colony[0].setPaused(false);
    }

    private static void failed(TestContext context, LiveSettlement colony, Path journal, BlockPos anchor,
                               Set<BlockPos> grass, Throwable failure) {
        try {
            var evidence = new JsonObject();
            evidence.addProperty("scope", "Failed native GameTest before cleanup; not a natural survival experiment");
            evidence.addProperty("failure", failure.toString()); evidence.addProperty("serverTestTick", context.getTick());
            evidence.add("state", colony.snapshot());
            var inventory = new JsonObject(); stock(context, anchor).forEach(inventory::addProperty);
            evidence.add("physicalBarrelCounts", inventory);
            var blocks = new JsonObject();
            for (BlockPos pos : grass) blocks.addProperty(pos.toShortString(), context.getWorld().getBlockState(pos).toString());
            blocks.addProperty(anchor.east(25).toShortString(), context.getWorld().getBlockState(anchor.east(25)).toString());
            evidence.add("physicalGrassStates", blocks);
            Files.writeString(journal.resolveSibling(journal.getFileName() + "-failure-" + UUID.randomUUID() + ".json"),
                    evidence.toString(), StandardOpenOption.CREATE_NEW);
        } catch (IOException | RuntimeException evidenceFailure) { failure.addSuppressed(evidenceFailure); }
        finally { try { colony.close(); } catch (IOException | RuntimeException closeFailure) { failure.addSuppressed(closeFailure); } }
    }

    private static Map<String, Integer> stock(TestContext context, BlockPos anchor) {
        var result = new HashMap<String, Integer>();
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack stack = barrel.getStack(slot);
            if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        return result;
    }

    private static void assertBalance(TestContext context, BlockPos anchor, JsonObject state) {
        Map<String, Integer> actual = stock(context, anchor);
        for (var value : state.getAsJsonArray("residents")) {
            var worker = value.getAsJsonObject();
            worker.getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            worker.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        Set<String> items = new HashSet<>(actual.keySet());
        for (String ledger : LEDGERS) items.addAll(state.getAsJsonObject(ledger).keySet());
        for (String item : items) context.assertTrue(actual.getOrDefault(item, 0) == count(state, "initialItems", item)
                + count(state, "produced", item) + count(state, "crafted", item) + count(state, "imported", item)
                - count(state, "consumed", item) - count(state, "exported", item), "Seed-range resource imbalance: " + item);
    }

    private static int count(JsonObject state, String ledger, String item) {
        var values = state.getAsJsonObject(ledger); return values.has(item) ? values.get(item).getAsInt() : 0;
    }

    private static BlockPos position(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }
}
