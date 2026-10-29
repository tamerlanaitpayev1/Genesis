package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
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
import java.util.Map;
import java.util.Set;

/** Development runs against real inventories, crops, navigation and the production save path. */
public final class DevelopmentGameTests implements FabricGameTest {
    private static final String PREFIX = "minecraft:";
    private static final Set<String> DEVELOPMENT_FIELDS = Set.of("developing", "farmPlots", "developmentPlan",
            "developmentBuilt", "crafted");
    private static final Set<String> EXCHANGE_FIELDS = Set.of("imported", "exported", "exchangeInput", "exchangeOutput", "exportReserves");
    private static final Map<String, Map<String, Integer>> INPUTS = Map.of(
            "oak_planks", Map.of("oak_log", 1),
            "stick", Map.of("oak_planks", 2),
            "crafting_table", Map.of("oak_planks", 4),
            "wooden_axe", Map.of("oak_planks", 3, "stick", 2),
            "wooden_hoe", Map.of("oak_planks", 2, "stick", 2),
            "bread", Map.of("wheat", 3));
    private static final Set<String> INTERRUPT_TASKS = Set.of("TILL", "PLANT_WHEAT", "WHEAT", "CRAFT", "BUILD_EXTRA");
    private static final Set<String> RECOVER_TASKS = Set.of("TILL", "PLANT_WHEAT", "WHEAT", "TAKE_RECIPE", "BUILD_EXTRA");

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 16100)
    public void wheatCyclesBreadAndBuildingsConserveThroughInterruptedWork(TestContext context) throws Exception {
        BlockPos barrel = prepareDevelopment(context, false);
        var world = context.getWorld();
        var journal = freshJournal(context, "development-cycle");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 1, journal)};
        context.assertTrue(!colony[0].snapshot().get("developing").getAsBoolean(), "Development must be opt-in");
        colony[0].develop();
        colony[0].setPaused(false);
        context.assertTrue(count(colony[0].snapshot(), "initialItems", "wheat_seeds") == 32,
                "Real starter seeds must be recorded as initial inventory");
        var interrupted = new HashSet<String>();
        var recovered = new HashSet<String>();
        var failureField = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        failureField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var saveFailures = (java.util.concurrent.atomic.AtomicReference<IOException>) failureField.get(world.getServer());
        var harvested = new HashMap<BlockPos, Integer>();
        var replanted = new HashMap<BlockPos, Integer>();
        var crafts = new HashSet<String>();
        boolean[] breadSeen = {false};
        boolean[] growthArmed = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                var mature = new HashSet<BlockPos>();
                for (var entry : before.getAsJsonArray("farmPlots")) {
                    BlockPos crop = pos(entry.getAsJsonObject()).up();
                    if (world.getBlockState(crop).isOf(Blocks.WHEAT)
                            && world.getBlockState(crop).get(CropBlock.AGE) == 7) mature.add(crop);
                }
                JsonObject workerBefore = before.getAsJsonArray("residents").get(0).getAsJsonObject();
                String taskBefore = workerBefore.get("task").getAsString();
                int finishAt = taskBefore.equals("CRAFT") ? 23 : taskBefore.equals("TILL") ? 19 : 11;
                if (RECOVER_TASKS.contains(taskBefore) && workerBefore.get("work").getAsInt() == finishAt
                        && !recovered.contains(taskBefore)) {
                    colony[0] = recoverFailedCommit(context, colony[0], journal, saveFailures, taskBefore);
                    colony[0].setPaused(false);
                    recovered.add(taskBefore);
                } else colony[0].tick();
                JsonObject state = colony[0].snapshot();
                checkCraft(context, before, state, crafts);
                assertConserved(context, barrel, state);
                if (!state.getAsJsonArray("farmPlots").isEmpty()) {
                    boolean allPlanted = true;
                    for (var entry : state.getAsJsonArray("farmPlots")) {
                        allPlanted &= world.getBlockState(pos(entry.getAsJsonObject()).up()).isOf(Blocks.WHEAT);
                    }
                    growthArmed[0] |= allPlanted;
                }
                boolean wheatProduced = count(state, "produced", "wheat") > count(before, "produced", "wheat");
                for (var entry : state.getAsJsonArray("farmPlots")) {
                    BlockPos crop = pos(entry.getAsJsonObject()).up();
                    var cropState = world.getBlockState(crop);
                    if (wheatProduced && mature.contains(crop)
                            && (!cropState.isOf(Blocks.WHEAT) || cropState.get(CropBlock.AGE) < 7)) {
                        harvested.merge(crop, 1, Integer::sum);
                    }
                    if (cropState.isOf(Blocks.WHEAT) && cropState.get(CropBlock.AGE) == 0
                            && harvested.getOrDefault(crop, 0) > replanted.getOrDefault(crop, 0)) {
                        replanted.put(crop, harvested.get(crop));
                    }
                    // Accelerate only native growth calls: no crop, food or seed is inserted by the test.
                    // This tests repeated production, not survival at the default random-tick rate.
                    if (growthArmed[0] && harvested.getOrDefault(crop, 0) < 2
                            && context.getTick() % 20 == 0 && cropState.isOf(Blocks.WHEAT)) {
                        for (int i = 0; i < 64 && world.getBlockState(crop).isOf(Blocks.WHEAT)
                                && world.getBlockState(crop).get(CropBlock.AGE) < 7; i++) {
                            world.getBlockState(crop).randomTick(world, crop, world.random);
                        }
                    }
                }
                breadSeen[0] |= held(context, barrel, state, "bread") > 0;
                JsonObject person = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                String task = person.get("task").getAsString();
                if (INTERRUPT_TASKS.contains(task) && person.get("work").getAsInt() > 0 && interrupted.add(task)) {
                    colony[0] = reopenUnchanged(context, colony[0], journal);
                    colony[0].setPaused(false);
                    state = colony[0].snapshot();
                }
                boolean repeatedCrop = replanted.values().stream().anyMatch(cycles -> cycles >= 2);
                boolean buildings = state.getAsJsonArray("developmentBuilt").size()
                        == state.getAsJsonArray("developmentPlan").size();
                if (!repeatedCrop || !breadSeen[0] || count(state, "consumed", "bread") == 0
                        || !buildings || !interrupted.containsAll(INTERRUPT_TASKS) || !recovered.containsAll(RECOVER_TASKS)
                        || !crafts.containsAll(INPUTS.keySet())) return;
                assertBuildings(context, state);
                context.assertTrue(person.get("health").getAsDouble() > 90, "Worker failed while developing");
                JsonObject metrics = new JsonObject();
                metrics.addProperty("serverTestTicks", context.getTick());
                metrics.addProperty("maxRepeatedHarvestAndReplant", replanted.values().stream().mapToInt(Integer::intValue).max().orElse(0));
                metrics.addProperty("nativeCropGrowth", "up to 64 vanilla randomTick calls per crop every 20 game ticks");
                metrics.addProperty("interruptedTasks", interrupted.toString());
                metrics.addProperty("recoveredCommitFailures", recovered.toString());
                metrics.add("finalState", state);
                Files.writeString(world.getServer().getSavePath(WorldSavePath.ROOT)
                        .resolve("genesis-gametest/development-metrics.json"), metrics.toString());
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(16000, () -> context.assertTrue(done[0], "Development stalled: tasks=" + interrupted
                + ", recovered=" + recovered + ", crafts=" + crafts + ", cycles=" + replanted.values() + ", " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 16100)
    public void damagedToolsPersistBreakAndAreReplacedWithoutDuplication(TestContext context) throws IOException {
        BlockPos barrel = prepareDevelopment(context, true);
        var journal = freshJournal(context, "tool-durability");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].develop();
        colony[0].setPaused(false);
        var damagedReloaded = new HashSet<String>();
        var wornReplacementReloaded = new HashSet<String>();
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                var tools = state.getAsJsonArray("residents").get(0).getAsJsonObject().getAsJsonObject("tools");
                for (String tool : Set.of("wooden_axe", "wooden_hoe")) {
                    int remaining = tools.has(PREFIX + tool) ? tools.get(PREFIX + tool).getAsInt() : 0;
                    if (remaining == 1 && count(state, "consumed", tool) == 0 && damagedReloaded.add(tool)) {
                        colony[0] = reopenUnchanged(context, colony[0], journal);
                        context.assertTrue(colony[0].snapshot().getAsJsonArray("residents").get(0).getAsJsonObject()
                                .getAsJsonObject("tools").get(PREFIX + tool).getAsInt() == 1,
                                "Reload repaired the damaged " + tool);
                        colony[0].setPaused(false);
                    }
                    int maximum = (tool.equals("wooden_axe") ? Items.WOODEN_AXE : Items.WOODEN_HOE)
                            .getDefaultStack().getMaxDamage();
                    if (count(state, "crafted", tool) > 0 && remaining > 1 && remaining < maximum
                            && wornReplacementReloaded.add(tool)) {
                        colony[0] = reopenUnchanged(context, colony[0], journal);
                        colony[0].setPaused(false);
                    }
                }
                if (damagedReloaded.size() != 2 || wornReplacementReloaded.size() != 2
                        || count(state, "consumed", "wooden_axe") != 1
                        || count(state, "consumed", "wooden_hoe") != 1) return;
                context.assertTrue(count(state, "initialItems", "wooden_axe") == 1
                        && count(state, "initialItems", "wooden_hoe") == 1, "Starter tools were not counted");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(16000, () -> context.assertTrue(done[0], "Tool lifecycle stalled: damaged="
                + damagedReloaded + ", replacements=" + wornReplacementReloaded + ", " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void versionOneWorldMigratesWithoutChangingResourcesOrEnablingDevelopment(TestContext context) throws IOException {
        BlockPos barrel = SettlementFixture.prepare(context);
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) context.getWorld().getBlockEntity(barrel)).setStack(0, new ItemStack(Items.OAK_LOG, 7));
        JsonObject original;
        int currentVersion;
        try (var current = LiveSettlement.create(context.getWorld(), barrel, 2, freshJournal(context, "migration-original"))) {
            currentVersion = current.snapshot().get("version").getAsInt();
            original = legacyProjection(current.snapshot());
        }
        original.addProperty("paused", true);
        original.addProperty("tick", 700);
        Path legacy = freshJournal(context, "version-one");
        WorldTransactionStore.create(legacy, original);
        JsonObject upgraded;
        try (var loaded = LiveSettlement.open(context.getWorld().getServer(), legacy)) {
            upgraded = loaded.snapshot();
            context.assertTrue(upgraded.get("version").getAsInt() == currentVersion, "Legacy version was not upgraded");
            context.assertTrue(legacyProjection(upgraded).equals(original), "Migration changed existing colony state");
            context.assertTrue(!upgraded.get("developing").getAsBoolean(), "Migration enabled development without a request");
            context.assertTrue(upgraded.getAsJsonArray("farmPlots").isEmpty()
                    && upgraded.getAsJsonArray("developmentPlan").isEmpty()
                    && upgraded.getAsJsonArray("developmentBuilt").isEmpty()
                    && upgraded.getAsJsonObject("crafted").isEmpty() && upgraded.get("smelter").isJsonNull(),
                    "Migration invented resources or enabled smelting");
            assertNewlyInitializedBiographies(context, upgraded, original.get("tick").getAsLong());
            assertConserved(context, barrel, upgraded);
        }
        context.assertTrue(WorldTransactionStore.open(legacy).state().get("version").getAsInt() == currentVersion,
                "Saving the migrated colony did not persist the current schema");
        try (var loaded = LiveSettlement.open(context.getWorld().getServer(), legacy)) {
            context.assertTrue(loaded.snapshot().equals(upgraded), "Migration was not idempotent");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 3100)
    public void urgentNeedsInterruptFarmingAndCargoDeliveryWithoutLosingItems(TestContext context) throws IOException {
        BlockPos barrel = prepareDevelopment(context, false);
        var world = context.getWorld();
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(1, new ItemStack(Items.WOODEN_HOE));
        inventory.setStack(2, new ItemStack(Items.OAK_LOG));
        Path fixtureJournal = freshJournal(context, "urgent-needs-fixture");
        try (var initial = LiveSettlement.create(world, barrel, 1, fixtureJournal)) {
            initial.develop();
        }
        JsonObject state = WorldTransactionStore.open(fixtureJournal).state();
        JsonObject worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
        worker.addProperty("hunger", 86);
        worker.addProperty("thirst", 86);
        // Seed a valid interrupted state with the same physical starter inventory: the hoe
        // and one carried log move out of the barrel, without adding resources to the ledger.
        worker.getAsJsonObject("tools").addProperty(PREFIX + "wooden_hoe", inventory.getStack(1).getMaxDamage());
        worker.getAsJsonObject("cargo").addProperty(PREFIX + "oak_log", 1);
        inventory.setStack(1, ItemStack.EMPTY);
        inventory.setStack(2, ItemStack.EMPTY);
        Path journal = freshJournal(context, "urgent-needs");
        WorldTransactionStore.create(journal, state);
        var colony = LiveSettlement.open(world.getServer(), journal);
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject current = colony.snapshot();
                assertConserved(context, barrel, current);
                var person = current.getAsJsonArray("residents").get(0).getAsJsonObject();
                if (person.get("hunger").getAsDouble() >= 55 || person.get("thirst").getAsDouble() >= 55) return;
                context.assertTrue(count(current, "consumed", "sweet_berries") > 0,
                        "Urgent hunger must be resolved by eating harvested food");
                context.assertTrue(held(context, barrel, current, "oak_log") == 1,
                        "Urgent drinking lost the carried log");
                context.assertTrue(count(current, "consumed", "wheat_seeds") == 0,
                        "Critical hunger should be addressed before expanding the field");
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(3000, () -> context.assertTrue(done[0], "Urgent needs are stuck behind farm/cargo work: "
                + colony.snapshot().getAsJsonArray("residents").get(0)));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 72100)
    public void tenResidentsDevelopWithNormalRateCropGrowthAndRenewableBerries(TestContext context) throws IOException {
        BlockPos barrel = prepareDevelopment(context, false);
        var world = context.getWorld();
        ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.WHEAT_SEEDS, 64));
        for (int x : new int[]{20, 26, 32}) SettlementFixture.oak(context, x, 2);
        for (int x = 12; x <= 36; x += 3) for (int z : new int[]{38, 41, 44}) SettlementFixture.berries(context, x, z);
        for (int x : new int[]{12, 15, 33, 36}) SettlementFixture.berries(context, x, 35);
        for (int x : new int[]{8, 11, 14, 17, 35, 38}) for (int z : new int[]{27, 30, 33}) SettlementFixture.berries(context, x, z);
        for (int z : new int[]{27, 30}) SettlementFixture.berries(context, 41, z);
        var bushes = new java.util.ArrayList<BlockPos>();
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) {
            BlockPos bush = context.getAbsolutePos(new BlockPos(x, 1, z));
            if (world.getBlockState(bush).isOf(Blocks.SWEET_BERRY_BUSH)) bushes.add(bush);
        }
        var colony = LiveSettlement.create(world, barrel, 10, freshJournal(context, "ten-development"));
        var originalShelters = colony.snapshot().getAsJsonArray("shelterBlocks").deepCopy();
        colony.develop();
        colony.setPaused(false);
        var growthSchedule = new java.util.Random(2026);
        var planted = new HashSet<BlockPos>();
        var harvested = new HashSet<BlockPos>();
        var replanted = new HashSet<BlockPos>();
        var previousAges = new HashMap<BlockPos, Integer>();
        var growthMilestones = new JsonObject();
        long[] firstPlantTick = {-1}, lastNewPlantTick = {-1}, firstMatureTick = {-1};
        long[] cropTicks = {0}, nativeAgeIncreases = {0};
        long started = world.getTimeOfDay();
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject state = colony.snapshot();
                assertConserved(context, barrel, state);
                // The headless TestServer has no players activating ordinary chunk random ticks.
                // Sample the default expected 3/4096 rate for each real crop; retain normal daylight.
                for (BlockPos bush : bushes) {
                    if (growthSchedule.nextInt(4096) < 3 && world.getBlockState(bush).isOf(Blocks.SWEET_BERRY_BUSH)) {
                        world.getBlockState(bush).randomTick(world, bush, world.random);
                    }
                }
                for (var entry : state.getAsJsonArray("farmPlots")) {
                    BlockPos crop = pos(entry.getAsJsonObject()).up();
                    if (!world.getBlockState(crop).isOf(Blocks.WHEAT)) {
                        if (previousAges.getOrDefault(crop, -1) == 7) harvested.add(crop);
                        previousAges.remove(crop);
                        continue;
                    }
                    if (planted.add(crop)) {
                        if (firstPlantTick[0] < 0) firstPlantTick[0] = context.getTick();
                        lastNewPlantTick[0] = context.getTick();
                    }
                    int age = world.getBlockState(crop).get(CropBlock.AGE);
                    if (age == 0 && harvested.contains(crop)) replanted.add(crop);
                    if (growthSchedule.nextInt(4096) < 3) {
                        cropTicks[0]++;
                        world.getBlockState(crop).randomTick(world, crop, world.random);
                        int after = world.getBlockState(crop).get(CropBlock.AGE);
                        if (after > age) nativeAgeIncreases[0]++;
                        age = after;
                    }
                    previousAges.put(crop, age);
                    if (age == 7 && firstMatureTick[0] < 0) firstMatureTick[0] = context.getTick();
                }
                if (context.getTick() == 24000 || context.getTick() == 48000 || context.getTick() == 72000) {
                    growthMilestones.add(Long.toString(context.getTick()), cropAgeHistogram(world, state));
                }
                if (context.getTick() < 72000) return;
                int population = state.getAsJsonArray("residents").size();
                context.assertTrue(population >= 10 && population <= 32, "Development exceeded the bounded family population");
                var ids = new HashSet<String>();
                for (var entry : state.getAsJsonArray("residents")) {
                    JsonObject resident = entry.getAsJsonObject();
                    ids.add(resident.get("id").getAsString());
                    context.assertTrue(resident.get("health").getAsDouble() > 90, "Development did not keep every resident healthy");
                    context.assertTrue(resident.get("hunger").getAsDouble() < 85
                            && resident.get("thirst").getAsDouble() < 85, "Development left a critical need unresolved");
                }
                for (int founder = 1; founder <= 10; founder++)
                    context.assertTrue(ids.contains("resident-" + founder), "Development lost original founder resident-" + founder);
                context.assertTrue(colony.residents().size() == population && colony.residents().stream().allMatch(net.minecraft.entity.Entity::isAlive),
                        "Development has a healthy record without a living physical resident");
                int births = 0;
                for (var entry : state.getAsJsonObject("society").getAsJsonArray("people")) {
                    var biography = entry.getAsJsonObject();
                    if (biography.get("bornAtTick").getAsLong() < 0) continue;
                    births++;
                    context.assertTrue(biography.getAsJsonArray("parents").size() == 2 && biography.get("alive").getAsBoolean(),
                            "Development population growth lacks a living child's birth record");
                }
                context.assertTrue(births == population - 10, "Development added residents without recorded births");
                int built = state.getAsJsonArray("built").size(), planned = state.getAsJsonArray("shelterBlocks").size();
                context.assertTrue(built >= 36 && built <= planned && planned <= 96, "Development prevented initial housing or exceeded its bounds");
                for (var cell : originalShelters)
                    context.assertTrue(state.getAsJsonArray("built").contains(cell)
                            && world.getBlockState(pos(cell.getAsJsonObject())).isOf(Blocks.OAK_LOG),
                            "Development left an original shelter cell unfinished in the real world");
                context.assertTrue(state.getAsJsonArray("developmentBuilt").size() == 28,
                        "Ten residents did not finish their workshop and granary");
                assertBuildings(context, state);
                context.assertTrue(planted.size() == state.getAsJsonArray("farmPlots").size() && planted.size() >= 32,
                        "Ten residents did not cultivate their planned wheat field");
                context.assertTrue(count(state, "consumed", "sweet_berries") > 0, "Real berry support was never exercised");
                context.assertTrue(count(state, "produced", "wheat") >= 3 && count(state, "crafted", "bread") > 0
                        && count(state, "consumed", "bread") > 0,
                        "Normal-rate wheat never completed harvest, bread crafting and eating");
                context.assertTrue(!replanted.isEmpty(), "Normal-rate harvest was never replanted");
                JsonObject metrics = new JsonObject();
                metrics.addProperty("serverTestTicks", context.getTick());
                metrics.addProperty("timeOfDayAtStart", started);
                metrics.addProperty("timeOfDayAtEnd", world.getTimeOfDay());
                metrics.addProperty("initialBerryBushes", bushes.size());
                metrics.addProperty("initialPopulation", 10);
                metrics.addProperty("currentPopulation", population);
                metrics.addProperty("births", births);
                metrics.addProperty("completedShelterCells", built);
                metrics.addProperty("plannedShelterCells", planned);
                metrics.addProperty("plantedPlots", planted.size());
                metrics.addProperty("harvestedPlots", harvested.size());
                metrics.addProperty("replantedPlots", replanted.size());
                metrics.addProperty("firstPlantTick", firstPlantTick[0]);
                metrics.addProperty("lastFirstPlantTick", lastNewPlantTick[0]);
                metrics.addProperty("firstMatureTick", firstMatureTick[0]);
                metrics.addProperty("nativeCropRandomTickCalls", cropTicks[0]);
                metrics.addProperty("nativeCropAgeIncreases", nativeAgeIncreases[0]);
                metrics.add("cropAgeHistograms", growthMilestones);
                metrics.addProperty("cropTickSampling", "seed 2026, probability 3/4096 per loaded crop per server tick; vanilla randomTick with day/night");
                metrics.addProperty("claim", "Three days of infrastructure, native wheat growth, bread and survival with berry support; wheat alone is not assumed sufficient");
                metrics.add("finalState", state);
                Files.writeString(world.getServer().getSavePath(WorldSavePath.ROOT)
                        .resolve("genesis-gametest/ten-development-metrics.json"), metrics.toString());
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    private static JsonObject cropAgeHistogram(net.minecraft.server.world.ServerWorld world, JsonObject state) {
        JsonObject histogram = new JsonObject();
        for (int age = 0; age <= 7; age++) histogram.addProperty(Integer.toString(age), 0);
        histogram.addProperty("empty", 0);
        for (var entry : state.getAsJsonArray("farmPlots")) {
            var crop = world.getBlockState(pos(entry.getAsJsonObject()).up());
            String key = crop.isOf(Blocks.WHEAT) ? Integer.toString(crop.get(CropBlock.AGE)) : "empty";
            histogram.addProperty(key, histogram.get(key).getAsInt() + 1);
        }
        return histogram;
    }

    static JsonObject legacyProjection(JsonObject state) {
        JsonObject legacy = RelocationGameTests.preRelocationProjection(state);
        legacy.addProperty("version", 1);
        DEVELOPMENT_FIELDS.forEach(legacy::remove);
        EXCHANGE_FIELDS.forEach(legacy::remove);
        for (var entry : legacy.getAsJsonArray("residents")) {
            var resident = entry.getAsJsonObject();
            resident.remove("tools");
            resident.remove("recipe");
            resident.remove("material");
        }
        return legacy;
    }

    /** Opening an old world initializes identities now, without inventing past family events. */
    static void assertNewlyInitializedBiographies(TestContext context, JsonObject state, long startingTick) {
        context.assertTrue(!state.get("personalLearningEnabled").getAsBoolean()
                        && state.getAsJsonArray("residents").asList().stream()
                        .allMatch(entry -> entry.getAsJsonObject().get("personalLearning").isJsonNull()),
                "Legacy migration enabled private learning or invented personal parameters");
        context.assertTrue(state.get("society").isJsonObject(), "Opening a migrated world did not initialize resident biographies");
        var society = state.getAsJsonObject("society");
        context.assertTrue(society.get("startedAtTick").getAsLong() == startingTick
                        && society.get("lastTick").getAsLong() == startingTick
                        && society.getAsJsonArray("plans").isEmpty() && society.getAsJsonArray("bonds").isEmpty()
                        && state.getAsJsonArray("incidents").isEmpty(),
                "Migration advanced the social clock or invented pending families, acquaintances or incidents");
        Set<String> physical = new HashSet<>();
        for (var resident : state.getAsJsonArray("residents")) physical.add(resident.getAsJsonObject().get("id").getAsString());
        Set<String> biographies = new HashSet<>();
        for (var entry : society.getAsJsonArray("people")) {
            var person = entry.getAsJsonObject();
            biographies.add(person.get("id").getAsString());
            context.assertTrue(person.getAsJsonObject("biology").get("ageMonths").getAsInt()
                            >= dev.genesis.core.biology.BiologicalProfile.ADULT_AGE_MONTHS
                            && person.get("bornAtTick").getAsLong() == -1 && person.get("lastFamilyTick").getAsLong() == -1
                            && person.getAsJsonArray("parents").isEmpty() && person.getAsJsonArray("caregivers").isEmpty(),
                    "Migration invented a child, historical birth or family relationship");
        }
        context.assertTrue(physical.equals(biographies) && society.getAsJsonArray("people").size() == physical.size(),
                "Initialized biographies do not match the old physical resident identities");
    }

    private static BlockPos prepareDevelopment(TestContext context, boolean tools) {
        BlockPos barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.WHEAT_SEEDS, 32));
        if (tools) {
            var axe = new ItemStack(Items.WOODEN_AXE);
            axe.setDamage(axe.getMaxDamage() - 1);
            var hoe = new ItemStack(Items.WOODEN_HOE);
            hoe.setDamage(hoe.getMaxDamage() - 1);
            inventory.setStack(1, axe);
            inventory.setStack(2, hoe);
        }
        for (int x : new int[]{8, 14, 20, 26, 32, 38}) {
            SettlementFixture.oak(context, x, 8);
            SettlementFixture.oak(context, x, 14);
        }
        for (int x = 12; x <= 36; x += 3) SettlementFixture.berries(context, x, 40);
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        return barrel;
    }

    private static LiveSettlement reopenUnchanged(TestContext context, LiveSettlement colony, Path journal) throws IOException {
        colony.close();
        JsonObject saved = WorldTransactionStore.open(journal).state();
        saved.addProperty("paused", true);
        LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(restored.snapshot().equals(saved), "Reload changed work, resources or tool durability");
        assertConserved(context, restored.stockpile(), restored.snapshot());
        return restored;
    }

    private static LiveSettlement recoverFailedCommit(TestContext context, LiveSettlement colony, Path journal,
            java.util.concurrent.atomic.AtomicReference<IOException> failures, String task) throws IOException {
        IOException prior = failures.get();
        context.assertTrue(prior == null, "Server already has a real chunk-save failure");
        boolean rejected = false;
        failures.set(new IOException("Injected development checkpoint failure: " + task));
        try { colony.tick(); }
        catch (IOException expected) { rejected = true; }
        finally { failures.set(prior); }
        context.assertTrue(rejected, "The interrupted " + task + " did not report its failed checkpoint");
        WorldTransactionStore pending = WorldTransactionStore.open(journal);
        context.assertTrue(!pending.pending().isEmpty(), "Failed " + task + " lost its pending write-ahead journal");
        JsonObject expected = pending.state();
        expected.addProperty("paused", true);
        colony.residents().forEach(net.minecraft.entity.Entity::discard);
        // Open twice to prove replay is idempotent, including the real barrel and placed crop/building block.
        for (int attempt = 0; attempt < 2; attempt++) {
            LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
            context.assertTrue(restored.snapshot().equals(expected), "Recovery changed committed " + task + " state");
            context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Recovery did not checkpoint " + task);
            assertConserved(context, restored.stockpile(), restored.snapshot());
            if (attempt == 1) return restored;
            restored.close();
        }
        throw new AssertionError("unreachable");
    }

    private static void checkCraft(TestContext context, JsonObject before, JsonObject after, Set<String> observed) {
        for (String output : INPUTS.keySet()) {
            int produced = count(after, "crafted", output) - count(before, "crafted", output);
            if (produced == 0) continue;
            int expected = Set.of("oak_planks", "stick").contains(output) ? 4 : 1;
            context.assertTrue(produced == expected, "Wrong recipe output for " + output);
            for (var input : INPUTS.get(output).entrySet()) {
                int spent = count(after, "consumed", input.getKey()) - count(before, "consumed", input.getKey());
                context.assertTrue(spent == input.getValue(), "Wrong recipe input for " + output + ": " + input.getKey());
            }
            observed.add(output);
        }
    }

    private static void assertConserved(TestContext context, BlockPos barrel, JsonObject state) {
        var items = new HashSet<String>();
        for (String category : Set.of("initialItems", "produced", "crafted", "consumed", "imported", "exported")) {
            state.getAsJsonObject(category).keySet().forEach(item -> items.add(item.substring(PREFIX.length())));
        }
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        for (int slot = 0; slot < inventory.size(); slot++) if (!inventory.getStack(slot).isEmpty()) {
            items.add(Registries.ITEM.getId(inventory.getStack(slot).getItem()).getPath());
        }
        for (String item : items) {
            int available = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(available == held(context, barrel, state, item), "Resource conservation failed for " + item);
        }
    }

    private static int held(TestContext context, BlockPos barrel, JsonObject state, String item) {
        int result = 0;
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (Registries.ITEM.getId(stack.getItem()).toString().equals(PREFIX + item)) result += stack.getCount();
        }
        for (var entry : state.getAsJsonArray("residents")) {
            JsonObject resident = entry.getAsJsonObject();
            result += count(resident, "cargo", item);
            if (resident.getAsJsonObject("tools").has(PREFIX + item)) result++;
        }
        return result;
    }

    private static void assertBuildings(TestContext context, JsonObject state) {
        Set<String> projects = new HashSet<>();
        for (var entry : state.getAsJsonArray("developmentPlan")) {
            JsonObject cell = entry.getAsJsonObject();
            projects.add(cell.get("project").getAsString());
            String actual = Registries.BLOCK.getId(context.getWorld().getBlockState(pos(cell.getAsJsonObject("position"))).getBlock()).toString();
            context.assertTrue(actual.equals(cell.get("block").getAsString()), "Planned development block is absent from the world");
        }
        context.assertTrue(projects.size() == 2, "Development must build both workshop and granary");
    }

    private static int count(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values == null || !values.has(PREFIX + item) ? 0 : values.get(PREFIX + item).getAsInt();
    }

    private static BlockPos pos(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        return root.resolve(name + "-" + java.util.UUID.randomUUID() + ".json");
    }
}
