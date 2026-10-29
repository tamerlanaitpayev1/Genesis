package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Actual loot may be zero. Explicit NATIVE_LONG needs isolate seed supply from a starvation trial. */
public final class SeedSupplyGameTests implements FabricGameTest {
    private static final String SEED = ProductionCatalog.WHEAT_SEEDS;
    private static final Set<String> BOOTSTRAP_TASKS = Set.of("TAKE_BUILD", "BUILD_EXTRA", "TAKE_RECIPE", "CRAFT");
    private static final String[] LEDGER_FIELDS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1800)
    public void positiveSeedShortageKeepsOneGrassCollectorAlongsidePaidBootstrapAcrossReopen(TestContext context) throws IOException {
        BlockPos anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        var barrel = (BarrelBlockEntity) world.getBlockEntity(anchor);
        barrel.setStack(0, new ItemStack(Items.OAK_LOG, 10));
        barrel.setStack(1, new ItemStack(Items.WHEAT_SEEDS, 2));
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("seed-supply-" + UUID.randomUUID() + ".json");
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        LiveSettlement[] colony = {LiveSettlement.create(world, anchor, 10, journal)};
        Set<BlockPos> grass;
        try {
            colony[0].setPerformanceRuntime(runtime);
            colony[0].setPaused(true);
            colony[0].configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
            colony[0].develop();
            JsonObject initial = colony[0].snapshot();
            context.assertTrue(initial.getAsJsonArray("farmPlots").size() > 2
                            && initial.getAsJsonArray("developmentBuilt").isEmpty()
                            && count(initial, "initialItems", SEED) == 2
                            && count(initial, "initialItems", ProductionCatalog.WOODEN_HOE) == 0,
                    "Fixture must have a seed shortage, unbuilt workshop and no granted hoe");
            grass = grassOutsidePlans(context, anchor, initial);
            colony[0].setPaused(false);
        } catch (IOException | RuntimeException | AssertionError failure) {
            failed(context, colony[0], journal, anchor, Set.of(), failure);
            throw failure;
        }
        Set<BlockPos> removed = new HashSet<>();
        boolean[] earlyCollector = {false}, parallelBootstrap = {false}, interrupted = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                // Stop after real work has begun, before the grass mutation and loot roll.
                if (!interrupted[0] && before.getAsJsonArray("residents").asList().stream()
                        .map(value -> value.getAsJsonObject()).anyMatch(worker -> worker.get("task").getAsString().equals("SEEDS")
                                && worker.get("work").getAsInt() > 0)) {
                    reopen(context, colony, journal, runtime, anchor, grass, removed);
                    interrupted[0] = true;
                    before = colony[0].snapshot();
                }
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertBalance(context, anchor, state);
                long collectors = state.getAsJsonArray("residents").asList().stream()
                        .map(value -> value.getAsJsonObject())
                        .filter(worker -> worker.get("health").getAsDouble() > 0
                                && worker.get("task").getAsString().equals("SEEDS")).count();
                context.assertTrue(collectors <= 1, "Uncertain grass loot occupied more than one seed collector");
                if (collectors == 1) {
                    earlyCollector[0] |= stock(context, anchor).getOrDefault(SEED, 0) == 2
                            && !workshopReady(context, state)
                            && count(state, "crafted", ProductionCatalog.WOODEN_HOE) == 0;
                    parallelBootstrap[0] |= state.getAsJsonArray("residents").asList().stream()
                            .map(value -> value.getAsJsonObject()).anyMatch(worker -> worker.get("health").getAsDouble() > 0
                                    && BOOTSTRAP_TASKS.contains(worker.get("task").getAsString()));
                }

                int previousRemoved = removed.size();
                for (BlockPos pos : grass) {
                    if (world.getBlockState(pos).isOf(Blocks.SHORT_GRASS)) {
                        context.assertTrue(!removed.contains(pos), "Harvested grass reappeared");
                    } else {
                        context.assertTrue(world.getBlockState(pos).isAir(), "Grass fixture was overwritten instead of harvested");
                        removed.add(pos);
                    }
                }
                int newlyRemoved = removed.size() - previousRemoved;
                int produced = count(state, "produced", SEED);
                int increment = produced - count(before, "produced", SEED);
                context.assertTrue(increment >= 0 && increment <= newlyRemoved
                                && produced <= removed.size(),
                        "Seed production was not bounded by actual vanilla short-grass removals");
                if (newlyRemoved > 0) {
                    // There are no mature crops or other seed sources in this fixture. Zero loot is valid.
                    long harvestEvents = state.getAsJsonArray("history").asList().stream()
                            .filter(event -> event.getAsString().contains(" harvested SEEDS: ")).count();
                    context.assertTrue(harvestEvents == removed.size(), "Grass removal lacks its committed seed-harvest event");
                    context.assertTrue(world.getEntitiesByClass(ItemEntity.class, new Box(anchor).expand(15), item -> true).isEmpty(),
                            "Committed seed loot also appeared as physical item entities");
                }
                boolean paidBootstrap = count(state, "consumed", ProductionCatalog.OAK_LOG) > 0
                        && (!state.getAsJsonArray("developmentBuilt").isEmpty()
                                || count(state, "crafted", ProductionCatalog.OAK_PLANKS) > 0);
                if (!earlyCollector[0] || !parallelBootstrap[0] || !interrupted[0]
                        || removed.size() < 2 || !paidBootstrap) return;

                // A second reopen occurs after real loot was rolled and committed; no second roll is allowed.
                reopen(context, colony, journal, runtime, anchor, grass, removed);
                JsonObject restored = colony[0].snapshot();
                context.assertTrue(count(restored, "produced", SEED) == produced,
                        "Reopening committed grass changed the recorded loot");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException failure) {
                done[0] = true;
                failed(context, colony[0], journal, anchor, grass, failure);
                throw new RuntimeException(failure);
            } catch (RuntimeException | AssertionError failure) {
                done[0] = true;
                failed(context, colony[0], journal, anchor, grass, failure);
                throw failure;
            }
        });
        context.runAtTick(1700, () -> {
            if (done[0]) return;
            done[0] = true;
            try {
                context.assertTrue(false, "Seed supply stalled: early=" + earlyCollector[0] + ", parallel=" + parallelBootstrap[0]
                        + ", interrupted=" + interrupted[0] + ", removed=" + removed.size() + "; " + colony[0].status());
            } catch (RuntimeException | AssertionError failure) {
                failed(context, colony[0], journal, anchor, grass, failure);
                throw failure;
            }
        });
    }

    private static Set<BlockPos> grassOutsidePlans(TestContext context, BlockPos anchor, JsonObject state) {
        Set<String> occupied = new HashSet<>();
        occupied.add(column(anchor));
        for (var value : state.getAsJsonArray("shelterBlocks")) occupied.add(column(position(value.getAsJsonObject())));
        for (var value : state.getAsJsonArray("developmentPlan"))
            occupied.add(column(position(value.getAsJsonObject().getAsJsonObject("position"))));
        for (var value : state.getAsJsonArray("farmPlots")) occupied.add(column(position(value.getAsJsonObject())));
        Set<BlockPos> grass = new LinkedHashSet<>();
        for (int x = -6; x <= 6 && grass.size() < 8; x++) for (int z = -6; z <= 6 && grass.size() < 8; z++) {
            if (Math.max(Math.abs(x), Math.abs(z)) < 4) continue;
            BlockPos pos = anchor.add(x, 0, z);
            if (occupied.contains(column(pos)) || !context.getWorld().getBlockState(pos).isAir()) continue;
            context.getWorld().setBlockState(pos, Blocks.SHORT_GRASS.getDefaultState());
            grass.add(pos);
        }
        context.assertTrue(grass.size() == 8, "Fixture could not place finite grass outside construction and farm plans");
        return grass;
    }

    private static void reopen(TestContext context, LiveSettlement[] colony, Path journal,
                               PerformanceRuntime runtime, BlockPos anchor,
                               Set<BlockPos> grass, Set<BlockPos> removed) throws IOException {
        Map<String, Integer> stockBefore = stock(context, anchor);
        colony[0].close();
        WorldTransactionStore store = WorldTransactionStore.open(journal);
        context.assertTrue(store.pending().isEmpty(), "Ordinary seed-supply checkpoint retained pending changes");
        JsonObject saved = store.state();
        saved.addProperty("paused", true);
        // Publish ownership before assertions, so cleanup can close the restored native projection too.
        colony[0] = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(colony[0].snapshot().equals(saved), "Disk reopen changed the seed task, cargo or ledger");
        context.assertTrue(stock(context, anchor).equals(stockBefore), "Disk reopen changed the real barrel inventory");
        for (BlockPos pos : grass) context.assertTrue(removed.contains(pos)
                        ? context.getWorld().getBlockState(pos).isAir()
                        : context.getWorld().getBlockState(pos).isOf(Blocks.SHORT_GRASS),
                "Disk reopen changed committed or unharvested grass");
        assertBalance(context, anchor, colony[0].snapshot());
        colony[0].setPerformanceRuntime(runtime);
        colony[0].setPaused(false);
    }

    private static void failed(TestContext context, LiveSettlement colony, Path journal, BlockPos anchor,
                               Set<BlockPos> grass, Throwable failure) {
        try {
            var evidence = new JsonObject();
            evidence.addProperty("scope", "Failed physical GameTest, captured before cleanup; not a natural-world experiment");
            evidence.addProperty("failure", failure.toString());
            evidence.addProperty("serverTestTick", context.getTick());
            evidence.add("state", colony.snapshot());
            var inventory = new JsonObject();
            stock(context, anchor).forEach(inventory::addProperty);
            evidence.add("physicalBarrelCounts", inventory);
            var grassStates = new JsonObject();
            for (BlockPos pos : grass) grassStates.addProperty(pos.toShortString(),
                    Registries.BLOCK.getId(context.getWorld().getBlockState(pos).getBlock()).toString());
            evidence.add("physicalGrassStates", grassStates);
            Files.writeString(journal.resolveSibling(journal.getFileName() + "-failure-" + UUID.randomUUID() + ".json"),
                    evidence.toString(), StandardOpenOption.CREATE_NEW);
        } catch (IOException | RuntimeException evidenceFailure) {
            failure.addSuppressed(evidenceFailure);
        } finally {
            try { colony.close(); }
            catch (IOException | RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
        }
    }

    private static boolean workshopReady(TestContext context, JsonObject state) {
        return state.getAsJsonArray("developmentPlan").asList().stream().map(value -> value.getAsJsonObject())
                .filter(cell -> cell.get("project").getAsString().equals("WORKSHOP"))
                .allMatch(cell -> state.getAsJsonArray("developmentBuilt").contains(cell.get("position"))
                        && Registries.BLOCK.getId(context.getWorld().getBlockState(position(cell.getAsJsonObject("position"))).getBlock())
                        .toString().equals(cell.get("block").getAsString()));
    }

    private static Map<String, Integer> stock(TestContext context, BlockPos anchor) {
        var result = new HashMap<String, Integer>();
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack item = barrel.getStack(slot);
            if (!item.isEmpty()) result.merge(Registries.ITEM.getId(item.getItem()).toString(), item.getCount(), Integer::sum);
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
        for (String field : LEDGER_FIELDS) items.addAll(state.getAsJsonObject(field).keySet());
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(actual.getOrDefault(item, 0) == expected, "Seed-supply resource imbalance for " + item);
        }
    }

    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field);
        return values.has(item) ? values.get(item).getAsInt() : 0;
    }

    private static BlockPos position(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }

    private static String column(BlockPos pos) { return pos.getX() + ":" + pos.getZ(); }
}
