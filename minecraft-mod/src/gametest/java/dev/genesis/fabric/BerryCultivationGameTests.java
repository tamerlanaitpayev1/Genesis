package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveBerryCultivation;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Real paid propagation and disk replay. Explicit native randomTick calls are not natural-time survival. */
public final class BerryCultivationGameTests implements FabricGameTest {
    private static final String BERRY = "minecraft:sweet_berries";
    private static final String[] LEDGERS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void plannerRespectsFoodReserveLoadedSoilSpacingAndRouteBudget(TestContext context) {
        var world = context.getWorld();
        BlockPos stock = SettlementFixture.prepare(context);
        BlockPos site = stock.add(-9, 0, -9);
        context.assertTrue(!LiveBerryCultivation.maySpendBerry(0, 100, 10, false), "Planner invented a seed berry");
        context.assertTrue(!LiveBerryCultivation.maySpendBerry(20, 20, 10, false)
                        && LiveBerryCultivation.maySpendBerry(1, 21, 10, false)
                        && !LiveBerryCultivation.maySpendBerry(1, 21, 10, true),
                "Planner spent the food reserve or assigned a second planter");
        context.assertTrue(LiveBerryCultivation.targetBushes(1) == 2 && LiveBerryCultivation.targetBushes(100) == 12,
                "Garden cap is not bounded");
        var planting = LiveEcology.planPlantBerries(world, site).orElseThrow();
        context.assertTrue(planting.before().isAir() && planting.after().isOf(Blocks.SWEET_BERRY_BUSH)
                        && planting.after().get(SweetBerryBushBlock.AGE) == 0 && world.getBlockState(site).isAir(),
                "Planning changed the world or offered a mature bush");
        context.assertTrue(!LiveBerryCultivation.isGardenSite(world, stock, site, Set.of(site.east().up(2))),
                "Planting encroached on an adjacent reserved infrastructure column");
        world.setBlockState(site, Blocks.STONE.getDefaultState());
        context.assertTrue(LiveEcology.planPlantBerries(world, site).isEmpty()
                        && world.getBlockState(site).isOf(Blocks.STONE), "Planting overwrote an occupied cell");
        world.setBlockState(site, Blocks.AIR.getDefaultState());
        world.setBlockState(site.down(), Blocks.STONE.getDefaultState());
        context.assertTrue(LiveEcology.planPlantBerries(world, site).isEmpty(), "Planting accepted non-native soil");
        world.setBlockState(site.down(), Blocks.DIRT.getDefaultState());
        int[] probes = {0};
        var unavailable = LiveBerryCultivation.findSite(world, stock, 1, Set.of(), 0,
                ignored -> true, ignored -> { probes[0]++; return false; });
        context.assertTrue(unavailable.isEmpty() && probes[0] == LiveBerryCultivation.MAX_ROUTE_PROBES,
                "Garden route search exceeded or did not exercise its fixed probe budget");
        BlockPos distant = new BlockPos(1_000_000, 80, 1_000_000);
        context.assertTrue(!world.isChunkLoaded(distant), "Distant fixture was unexpectedly loaded");
        context.assertTrue(LiveBerryCultivation.findSite(world, distant, 1, Set.of(), 0,
                        ignored -> true, ignored -> true).isEmpty() && !world.isChunkLoaded(distant),
                "Garden search loaded an absent chunk");
        world.setBlockState(site, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 0));
        world.setBlockState(stock.add(-6, 0, -9), Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 1));
        int[] fullGardenChecks = {0, 0};
        context.assertTrue(LiveBerryCultivation.findSite(world, stock, 1, Set.of(), 0,
                        ignored -> { fullGardenChecks[0]++; return true; },
                        ignored -> { fullGardenChecks[1]++; return true; }).isEmpty(),
                "Young existing bushes did not count toward the garden cap");
        context.assertTrue(fullGardenChecks[0] == 0 && fullGardenChecks[1] == 0,
                "A full garden still performed occupancy or navigation checks");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1900)
    public void paidBerrySurvivesDiskReopenGrowsNativelyAndYieldsRealFood(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, 3, "berry-renewal");
        fixture.details.addProperty("growthMethod", "Explicit bounded calls to vanilla randomTick with fixture lighting; not natural elapsed growth");
        int[] phase = {0};
        int[] nativeGrowthCalls = {0};
        BlockPos[] planted = {null};
        run(context, fixture, 1800, () -> {
            JsonObject state = fixture.colony.snapshot();
            if (phase[0] == 0 && person(state).get("task").getAsString().equals(LiveBerryCultivation.PLANT_TASK)) {
                context.assertTrue(count(person(state), "cargo", BERRY) == 1 && stock(fixture).getOrDefault(BERRY, 0) == 2
                                && count(state, "consumed", BERRY) == 0, "Pickup did not move exactly one real berry into cargo");
                planted[0] = position(person(state).getAsJsonObject("target"));
                fixture.watched.add(planted[0]);
                reopen(context, fixture, true);
                phase[0] = 1;
            } else if (phase[0] == 1 && count(state, "consumed", BERRY) == 1) {
                context.assertTrue(context.getWorld().getBlockState(planted[0]).isOf(Blocks.SWEET_BERRY_BUSH)
                                && context.getWorld().getBlockState(planted[0]).get(SweetBerryBushBlock.AGE) == 0,
                        "Paid placement did not create a real age-zero bush");
                context.assertTrue(stock(fixture).getOrDefault(BERRY, 0) == 2 && count(person(state), "cargo", BERRY) == 0
                                && count(state, "produced", BERRY) == 0, "Planting duplicated food or paid more than one berry");
                fixture.colony.setPaused(true);
                reopen(context, fixture, false);
                reopen(context, fixture, false);
                // Dedicated GameTest has no player to cause random ticks. This real
                // light source and the calls below are explicit growth-test fixtures.
                context.getWorld().setBlockState(planted[0].up(3), Blocks.GLOWSTONE.getDefaultState());
                phase[0] = 2;
            } else if (phase[0] == 2) {
                context.assertTrue(count(state, "produced", BERRY) == 0, "Immature growth generated food without harvesting");
                BlockState bush = context.getWorld().getBlockState(planted[0]);
                if (!LiveEcology.ripeBerries(bush)) {
                    context.assertTrue(nativeGrowthCalls[0] < 500, "Vanilla berry growth failed under fixture lighting");
                    bush.randomTick(context.getWorld(), planted[0], context.getWorld().random);
                    fixture.details.addProperty("nativeRandomTickCalls", ++nativeGrowthCalls[0]);
                    return false;
                }
                context.assertTrue(nativeGrowthCalls[0] > 0, "Fixture bypassed actual native growth");
                fixture.colony.setPaused(false);
                phase[0] = 3;
            } else if (phase[0] == 3 && count(state, "produced", BERRY) > 0) {
                context.assertTrue(count(state, "produced", BERRY) == 2 && count(state, "consumed", BERRY) == 1,
                        "Real harvested yield or paid planting debit changed");
                context.assertTrue(context.getWorld().getBlockState(planted[0]).get(SweetBerryBushBlock.AGE) == 1,
                        "Harvest did not leave a renewing native bush");
                if (stock(fixture).getOrDefault(BERRY, 0) != 4 || count(person(state), "cargo", BERRY) != 0) return false;
                fixture.colony.setPaused(true);
                reopen(context, fixture, false);
                reopen(context, fixture, false);
                context.assertTrue(count(fixture.colony.snapshot(), "produced", BERRY) == 2
                                && count(fixture.colony.snapshot(), "consumed", BERRY) == 1
                                && stock(fixture).getOrDefault(BERRY, 0) == 4,
                        "Repeated disk reopen duplicated the committed yield or planting cost");
                return true;
            }
            fixture.details.addProperty("phase", phase[0]);
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1300)
    public void obstructedPaidBerryKeepsItsCargoAcrossReopenAndReturnsToStock(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, 3, "berry-obstruction");
        int[] phase = {0};
        BlockPos[] blocked = {null};
        run(context, fixture, 1200, () -> {
            JsonObject state = fixture.colony.snapshot();
            JsonObject worker = person(state);
            if (phase[0] == 0 && worker.get("task").getAsString().equals(LiveBerryCultivation.PLANT_TASK)) {
                context.assertTrue(stock(fixture).getOrDefault(BERRY, 0) == 2 && count(worker, "cargo", BERRY) == 1,
                        "Obstruction fixture did not start with real paid cargo");
                blocked[0] = position(worker.getAsJsonObject("target"));
                fixture.watched.add(blocked[0]);
                reopen(context, fixture, true);
                context.getWorld().setBlockState(blocked[0], Blocks.STONE.getDefaultState());
                phase[0] = 1;
            } else if (phase[0] == 1 && worker.get("task").getAsString().equals("IDLE")) {
                context.assertTrue(context.getWorld().getBlockState(blocked[0]).isOf(Blocks.STONE)
                                && count(state, "consumed", BERRY) == 0 && count(state, "produced", BERRY) == 0
                                && count(worker, "cargo", BERRY) == 1 && stock(fixture).getOrDefault(BERRY, 0) == 2,
                        "Cancelled placement overwrote the obstruction, consumed or lost its berry");
                fixture.colony.setPaused(true);
                reopen(context, fixture, false);
                reopen(context, fixture, true);
                phase[0] = 2;
            } else if (phase[0] == 2 && stock(fixture).getOrDefault(BERRY, 0) == 3 && count(worker, "cargo", BERRY) == 0) {
                fixture.colony.setPaused(true);
                context.assertTrue(context.getWorld().getBlockState(blocked[0]).isOf(Blocks.STONE)
                                && count(state, "consumed", BERRY) == 0 && count(state, "produced", BERRY) == 0,
                        "Returning cancelled cargo duplicated food or removed the occupied block");
                reopen(context, fixture, false);
                return true;
            }
            fixture.details.addProperty("phase", phase[0]);
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 150)
    public void lastFoodReserveDoesNotBecomePlantingMaterial(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, 2, "berry-reserve");
        run(context, fixture, 130, () -> {
            var state = fixture.colony.snapshot();
            String task = person(state).get("task").getAsString();
            context.assertTrue(!task.equals(LiveBerryCultivation.TAKE_TASK) && !task.equals(LiveBerryCultivation.PLANT_TASK)
                            && count(person(state), "cargo", BERRY) == 0 && count(state, "consumed", BERRY) == 0
                            && stock(fixture).getOrDefault(BERRY, 0) == 2,
                    "Colony spent its last protected food on propagation");
            return context.getTick() >= 100;
        });
    }

    private static final class Fixture {
        final TestContext context;
        final BlockPos stockpile;
        final Path journal;
        final List<BlockPos> watched = new ArrayList<>();
        final JsonObject details = new JsonObject();
        LiveSettlement colony;

        Fixture(TestContext context, int berries, String name) throws IOException {
            this.context = context;
            stockpile = SettlementFixture.prepare(context);
            context.getWorld().setBlockState(stockpile, Blocks.BARREL.getDefaultState());
            ((BarrelBlockEntity) context.getWorld().getBlockEntity(stockpile)).setStack(0, new ItemStack(Items.SWEET_BERRIES, berries));
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory);
            journal = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), stockpile, 1, journal);
            colony.setPaused(false);
            details.addProperty("scenario", name);
        }
    }

    @FunctionalInterface private interface Step { boolean run() throws IOException; }

    private static void run(TestContext context, Fixture fixture, int deadline, Step step) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick();
                assertBalance(context, fixture);
                context.assertTrue(context.getWorld().getEntitiesByClass(ItemEntity.class, new Box(fixture.stockpile).expand(16),
                        item -> true).isEmpty(), "Paid berries also appeared as loose item drops");
                if (!step.run()) return;
                evidence(fixture, null);
                fixture.colony.close(); done[0] = true; context.complete();
            } catch (IOException failure) {
                done[0] = true; failed(fixture, failure); throw new RuntimeException(failure);
            } catch (RuntimeException | Error failure) {
                done[0] = true; failed(fixture, failure); throw failure;
            }
        });
        context.runAtTick(deadline, () -> {
            if (done[0]) return;
            done[0] = true;
            try { context.assertTrue(false, "Paid berry fixture stalled: " + fixture.details + "; " + fixture.colony.status()); }
            catch (RuntimeException | Error failure) { failed(fixture, failure); throw failure; }
        });
    }

    private static void reopen(TestContext context, Fixture fixture, boolean resume) throws IOException {
        Map<String, Integer> physical = stock(fixture);
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        for (BlockPos pos : fixture.watched) blocks.put(pos, context.getWorld().getBlockState(pos));
        fixture.colony.close();
        var disk = WorldTransactionStore.open(fixture.journal);
        context.assertTrue(disk.pending().isEmpty(), "Ordinary berry checkpoint left unfinished WAL changes");
        JsonObject expected = disk.state(); expected.addProperty("paused", true);
        fixture.colony = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
        context.assertTrue(expected.equals(fixture.colony.snapshot()) && stock(fixture).equals(physical),
                "Disk reopen changed paid berry task, cargo, resources or needs");
        blocks.forEach((pos, state) -> context.assertTrue(context.getWorld().getBlockState(pos).equals(state),
                "Disk reopen changed the committed planting or blocked destination"));
        assertBalance(context, fixture);
        if (resume) fixture.colony.setPaused(false);
    }

    private static Map<String, Integer> stock(Fixture fixture) {
        Map<String, Integer> result = new HashMap<>();
        var barrel = (BarrelBlockEntity) fixture.context.getWorld().getBlockEntity(fixture.stockpile);
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack item = barrel.getStack(slot);
            if (!item.isEmpty()) result.merge(Registries.ITEM.getId(item.getItem()).toString(), item.getCount(), Integer::sum);
        }
        return result;
    }

    private static void assertBalance(TestContext context, Fixture fixture) {
        JsonObject state = fixture.colony.snapshot();
        Map<String, Integer> actual = stock(fixture);
        for (var value : state.getAsJsonArray("residents")) {
            JsonObject worker = value.getAsJsonObject();
            worker.getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            worker.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        Set<String> items = new HashSet<>(actual.keySet());
        for (String field : LEDGERS) items.addAll(state.getAsJsonObject(field).keySet());
        for (String item : items) context.assertTrue(actual.getOrDefault(item, 0) == count(state, "initialItems", item)
                        + count(state, "produced", item) + count(state, "crafted", item) + count(state, "imported", item)
                        - count(state, "consumed", item) - count(state, "exported", item),
                "Paid berry resource imbalance for " + item);
    }

    private static void evidence(Fixture fixture, Throwable failure) throws IOException {
        var evidence = new JsonObject();
        evidence.addProperty("scope", "Physical GameTest with explicit controlled fixtures; not natural-world survival");
        evidence.addProperty("result", failure == null ? "ASSERTIONS_PASSED_BEFORE_CLEANUP" : "FAILED");
        if (failure != null) evidence.addProperty("failure", failure.toString());
        evidence.addProperty("serverTestTick", fixture.context.getTick());
        evidence.add("details", fixture.details); evidence.add("state", fixture.colony.snapshot());
        var inventory = new JsonObject(); stock(fixture).forEach(inventory::addProperty); evidence.add("physicalStock", inventory);
        var blocks = new JsonObject();
        for (BlockPos pos : fixture.watched) blocks.addProperty(pos.toShortString(), fixture.context.getWorld().getBlockState(pos).toString());
        evidence.add("physicalBlocks", blocks);
        Files.writeString(fixture.journal.resolveSibling(fixture.journal.getFileName() + ".observation-" + UUID.randomUUID() + ".json"),
                evidence.toString(), StandardOpenOption.CREATE_NEW);
    }

    private static void failed(Fixture fixture, Throwable failure) {
        try { evidence(fixture, failure); }
        catch (IOException | RuntimeException captureFailure) { failure.addSuppressed(captureFailure); }
        finally {
            try { fixture.colony.close(); }
            catch (IOException | RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
        }
    }

    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field); return values.has(item) ? values.get(item).getAsInt() : 0;
    }
    private static BlockPos position(JsonObject position) {
        return new BlockPos(position.get("x").getAsInt(), position.get("y").getAsInt(), position.get("z").getAsInt());
    }
}
