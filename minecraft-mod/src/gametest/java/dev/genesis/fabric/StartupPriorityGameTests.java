package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.FarmlandBlock;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.UUID;

/** Finite real starting inventory: no trees, added food, forced crop growth or granted tools. */
public final class StartupPriorityGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void tenLogsAndTwoSeedsFundWorkshopHoeAndPlantingAcrossPaidRecipeReopen(TestContext context) throws IOException {
        finiteBootstrap(context, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void villageStartFundsFarmingBeforeTheFirstTickAndSurvivesPaidRecipeReopen(TestContext context) throws IOException {
        finiteBootstrap(context, true);
    }

    private void finiteBootstrap(TestContext context, boolean fromStart) throws IOException {
        Fixture fixture = fixture(context, 10, 2, false, false, true, fromStart);
        if (fromStart) {
            JsonObject initial = fixture.colony.snapshot();
            context.assertTrue(initial.get("tick").getAsLong() == 0 && initial.get("developing").getAsBoolean()
                            && initial.getAsJsonObject("needs").get("profile").getAsString().equals("NATIVE_LONG")
                            && initial.getAsJsonObject("society").getAsJsonObject("config").get("ticksPerMonth").getAsInt() == 24_000,
                    "Village start omitted its explicit farming, physiology or calendar before the first tick");
            context.assertTrue(initial.equals(WorldTransactionStore.open(fixture.journal).state()),
                    "The initial durable state did not contain the complete village setup");
        }
        LiveSettlement[] colony = {fixture.colony};
        boolean[] reopened = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertBalance(context, fixture.anchor, state);
                assertBudget(context, fixture.runtime);
                if (!usableHoe(context, fixture.anchor, state)) {
                    context.assertTrue(state.getAsJsonArray("built").isEmpty() && !granaryBuilt(state),
                            "Optional construction consumed material before the first usable hoe");
                }
                if (!reopened[0]) {
                    for (var element : state.getAsJsonArray("residents")) {
                        JsonObject worker = element.getAsJsonObject();
                        if (worker.get("task").getAsString().equals("CRAFT")
                                && ProductionCatalog.WOODEN_HOE.equals(worker.get("recipe").getAsString())) {
                            context.assertTrue(count(worker, "cargo", ProductionCatalog.OAK_PLANKS) == 2
                                            && count(worker, "cargo", ProductionCatalog.STICK) == 2,
                                    "Hoe recipe did not hold its real paid ingredients");
                            colony[0] = reopen(context, colony[0], fixture);
                            reopened[0] = true;
                            return;
                        }
                    }
                }
                if (count(state, "consumed", ProductionCatalog.WHEAT_SEEDS) == 0) return;
                context.assertTrue(reopened[0] && workshopReady(context, state)
                                && count(state, "crafted", ProductionCatalog.WOODEN_HOE) >= 1,
                        "Planting bypassed the paid workshop/tool bootstrap");
                boolean crop = state.getAsJsonArray("farmPlots").asList().stream().anyMatch(plot -> {
                    BlockPos soil = position(plot.getAsJsonObject());
                    return context.getWorld().getBlockState(soil).isOf(Blocks.FARMLAND)
                            && context.getWorld().getBlockState(soil.up()).isOf(Blocks.WHEAT);
                });
                context.assertTrue(crop, "A seed was consumed without a real crop on farmland");
                context.assertTrue(count(state, "produced", ProductionCatalog.OAK_LOG) == 0,
                        "Finite-wood bootstrap silently acquired more logs");
                context.assertTrue(state.getAsJsonArray("residents").size() == 10, "Bootstrap changed population");
                for (var worker : state.getAsJsonArray("residents"))
                    context.assertTrue(worker.getAsJsonObject().get("health").getAsDouble() > 90,
                            "Finite bootstrap did not keep its ten workers healthy");
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(4400, () -> context.assertTrue(done[0],
                "Finite bootstrap stalled before paid farming: " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void unsuitableVillageSiteDoesNotCreateJournalResidentsOrSpendBarrelItems(TestContext context) throws IOException {
        BlockPos anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        var barrel = (BarrelBlockEntity) world.getBlockEntity(anchor);
        barrel.setStack(0, new ItemStack(Items.OAK_LOG, 10));
        barrel.setStack(1, new ItemStack(Items.WHEAT_SEEDS, 2));
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("unsuitable-village-" + UUID.randomUUID() + ".json");
        var box = new net.minecraft.util.math.Box(anchor).expand(25);
        int before = world.getEntitiesByClass(dev.genesis.fabric.live.LiveResident.class, box, resident -> true).size();
        boolean refused = false;
        try (var unexpected = LiveSettlement.establish(world, anchor, 10, journal)) {
            context.assertTrue(false, "Dry site unexpectedly accepted village farming");
        } catch (IllegalArgumentException expected) { refused = true; }
        context.assertTrue(refused && !Files.exists(journal)
                        && world.getEntitiesByClass(dev.genesis.fabric.live.LiveResident.class, box, resident -> true).size() == before,
                "Failed preflight left a journal or physical residents");
        context.assertTrue(barrel.getStack(0).isOf(Items.OAK_LOG) && barrel.getStack(0).getCount() == 10
                        && barrel.getStack(1).isOf(Items.WHEAT_SEEDS) && barrel.getStack(1).getCount() == 2,
                "Failed village start changed the player's real inventory");
        // A supported camp remains a separate opt-in on this same dry terrain.
        try (var camp = LiveSettlement.create(world, anchor, 1, journal)) {
            context.assertTrue(!camp.snapshot().get("developing").getAsBoolean()
                            && camp.snapshot().getAsJsonObject("needs").get("profile").getAsString().equals("LEGACY"),
                    "Legacy camp behavior changed with the explicit village mode");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void noSeedsDoesNotHoldOptionalConstructionWaitingForAFarmTool(TestContext context) throws IOException {
        optionalWorkContinues(context, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4500)
    public void readyFarmlandWithSeedsDoesNotRequireAnUnneededHoe(TestContext context) throws IOException {
        optionalWorkContinues(context, true);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1200)
    public void knownStumpIsFundedBeforeConstructionAndCarriedSaplingSurvivesReopen(TestContext context) throws IOException {
        Fixture fixture = fixture(context, 10, 2, false, true, true);
        LiveSettlement[] colony = {fixture.colony};
        boolean[] reopened = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertBalance(context, fixture.anchor, state);
                assertBudget(context, fixture.runtime);
                if (!reopened[0]) {
                    for (var element : state.getAsJsonArray("residents")) {
                        JsonObject worker = element.getAsJsonObject();
                        if (!worker.get("task").getAsString().equals("PLANT")) continue;
                        context.assertTrue(count(worker, "cargo", "minecraft:oak_sapling") == 1
                                        && count(state, "consumed", "minecraft:oak_sapling") == 0
                                        && count(state, "consumed", ProductionCatalog.OAK_LOG) == 0,
                                "Replanting waited until construction had already spent the first timber");
                        colony[0] = reopen(context, colony[0], fixture);
                        reopened[0] = true;
                        return;
                    }
                }
                if (count(state, "consumed", "minecraft:oak_sapling") == 0) return;
                context.assertTrue(reopened[0] && count(state, "consumed", "minecraft:oak_sapling") == 1
                                && context.getWorld().getBlockState(fixture.stump).isOf(Blocks.OAK_SAPLING),
                        "The carried real sapling was not planted exactly once");
                context.assertTrue(state.getAsJsonArray("replantSites").isEmpty(), "Completed stump remained pending");
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(1100, () -> context.assertTrue(done[0], "Early replant stalled: " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1000)
    public void ordinaryColonyStillSpendsItsLogOnAShelterWithoutDeveloping(TestContext context) throws IOException {
        Fixture fixture = fixture(context, 1, 0, false, false, false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick();
                JsonObject state = fixture.colony.snapshot();
                assertBalance(context, fixture.anchor, state);
                if (state.getAsJsonArray("built").isEmpty()) return;
                context.assertTrue(!state.get("developing").getAsBoolean()
                                && count(state, "consumed", ProductionCatalog.OAK_LOG) == 1,
                        "Bootstrap silently enabled development or changed ordinary shelter payment");
                context.assertTrue(context.getWorld().getBlockState(position(state.getAsJsonArray("built").get(0).getAsJsonObject()))
                                .isOf(Blocks.OAK_LOG), "Recorded ordinary construction has no physical log");
                fixture.colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(900, () -> context.assertTrue(done[0], "Bootstrap barrier reached a non-developing colony"));
    }

    private static void optionalWorkContinues(TestContext context, boolean farmland) throws IOException {
        Fixture fixture = fixture(context, 20, farmland ? 64 : 0, farmland, false, true);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick();
                JsonObject state = fixture.colony.snapshot();
                assertBalance(context, fixture.anchor, state);
                assertBudget(context, fixture.runtime);
                if (!granaryBuilt(state) && state.getAsJsonArray("built").isEmpty()) return;
                context.assertTrue(workshopReady(context, state), "Optional construction bypassed the first workshop");
                if (farmland) {
                    context.assertTrue(count(state, "consumed", ProductionCatalog.WHEAT_SEEDS) > 0
                                    && count(state, "crafted", ProductionCatalog.WOODEN_HOE) == 0
                                    && stored(context, fixture.anchor, ProductionCatalog.WHEAT_SEEDS) > 0,
                            "Ready farmland fabricated a hoe prerequisite or exhausted the seed fixture");
                } else {
                    context.assertTrue(count(state, "initialItems", ProductionCatalog.WHEAT_SEEDS) == 0
                                    && count(state, "produced", ProductionCatalog.WHEAT_SEEDS) == 0,
                            "No-seed guard test obtained hidden seeds");
                }
                fixture.colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(4400, () -> context.assertTrue(done[0],
                "Farm-tool guard blocked optional work with no actual hoe prerequisite: " + fixture.colony.status()));
    }

    private static Fixture fixture(TestContext context, int logs, int seeds, boolean farmland,
                                   boolean sapling, boolean developing) throws IOException {
        return fixture(context, logs, seeds, farmland, sapling, developing, false);
    }

    private static Fixture fixture(TestContext context, int logs, int seeds, boolean farmland,
                                   boolean sapling, boolean developing, boolean fromStart) throws IOException {
        BlockPos anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        var stock = (BarrelBlockEntity) world.getBlockEntity(anchor);
        stock.setStack(0, new ItemStack(Items.OAK_LOG, logs));
        if (seeds > 0) stock.setStack(1, new ItemStack(Items.WHEAT_SEEDS, seeds));
        if (sapling) stock.setStack(2, new ItemStack(Items.OAK_SAPLING));
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("startup-priority-" + UUID.randomUUID() + ".json");
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        var colony = fromStart ? LiveSettlement.establish(world, anchor, 10, journal)
                : LiveSettlement.create(world, anchor, developing ? 10 : 1, journal);
        colony.setPerformanceRuntime(runtime);
        if (developing && !fromStart) colony.develop();
        JsonObject state = colony.snapshot();
        if (farmland) for (var plot : state.getAsJsonArray("farmPlots")) {
            world.setBlockState(position(plot.getAsJsonObject()),
                    Blocks.FARMLAND.getDefaultState().with(FarmlandBlock.MOISTURE, 7));
        }
        BlockPos stump = null;
        if (sapling) {
            // A controlled remembered-stump fixture, outside every current plan; not newly discovered knowledge.
            var occupied = new HashSet<String>();
            for (var cell : state.getAsJsonArray("shelterBlocks")) occupied.add(column(position(cell.getAsJsonObject())));
            for (var cell : state.getAsJsonArray("developmentPlan")) occupied.add(column(position(cell.getAsJsonObject().getAsJsonObject("position"))));
            for (var cell : state.getAsJsonArray("farmPlots")) occupied.add(column(position(cell.getAsJsonObject())));
            for (int distance = 5; distance <= 14 && stump == null; distance++) {
                BlockPos candidate = anchor.add(distance, 0, -8);
                if (!occupied.contains(column(candidate))) stump = candidate;
            }
            context.assertTrue(stump != null, "Fixture has no unreserved remembered stump");
            colony.close();
            WorldTransactionStore store = WorldTransactionStore.open(journal);
            JsonObject saved = store.state();
            saved.getAsJsonArray("replantSites").add(position(stump));
            store.updateState(saved);
            colony = LiveSettlement.open(world.getServer(), journal);
            colony.setPerformanceRuntime(runtime);
        }
        colony.setPaused(false);
        return new Fixture(colony, anchor, stump, journal, runtime);
    }

    private static LiveSettlement reopen(TestContext context, LiveSettlement colony, Fixture fixture) throws IOException {
        colony.close();
        JsonObject saved = WorldTransactionStore.open(fixture.journal).state();
        saved.addProperty("paused", true);
        LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
        context.assertTrue(restored.snapshot().equals(saved), "Reopen changed paid work, cargo or resource accounting");
        assertBalance(context, fixture.anchor, restored.snapshot());
        restored.setPerformanceRuntime(fixture.runtime);
        restored.setPaused(false);
        return restored;
    }

    private static boolean workshopReady(TestContext context, JsonObject state) {
        var built = state.getAsJsonArray("developmentBuilt");
        return state.getAsJsonArray("developmentPlan").asList().stream()
                .map(element -> element.getAsJsonObject()).filter(cell -> cell.get("project").getAsString().equals("WORKSHOP"))
                .allMatch(cell -> built.contains(cell.get("position")) && Registries.BLOCK.getId(context.getWorld()
                        .getBlockState(position(cell.getAsJsonObject("position"))).getBlock()).toString().equals(cell.get("block").getAsString()));
    }

    private static boolean granaryBuilt(JsonObject state) {
        return state.getAsJsonArray("developmentPlan").asList().stream().map(element -> element.getAsJsonObject())
                .anyMatch(cell -> cell.get("project").getAsString().equals("GRANARY")
                        && state.getAsJsonArray("developmentBuilt").contains(cell.get("position")));
    }

    private static boolean usableHoe(TestContext context, BlockPos anchor, JsonObject state) {
        if (stored(context, anchor, ProductionCatalog.WOODEN_HOE) > 0) return true;
        return state.getAsJsonArray("residents").asList().stream().map(element -> element.getAsJsonObject())
                .anyMatch(worker -> worker.get("health").getAsDouble() > 0
                        && count(worker, "tools", ProductionCatalog.WOODEN_HOE) > 0);
    }

    private static int stored(TestContext context, BlockPos anchor, String item) {
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        int count = 0;
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack stack = barrel.getStack(slot);
            if (!stack.isEmpty() && Registries.ITEM.getId(stack.getItem()).toString().equals(item)) count += stack.getCount();
        }
        return count;
    }

    private static void assertBudget(TestContext context, PerformanceRuntime runtime) {
        context.assertTrue(runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4,
                "Bootstrap exceeded low-profile path budget");
    }

    private static void assertBalance(TestContext context, BlockPos anchor, JsonObject state) {
        var actual = new HashMap<String, Integer>();
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack stack = barrel.getStack(slot);
            if (!stack.isEmpty()) actual.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        for (var element : state.getAsJsonArray("residents")) {
            var resident = element.getAsJsonObject();
            resident.getAsJsonObject("cargo").entrySet().forEach(entry -> actual.merge(entry.getKey(), entry.getValue().getAsInt(), Integer::sum));
            resident.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        var items = new HashSet<>(actual.keySet());
        for (String field : new String[]{"initialItems", "produced", "crafted", "consumed", "imported", "exported"})
            items.addAll(state.getAsJsonObject(field).keySet());
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Startup resource imbalance for " + item);
        }
    }

    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field);
        return values.has(item) ? values.get(item).getAsInt() : 0;
    }

    private static BlockPos position(JsonObject position) {
        return new BlockPos(position.get("x").getAsInt(), position.get("y").getAsInt(), position.get("z").getAsInt());
    }

    private static JsonObject position(BlockPos position) {
        var result = new JsonObject();
        result.addProperty("x", position.getX()); result.addProperty("y", position.getY()); result.addProperty("z", position.getZ());
        return result;
    }

    private static String column(BlockPos pos) { return pos.getX() + ":" + pos.getZ(); }

    private record Fixture(LiveSettlement colony, BlockPos anchor, BlockPos stump, Path journal, PerformanceRuntime runtime) { }
}
