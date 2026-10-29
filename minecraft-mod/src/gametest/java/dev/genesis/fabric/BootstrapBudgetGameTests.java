package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.production.ToolCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;

/**
 * Finite bootstrap budgets, without trees, grass, extra food or accelerated crop growth.
 * The cross-tier lifecycle case declares one worn starter tool; the minimal-budget cases grant none.
 * Explicit NATIVE_LONG physiology isolates material planning from a zero-food starvation experiment.
 */
public final class BootstrapBudgetGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void sevenLogsAndExistingSticksFundWorkshopHoeAndTwoPlantsAcrossReopen(TestContext context) throws IOException {
        bootstrap(context, 7, 2);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void eightLogsWithoutSticksFundWorkshopHoeAndTwoPlantsAcrossReopen(TestContext context) throws IOException {
        bootstrap(context, 8, 0);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void wornStoneHoePreventsRedundantWoodenOrderThenBreaksAndIsReplaced(TestContext context) throws IOException {
        ItemStack starter = new ItemStack(Items.STONE_HOE);
        starter.setDamage(starter.getMaxDamage() - 5);
        Fixture fixture = fixture(context, 64, 0, 12, starter);
        LiveSettlement[] colony = {fixture.colony};
        boolean[] equipped = {false}, wornReopened = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertFiniteSupply(context, state, 64, 0, 12, starter);
                assertBalance(context, fixture.anchor, state);
                context.assertTrue(fixture.runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4,
                        "Cross-tier tool lifecycle exceeded the low-profile path budget");
                boolean wornStone = false, wornWood = false;
                for (var element : state.getAsJsonArray("residents")) {
                    JsonObject worker = element.getAsJsonObject();
                    int stoneUses = count(worker, "tools", ProductionCatalog.STONE_HOE);
                    int woodUses = count(worker, "tools", ProductionCatalog.WOODEN_HOE);
                    equipped[0] |= stoneUses > 0;
                    wornStone |= stoneUses > 0 && stoneUses < 5;
                    wornWood |= woodUses > 0 && woodUses < ToolCatalog.maxUses(ProductionCatalog.WOODEN_HOE);
                    if (count(state, "consumed", ProductionCatalog.STONE_HOE) == 0) {
                        var recipe = worker.get("recipe");
                        context.assertTrue(recipe == null || recipe.isJsonNull()
                                        || !ProductionCatalog.WOODEN_HOE.equals(recipe.getAsString()),
                                "A usable stone hoe did not prevent a redundant lower-tier order");
                    }
                }
                if (count(state, "consumed", ProductionCatalog.STONE_HOE) == 0)
                    context.assertTrue(count(state, "crafted", ProductionCatalog.WOODEN_HOE) == 0,
                            "The colony crafted a redundant wooden hoe while its stone hoe still worked");
                if (wornStone && !wornReopened[0]) {
                    reopenPaused(context, colony, fixture);
                    colony[0].setPaused(false);
                    wornReopened[0] = true;
                    return;
                }
                if (count(state, "consumed", ProductionCatalog.STONE_HOE) == 0 || !wornWood
                        || count(state, "consumed", ProductionCatalog.WHEAT_SEEDS) < 6) return;
                context.assertTrue(equipped[0] && wornReopened[0],
                        "The real worn stone hoe was not used and reopened before replacement");
                context.assertTrue(count(state, "consumed", ProductionCatalog.STONE_HOE) == 1
                                && count(state, "crafted", ProductionCatalog.WOODEN_HOE) == 1,
                        "A broken starter hoe did not lead to exactly one paid wooden replacement");
                context.assertTrue(plantedPlots(context, state) >= 6,
                        "The worn wooden replacement did not extend the real farm beyond the starter's five uses");
                assertTenAdults(context, state);
                reopenPaused(context, colony, fixture);
                assertFiniteSupply(context, colony[0].snapshot(), 64, 0, 12, starter);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException error) {
                done[0] = true; failed(context, colony[0], fixture, error); throw new RuntimeException(error);
            } catch (RuntimeException | Error failure) {
                done[0] = true; failed(context, colony[0], fixture, failure); throw failure;
            }
        });
        context.runAtTick(4400, () -> {
            if (done[0]) return;
            done[0] = true;
            timeout(context, colony[0], fixture, "Cross-tier tool lifecycle stalled: " + colony[0].status());
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void noSeedsOrGrassDoesNotRequestAHoeWhileOptionalConstructionContinues(TestContext context) throws IOException {
        Fixture fixture = fixture(context, 20, 0, 0);
        long[] workshopFinishedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick();
                JsonObject state = fixture.colony.snapshot();
                assertFiniteSupply(context, state, 20, 0, 0);
                assertBalance(context, fixture.anchor, state);
                context.assertTrue(fixture.runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4,
                        "No-seed bootstrap exceeded the low-profile path budget");
                context.assertTrue(count(state, "crafted", ProductionCatalog.WOODEN_HOE) == 0,
                        "A colony with no seeds or seed grass spent material on an unnecessary hoe");
                for (var element : state.getAsJsonArray("residents")) {
                    var recipe = element.getAsJsonObject().get("recipe");
                    context.assertTrue(recipe == null || recipe.isJsonNull()
                                    || !ProductionCatalog.WOODEN_HOE.equals(recipe.getAsString()),
                            "A colony with no seeds or seed grass requested an unnecessary hoe recipe");
                }
                if (workshopFinishedAt[0] < 0 && workshopReady(context, state))
                    workshopFinishedAt[0] = state.get("tick").getAsLong();
                if (workshopFinishedAt[0] < 0 || state.get("tick").getAsLong() - workshopFinishedAt[0] < 320) return;
                boolean optionalBuilt = !state.getAsJsonArray("built").isEmpty()
                        || state.getAsJsonArray("developmentPlan").asList().stream().map(element -> element.getAsJsonObject())
                        .anyMatch(cell -> !cell.get("project").getAsString().equals("WORKSHOP")
                                && state.getAsJsonArray("developmentBuilt").contains(cell.get("position")));
                context.assertTrue(optionalBuilt, "No-seed colony blocked optional construction after its workshop");
                assertTenAdults(context, state);
                fixture.colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException error) {
                done[0] = true; failed(context, fixture.colony, fixture, error); throw new RuntimeException(error);
            } catch (RuntimeException | Error failure) {
                done[0] = true; failed(context, fixture.colony, fixture, failure); throw failure;
            }
        });
        context.runAtTick(4400, () -> {
            if (done[0]) return;
            done[0] = true;
            timeout(context, fixture.colony, fixture,
                    "No-seed fixture stalled before the post-workshop observation: " + fixture.colony.status());
        });
    }

    private static void bootstrap(TestContext context, int logs, int sticks) throws IOException {
        Fixture fixture = fixture(context, logs, sticks, 2);
        LiveSettlement[] colony = {fixture.colony};
        boolean[] paidRecipeReopened = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertFiniteSupply(context, state, logs, sticks, 2);
                assertBalance(context, fixture.anchor, state);
                context.assertTrue(fixture.runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4,
                        "Finite bootstrap exceeded the low-profile path budget");
                if (!paidRecipeReopened[0]) {
                    for (var element : state.getAsJsonArray("residents")) {
                        JsonObject worker = element.getAsJsonObject();
                        if (!worker.get("task").getAsString().equals("CRAFT")
                                || !ProductionCatalog.WOODEN_HOE.equals(worker.get("recipe").getAsString())) continue;
                        context.assertTrue(count(worker, "cargo", ProductionCatalog.OAK_PLANKS) == 2
                                        && count(worker, "cargo", ProductionCatalog.STICK) == 2,
                                "Hoe work did not carry its real paid ingredients");
                        context.assertTrue(workshopReady(context, state), "Hoe work started without a complete real workshop");
                        reopenPaused(context, colony, fixture);
                        colony[0].setPaused(false);
                        paidRecipeReopened[0] = true;
                        return;
                    }
                }
                if (count(state, "consumed", ProductionCatalog.WHEAT_SEEDS) != 2) return;
                context.assertTrue(paidRecipeReopened[0], "Two plants bypassed the paid hoe recipe checkpoint");
                assertCompleted(context, fixture.anchor, state);
                // Check a normal disk reopen after completed planting twice, without advancing the colony.
                // This is checkpoint replay, not injected-failure or crash recovery evidence.
                for (int reopen = 0; reopen < 2; reopen++) {
                    reopenPaused(context, colony, fixture);
                    assertFiniteSupply(context, colony[0].snapshot(), logs, sticks, 2);
                    assertCompleted(context, fixture.anchor, colony[0].snapshot());
                }
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException error) {
                done[0] = true; failed(context, colony[0], fixture, error); throw new RuntimeException(error);
            } catch (RuntimeException | Error failure) {
                done[0] = true; failed(context, colony[0], fixture, failure); throw failure;
            }
        });
        context.runAtTick(4400, () -> {
            if (done[0]) return;
            done[0] = true;
            JsonObject state = colony[0].snapshot();
            timeout(context, colony[0], fixture, "Finite " + logs + "-log/" + sticks + "-stick bootstrap stalled: "
                    + colony[0].status() + "; crafted=" + state.get("crafted") + "; consumed=" + state.get("consumed")
                    + "; evidence beside " + fixture.journal.getFileName());
        });
    }

    private static Fixture fixture(TestContext context, int logs, int sticks, int seeds) throws IOException {
        return fixture(context, logs, sticks, seeds, ItemStack.EMPTY);
    }

    private static Fixture fixture(TestContext context, int logs, int sticks, int seeds, ItemStack starterHoe) throws IOException {
        BlockPos anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        var barrel = (BarrelBlockEntity) world.getBlockEntity(anchor);
        barrel.setStack(0, new ItemStack(Items.OAK_LOG, logs));
        if (seeds > 0) barrel.setStack(1, new ItemStack(Items.WHEAT_SEEDS, seeds));
        if (sticks > 0) barrel.setStack(2, new ItemStack(Items.STICK, sticks));
        if (!starterHoe.isEmpty()) barrel.setStack(3, starterHoe.copy());
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("bootstrap-budget-" + logs + "-" + sticks + "-" + UUID.randomUUID() + ".json");
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        var colony = LiveSettlement.create(world, anchor, 10, journal);
        var fixture = new Fixture(colony, anchor, journal, runtime);
        try {
            colony.setPerformanceRuntime(runtime);
            colony.setPaused(true);
            colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
            colony.develop();
            assertTenAdults(context, colony.snapshot());
            assertFiniteSupply(context, colony.snapshot(), logs, sticks, seeds, starterHoe);
            colony.setPaused(false);
            return fixture;
        } catch (IOException | RuntimeException | Error failure) {
            failed(context, colony, fixture, failure); throw failure;
        }
    }

    private static void reopenPaused(TestContext context, LiveSettlement[] colony, Fixture fixture) throws IOException {
        colony[0].close();
        WorldTransactionStore store = WorldTransactionStore.open(fixture.journal);
        context.assertTrue(store.pending().isEmpty(), "Completed bootstrap checkpoint retained pending world operations");
        JsonObject saved = store.state();
        saved.addProperty("paused", true);
        // Publish ownership before assertions so their failure still closes the new live instance.
        colony[0] = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
        context.assertTrue(colony[0].snapshot().equals(saved), "Disk reopen changed paid work, cargo, needs or accounting");
        assertBalance(context, fixture.anchor, colony[0].snapshot());
        colony[0].setPerformanceRuntime(fixture.runtime);
    }

    private static void assertCompleted(TestContext context, BlockPos anchor, JsonObject state) {
        context.assertTrue(workshopReady(context, state), "Finite budget did not finish the physical workshop");
        context.assertTrue(count(state, "crafted", ProductionCatalog.WOODEN_HOE) == 1,
                "Finite budget did not produce exactly one paid first hoe");
        context.assertTrue(count(state, "consumed", ProductionCatalog.WHEAT_SEEDS) == 2 && plantedPlots(context, state) == 2,
                "The two paid seeds do not correspond to two real wheat plants on farmland");
        assertTenAdults(context, state);
        assertBalance(context, anchor, state);
    }

    private static void assertTenAdults(TestContext context, JsonObject state) {
        context.assertTrue(state.getAsJsonArray("residents").size() == 10, "Bootstrap changed its ten-person population");
        for (var element : state.getAsJsonArray("residents"))
            context.assertTrue(element.getAsJsonObject().get("health").getAsDouble() > 90,
                    "Bootstrap did not keep its ten workers healthy");
        var people = state.getAsJsonObject("society").getAsJsonArray("people");
        context.assertTrue(people.size() == 10, "Bootstrap changed its ten adult biographies");
        for (var element : people) {
            JsonObject person = element.getAsJsonObject();
            context.assertTrue(person.get("alive").getAsBoolean()
                            && person.getAsJsonObject("biology").get("ageMonths").getAsInt() >= BiologicalProfile.ADULT_AGE_MONTHS,
                    "Finite bootstrap requires ten living adults");
        }
    }

    private static void assertFiniteSupply(TestContext context, JsonObject state, int logs, int sticks, int seeds) {
        assertFiniteSupply(context, state, logs, sticks, seeds, ItemStack.EMPTY);
    }

    private static void assertFiniteSupply(TestContext context, JsonObject state, int logs, int sticks, int seeds,
                                           ItemStack starterHoe) {
        context.assertTrue(state.getAsJsonObject("needs").get("profile").getAsString().equals("NATIVE_LONG"),
                "Finite material fixture changed its declared physiological profile");
        var expected = new JsonObject();
        expected.addProperty(ProductionCatalog.OAK_LOG, logs);
        if (seeds > 0) expected.addProperty(ProductionCatalog.WHEAT_SEEDS, seeds);
        if (sticks > 0) expected.addProperty(ProductionCatalog.STICK, sticks);
        if (!starterHoe.isEmpty()) expected.addProperty(Registries.ITEM.getId(starterHoe.getItem()).toString(), starterHoe.getCount());
        context.assertTrue(expected.equals(state.getAsJsonObject("initialItems")), "Fixture changed its exact finite starting inventory");
        context.assertTrue(state.getAsJsonObject("produced").size() == 0
                        && state.getAsJsonObject("imported").size() == 0 && state.getAsJsonObject("exported").size() == 0,
                "Finite bootstrap obtained or transferred extra resources instead of using its declared budget");
    }

    private static boolean workshopReady(TestContext context, JsonObject state) {
        var cells = state.getAsJsonArray("developmentPlan").asList().stream().map(element -> element.getAsJsonObject())
                .filter(cell -> cell.get("project").getAsString().equals("WORKSHOP")).toList();
        return !cells.isEmpty() && cells.stream().allMatch(cell -> state.getAsJsonArray("developmentBuilt").contains(cell.get("position"))
                && Registries.BLOCK.getId(context.getWorld().getBlockState(position(cell.getAsJsonObject("position"))).getBlock())
                .toString().equals(cell.get("block").getAsString()));
    }

    private static long plantedPlots(TestContext context, JsonObject state) {
        return state.getAsJsonArray("farmPlots").asList().stream().map(plot -> position(plot.getAsJsonObject())).distinct()
                .filter(soil -> context.getWorld().getBlockState(soil).isOf(Blocks.FARMLAND)
                        && context.getWorld().getBlockState(soil.up()).isOf(Blocks.WHEAT)).count();
    }

    private static Map<String, Integer> barrelItems(TestContext context, BlockPos anchor) {
        var result = new HashMap<String, Integer>();
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        context.assertTrue(barrel != null, "Bootstrap barrel disappeared");
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack stack = barrel.getStack(slot);
            if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        return result;
    }

    private static void assertBalance(TestContext context, BlockPos anchor, JsonObject state) {
        var actual = barrelItems(context, anchor);
        for (var element : state.getAsJsonArray("residents")) {
            var resident = element.getAsJsonObject();
            resident.getAsJsonObject("cargo").entrySet().forEach(entry -> actual.merge(entry.getKey(), entry.getValue().getAsInt(), Integer::sum));
            // Saved tool values are remaining durability; each key represents one physical tool.
            resident.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        var items = new HashSet<>(actual.keySet());
        for (String field : new String[]{"initialItems", "produced", "crafted", "consumed", "imported", "exported"})
            items.addAll(state.getAsJsonObject(field).keySet());
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Finite bootstrap resource imbalance for " + item
                    + ": expected " + expected + ", actual " + actual.getOrDefault(item, 0));
        }
    }

    private static int count(JsonObject object, String field, String item) {
        JsonObject values = object.getAsJsonObject(field);
        return values.has(item) ? values.get(item).getAsInt() : 0;
    }

    private static BlockPos position(JsonObject position) {
        return new BlockPos(position.get("x").getAsInt(), position.get("y").getAsInt(), position.get("z").getAsInt());
    }

    private static void timeout(TestContext context, LiveSettlement colony, Fixture fixture, String diagnostic) {
        try { context.assertTrue(false, diagnostic); }
        catch (RuntimeException | Error failure) {
            failed(context, colony, fixture, failure); throw failure;
        }
    }

    /** Preserve the actual last state and barrel before close can capture positions or checkpoint the journal. */
    private static void failed(TestContext context, LiveSettlement colony, Fixture fixture, Throwable failure) {
        try {
            var evidence = new JsonObject();
            evidence.addProperty("kind", "Finite-budget Fabric GameTest fixture; not natural-world survival evidence");
            evidence.addProperty("outcome", "FAILED");
            evidence.addProperty("diagnostic", failure.toString());
            evidence.addProperty("capturedBeforeCleanup", true);
            evidence.addProperty("worldTick", context.getWorld().getTime());
            evidence.add("snapshot", colony.snapshot());
            var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(fixture.anchor);
            evidence.addProperty("actualBarrelAvailable", barrel != null);
            if (barrel != null) {
                var actual = new JsonObject();
                barrelItems(context, fixture.anchor).forEach(actual::addProperty);
                evidence.add("actualBarrelItemCounts", actual);
                var slots = new com.google.gson.JsonArray();
                for (int slot = 0; slot < barrel.size(); slot++) {
                    ItemStack stack = barrel.getStack(slot);
                    if (stack.isEmpty()) continue;
                    var item = new JsonObject();
                    item.addProperty("slot", slot); item.addProperty("item", Registries.ITEM.getId(stack.getItem()).toString());
                    item.addProperty("count", stack.getCount()); item.addProperty("damage", stack.getDamage());
                    slots.add(item);
                }
                evidence.add("actualBarrelSlots", slots);
            }
            Path destination = fixture.journal.resolveSibling(fixture.journal.getFileName() + ".failure-" + UUID.randomUUID() + ".json");
            Files.writeString(destination, evidence + "\n", java.nio.charset.StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException | RuntimeException | Error captureFailure) { failure.addSuppressed(captureFailure); }
        try { colony.close(); }
        catch (IOException | RuntimeException | Error closeFailure) { failure.addSuppressed(closeFailure); }
    }

    private record Fixture(LiveSettlement colony, BlockPos anchor, Path journal, PerformanceRuntime runtime) { }
}
