package dev.genesis.fabric;

import com.google.gson.JsonArray;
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
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.GameRules;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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

/** Controlled, finite wheat-only food experiment. Not natural-map or native wall-clock survival evidence. */
public final class FoodSustainabilityGameTests implements FabricGameTest {
    private static final int MAX_TICKS = 216_000;
    private static final int SAMPLE_INTERVAL = 1_000;
    private static final String BREAD = "minecraft:bread", WHEAT = "minecraft:wheat", SEEDS = "minecraft:wheat_seeds";
    private static final String[] LEDGERS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = MAX_TICKS + 100, batchId = "genesis-wheat-only")
    public void tenFoundersEatTheirOwnWheatBreadAndReplantWithoutFoodTopUps(TestContext context) throws IOException {
        var world = context.getWorld();
        BlockPos anchor = SettlementFixture.prepare(context);
        world.setTimeOfDay(6000); // Initial condition only; the normal calendar and day/night continue afterwards.
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        var barrel = (BarrelBlockEntity) world.getBlockEntity(anchor);
        barrel.setStack(0, new ItemStack(Items.WHEAT_SEEDS, 40));
        barrel.setStack(1, new ItemStack(Items.BREAD, 10));
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        // Real finite trees. Native apples can exist, but eating one invalidates the wheat-only criterion.
        for (int x : new int[]{8, 14, 20, 26, 32, 38})
            for (int z : new int[]{2, 8, 14}) SettlementFixture.oak(context, x, z);
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest")
                .resolve("wheat-only-" + UUID.randomUUID());
        Files.createDirectories(directory);
        Path journal = directory.resolve("settlement.json");
        LiveSettlement colony = LiveSettlement.establish(world, anchor, 10, journal);
        Trial trial = new Trial(context, colony, anchor, journal, directory);
        try {
            colony.setPaused(true);
            // Use normal farming-founder physiology/calendar. Disable only unrelated industry planning in this food fixture.
            colony.configureAutonomousDevelopment(false);
            trial.initialize();
            colony.setPaused(false);
        } catch (IOException | RuntimeException | Error failure) {
            trial.failed(failure);
            throw failure;
        }
        context.runAtEveryTick(trial::step);
    }

    private static final class Trial {
        final TestContext context;
        final ServerWorld world;
        final LiveSettlement colony;
        final BlockPos anchor;
        final Path journal, directory;
        final Set<BlockPos> planted = new HashSet<>(), harvested = new HashSet<>(), replanted = new HashSet<>();
        final List<BlockPos> plots = new ArrayList<>();
        final JsonArray foodEvents = new JsonArray();
        final SectionSampler sampler;
        final int previousRandomTickSpeed;
        JsonObject initial, calendar;
        String lastHistoryEntry;
        long steps, writtenBytes, lastServerTick = Long.MIN_VALUE;
        int breadMeals, samples;
        double minimumSampledHealth = 100;
        boolean done;

        Trial(TestContext context, LiveSettlement colony, BlockPos anchor, Path journal, Path directory) {
            this.context = context; this.world = context.getWorld(); this.colony = colony;
            this.anchor = anchor; this.journal = journal; this.directory = directory;
            previousRandomTickSpeed = world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED);
            // Cover fixture soil and possible native tree height, using absolute section coordinates.
            sampler = new SectionSampler(context.getAbsolutePos(BlockPos.ORIGIN),
                    context.getAbsolutePos(new BlockPos(47, 31, 47)));
        }

        void initialize() throws IOException {
            // GameTest servers disable vanilla random ticks globally. This isolated batch declares
            // the normal rate explicitly; the sampler below supplies it without player tickets.
            world.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(3, world.getServer());
            initial = colony.snapshot();
            calendar = initial.getAsJsonObject("society").getAsJsonObject("config").deepCopy();
            for (var element : initial.getAsJsonArray("farmPlots")) plots.add(position(element.getAsJsonObject()));
            context.assertTrue(plots.size() == 40, "Fixture did not plan exactly forty paid plots");
            for (BlockPos soil : plots) context.assertTrue(world.getBlockState(soil.up()).isAir(), "Fixture pre-planted a crop");
            lastHistoryEntry = initial.getAsJsonArray("history").get(initial.getAsJsonArray("history").size() - 1).getAsString();
            assertState(initial);
            write("initial.json", initial);
            write("conditions.json", conditions());
        }

        void step() {
            if (done) return;
            try {
                long serverTick = world.getServer().getTicks();
                context.assertTrue(lastServerTick == Long.MIN_VALUE || serverTick == lastServerTick + 1,
                        "Sampler must execute once per complete server tick; no multiplied colony ticks");
                lastServerTick = serverTick;
                int[] before = cropAges();
                colony.tick(); // Real navigation has already received its normal native entity tick.
                int[] after = cropAges();
                for (int i = 0; i < plots.size(); i++) {
                    BlockPos soil = plots.get(i);
                    if (after[i] >= 0) planted.add(soil);
                    // Only the controller ran between these reads: native decay/growth cannot masquerade as harvest.
                    if (before[i] == 7 && after[i] != 7) harvested.add(soil);
                    if (harvested.contains(soil) && after[i] == 0 && before[i] != 0) replanted.add(soil);
                }
                sampler.tick(world);
                steps++;
                if (steps % SAMPLE_INTERVAL != 0) return;
                JsonObject state = colony.snapshot(); // No full per-tick JSON/history allocation.
                collectEvents(state);
                assertState(state);
                write(String.format("sample-%03d.json", ++samples), sample(state));
                if (completed(state)) {
                    write("final-observed.json", state); // Capture actual entities and inventory before closing.
                    colony.close();
                    context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Final journal has unresolved work");
                    write("result.json", result("PASSED", state, null));
                    restoreRandomTickRule();
                    done = true;
                    context.complete();
                } else context.assertTrue(steps < MAX_TICKS,
                        "Wheat-only food criterion not reached within 216000 full server ticks; see " + directory.getFileName());
            } catch (IOException | RuntimeException | Error failure) {
                failed(failure);
                if (failure instanceof Error error) throw error;
                if (failure instanceof RuntimeException error) throw error;
                throw new RuntimeException(failure);
            }
        }

        int[] cropAges() {
            int[] ages = new int[plots.size()];
            for (int i = 0; i < plots.size(); i++) {
                BlockPos crop = plots.get(i).up();
                context.assertTrue(world.isChunkLoaded(crop), "Planned crop chunk unloaded during controlled trial");
                var state = world.getBlockState(crop);
                ages[i] = state.isOf(Blocks.WHEAT) ? state.get(CropBlock.AGE) : -1;
            }
            return ages;
        }

        void collectEvents(JsonObject state) {
            var history = state.getAsJsonArray("history");
            int previous = -1;
            for (int i = 0; i < history.size(); i++) if (history.get(i).getAsString().equals(lastHistoryEntry)) previous = i;
            context.assertTrue(previous >= 0, "History retention gap prevents exact EAT counting");
            for (int i = previous + 1; i < history.size(); i++) {
                String entry = history.get(i).getAsString();
                if (entry.matches("\\d+: resident-\\d+ ate 1 minecraft:bread")) breadMeals++;
                if (entry.contains(" harvested WHEAT:") || entry.contains(" planted wheat with one seed")
                        || entry.contains(" crafted minecraft:bread from ") || entry.contains(" ate 1 minecraft:bread")) {
                    context.assertTrue(foodEvents.size() < 2048, "Food event evidence limit reached");
                    foodEvents.add(entry);
                }
            }
            lastHistoryEntry = history.get(history.size() - 1).getAsString();
        }

        void assertState(JsonObject state) {
            context.assertTrue(world.getPlayers().isEmpty(), "Player-driven native random ticks would duplicate test sampling");
            context.assertTrue(world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED) == 3, "Default random tick setting changed");
            context.assertTrue(state.getAsJsonObject("society").getAsJsonObject("config").equals(calendar),
                    "Biological calendar changed during wheat-only trial");
            context.assertTrue(state.getAsJsonObject("needs").get("profile").getAsString().equals("NATIVE_LONG"), "Needs profile changed");
            context.assertTrue(steps == 0 || !state.get("paused").getAsBoolean()
                            && state.get("tick").getAsLong() == steps,
                    "Colony paused or skipped active needs ticks while crops continued growing");
            context.assertTrue(sampler.selections == steps * 3 * sampler.sections.size(),
                    "Section sampler did not make exactly three selections per full server tick");
            context.assertTrue(state.getAsJsonObject("initialItems").size() == 2
                            && count(state, "initialItems", SEEDS) == 40 && count(state, "initialItems", BREAD) == 10,
                    "Finite initial inventory changed");
            context.assertTrue(state.getAsJsonObject("imported").size() == 0 && state.getAsJsonObject("exported").size() == 0,
                    "Food experiment used external exchange");
            context.assertTrue(count(state, "consumed", "minecraft:apple") == 0
                            && count(state, "consumed", "minecraft:sweet_berries") == 0,
                    "A non-wheat food source supported the wheat-only trial");
            context.assertTrue(count(state, "crafted", BREAD) * 3 == count(state, "consumed", WHEAT),
                    "Bread was not paid for with exactly three real wheat");
            context.assertTrue(count(state, "produced", WHEAT) >= count(state, "consumed", WHEAT), "Wheat spending exceeds real harvest");
            Set<String> founders = new HashSet<>(), physical = new HashSet<>();
            for (var resident : colony.residents()) if (resident.isAlive()) physical.add(resident.residentId());
            for (var element : state.getAsJsonArray("residents")) {
                var person = element.getAsJsonObject();
                String id = person.get("id").getAsString();
                double health = person.get("health").getAsDouble();
                minimumSampledHealth = Math.min(minimumSampledHealth, health);
                if (Integer.parseInt(id.substring("resident-".length())) <= 10) {
                    context.assertTrue(health > 0 && physical.contains(id), "Original founder died or has no living physical entity: " + id);
                    founders.add(id);
                }
            }
            context.assertTrue(founders.size() == 10, "A founder disappeared from the saved population");
            assertBalance(context, anchor, state);
        }

        boolean completed(JsonObject state) {
            return breadMeals > 10 && count(state, "consumed", BREAD) > 10 && count(state, "crafted", BREAD) > 0
                    && replanted.size() >= 10 && count(state, "consumed", SEEDS) >= planted.size() + replanted.size()
                    && count(state, "crafted", "minecraft:wooden_hoe") > 0
                    && sampler.nativeWheatAgeIncreases > 0 && sampler.callsByBlock.getOrDefault("minecraft:farmland", 0) > 0
                    && count(state, "crafted", "minecraft:crafting_table") == 1 && workshopReady(state);
        }

        boolean workshopReady(JsonObject state) {
            int cells = 0;
            for (var element : state.getAsJsonArray("developmentPlan")) {
                var cell = element.getAsJsonObject();
                if (!cell.get("project").getAsString().equals("WORKSHOP")) continue;
                cells++;
                if (!state.getAsJsonArray("developmentBuilt").contains(cell.get("position"))
                        || !Registries.BLOCK.getId(world.getBlockState(position(cell.getAsJsonObject("position"))).getBlock())
                        .toString().equals(cell.get("block").getAsString())) return false;
            }
            return cells > 0;
        }

        JsonObject conditions() {
            var value = new JsonObject();
            value.addProperty("scope", "Controlled wheat-only GameTest, not natural-map or native wall-clock survival");
            value.addProperty("maximumFullServerTicks", MAX_TICKS); value.addProperty("sampleIntervalTicks", SAMPLE_INTERVAL);
            value.addProperty("worldSeed", world.getSeed()); value.addProperty("initialTimeOfDay", world.getTimeOfDay());
            value.addProperty("initialDifficulty", world.getDifficulty().getName()); value.add("calendar", calendar);
            value.addProperty("initialTrees", 18); value.addProperty("initialFood", "10 bread; no berry bushes or food top-ups");
            value.addProperty("founding", "Normal establish API; initial paused fixture disables quarry/furnace planning only. No calendar override.");
            value.addProperty("sampler", "Three independent uniform cells WITH replacement in every intersecting 16x16x16 section per full server tick; out-of-fixture cells are skipped. Any selected random-ticking block receives vanilla randomTick, including farmland, leaves and saplings. No forced crop age.");
            value.addProperty("samplingSeed", SectionSampler.SCHEDULE_SEED); value.addProperty("blockTickRandomSeed", SectionSampler.BLOCK_SEED);
            value.addProperty("samplerSections", sampler.sections.size());
            value.addProperty("previousRandomTickSpeed", previousRandomTickSpeed);
            value.addProperty("configuredRandomTickSpeed", 3);
            value.addProperty("limits", "No change to needs/calendar after setup, no multiplied colony ticks, no player activating a second random-tick schedule. Local seeded sampler matches selection rate, not Minecraft's entire native RNG stream.");
            return value;
        }

        JsonObject sample(JsonObject state) {
            var value = new JsonObject();
            value.addProperty("fullServerTicks", steps); value.addProperty("colonyTick", state.get("tick").getAsLong());
            value.addProperty("worldTime", world.getTime()); value.addProperty("timeOfDay", world.getTimeOfDay());
            value.addProperty("registered", state.getAsJsonArray("residents").size());
            int alive = 0; double lowestHealth = 100, highestHunger = 0;
            for (var element : state.getAsJsonArray("residents")) {
                var resident = element.getAsJsonObject();
                double health = resident.get("health").getAsDouble();
                if (health > 0) alive++;
                lowestHealth = Math.min(lowestHealth, health);
                highestHunger = Math.max(highestHunger, resident.get("hunger").getAsDouble());
            }
            value.addProperty("alive", alive); value.addProperty("minimumResidentHealth", lowestHealth);
            value.addProperty("maximumResidentHunger", highestHunger); value.addProperty("breadEatEvents", breadMeals);
            value.addProperty("uniquePlanted", planted.size()); value.addProperty("uniqueHarvested", harvested.size());
            value.addProperty("uniqueReplanted", replanted.size());
            var ages = new JsonObject();
            for (int age = -1; age <= 7; age++) ages.addProperty(age == -1 ? "empty" : String.valueOf(age), 0);
            for (int age : cropAges()) { String key = age < 0 ? "empty" : String.valueOf(age); ages.addProperty(key, ages.get(key).getAsInt() + 1); }
            value.add("cropAgeHistogram", ages);
            for (String ledger : LEDGERS) value.add(ledger, state.getAsJsonObject(ledger).deepCopy());
            value.add("actualBarrel", jsonCounts(barrelItems(context, anchor)));
            value.add("randomTicks", sampler.metrics());
            return value;
        }

        JsonObject result(String outcome, JsonObject state, Throwable failure) {
            var value = sample(state);
            value.addProperty("outcome", outcome);
            value.addProperty("scope", "Controlled food-cycle criterion with default-rate sampled block ticks; not proof of indefinite survival or natural-map readiness");
            value.addProperty("minimumHealthAtRecordedSnapshots", minimumSampledHealth);
            value.addProperty("fullSnapshotFiles", "initial.json and final-observed.json, or failure-observed.json");
            value.addProperty("originalFoundersRequiredAlive", 10);
            value.addProperty("foodAddedAfterStart", false);
            value.addProperty("calendarModifiedAfterStart", false);
            value.addProperty("failure", failure == null ? "" : failure.toString());
            value.add("foodHistoryEvents", foodEvents);
            var repeated = new JsonArray();
            replanted.stream().sorted(java.util.Comparator.comparingInt(BlockPos::getX).thenComparingInt(BlockPos::getY)
                    .thenComparingInt(BlockPos::getZ)).forEach(soil -> repeated.add(soil.toShortString()));
            value.add("replantedSoilPositions", repeated);
            return value;
        }

        void failed(Throwable failure) {
            done = true;
            try {
                var state = colony.snapshot();
                write("failure-observed.json", state);
                write("failure.json", result("FAILED", state, failure));
            } catch (IOException | RuntimeException | Error captureFailure) { failure.addSuppressed(captureFailure); }
            try { colony.close(); }
            catch (IOException | RuntimeException | Error closeFailure) { failure.addSuppressed(closeFailure); }
            try { restoreRandomTickRule(); }
            catch (RuntimeException | Error restoreFailure) { failure.addSuppressed(restoreFailure); }
        }

        void restoreRandomTickRule() {
            world.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(previousRandomTickSpeed, world.getServer());
        }

        void write(String filename, JsonObject value) throws IOException {
            byte[] bytes = (value + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 2 * 1024 * 1024 || writtenBytes + bytes.length > 8 * 1024 * 1024)
                throw new IOException("Food evidence budget exceeded; refusing unbounded output");
            Files.write(directory.resolve(filename), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            writtenBytes += bytes.length;
        }
    }

    private static final class SectionSampler {
        static final long SCHEDULE_SEED = 2026102401L, BLOCK_SEED = 2026102402L;
        final BlockPos minimum, maximum;
        final List<BlockPos> sections = new ArrayList<>();
        final java.util.Random schedule = new java.util.Random(SCHEDULE_SEED);
        final Random blockRandom = Random.create(BLOCK_SEED);
        final Map<String, Integer> callsByBlock = new HashMap<>();
        long ticks, selections, outside, unloaded, calls, nativeWheatAgeIncreases;

        SectionSampler(BlockPos minimum, BlockPos maximum) {
            this.minimum = minimum; this.maximum = maximum;
            if (minimum.getX() > maximum.getX() || minimum.getY() > maximum.getY() || minimum.getZ() > maximum.getZ())
                throw new IllegalArgumentException("This controlled sampler requires an unrotated fixture");
            for (int x = minimum.getX() >> 4; x <= maximum.getX() >> 4; x++)
                for (int y = minimum.getY() >> 4; y <= maximum.getY() >> 4; y++)
                    for (int z = minimum.getZ() >> 4; z <= maximum.getZ() >> 4; z++) sections.add(new BlockPos(x << 4, y << 4, z << 4));
            if (sections.size() > 48) throw new IllegalArgumentException("Unexpected fixture section count");
        }

        void tick(ServerWorld world) {
            ticks++;
            var mutable = new BlockPos.Mutable();
            for (BlockPos section : sections) for (int attempt = 0; attempt < 3; attempt++) {
                int selected = schedule.nextInt(4096); selections++;
                mutable.set(section.getX() + (selected & 15), section.getY() + ((selected >> 8) & 15),
                        section.getZ() + ((selected >> 4) & 15));
                if (mutable.getX() < minimum.getX() || mutable.getX() > maximum.getX()
                        || mutable.getY() < minimum.getY() || mutable.getY() > maximum.getY()
                        || mutable.getZ() < minimum.getZ() || mutable.getZ() > maximum.getZ()) { outside++; continue; }
                if (!world.isChunkLoaded(mutable)) { unloaded++; continue; }
                var state = world.getBlockState(mutable);
                if (!state.hasRandomTicks()) continue;
                int beforeAge = state.isOf(Blocks.WHEAT) ? state.get(CropBlock.AGE) : -1;
                BlockPos position = mutable.toImmutable();
                calls++;
                callsByBlock.merge(Registries.BLOCK.getId(state.getBlock()).toString(), 1, Integer::sum);
                state.randomTick(world, position, blockRandom);
                var after = world.getBlockState(position);
                if (beforeAge >= 0 && after.isOf(Blocks.WHEAT) && after.get(CropBlock.AGE) > beforeAge)
                    nativeWheatAgeIncreases += after.get(CropBlock.AGE) - beforeAge;
            }
        }

        JsonObject metrics() {
            var value = new JsonObject();
            value.addProperty("fullServerTicks", ticks); value.addProperty("sections", sections.size());
            value.addProperty("uniformCellSelections", selections); value.addProperty("outsideFixtureSelections", outside);
            value.addProperty("unloadedSelectionsSkipped", unloaded); value.addProperty("vanillaBlockRandomTickCalls", calls);
            value.addProperty("nativeWheatAgeIncreases", nativeWheatAgeIncreases); value.add("callsByBlock", jsonCounts(callsByBlock));
            return value;
        }
    }

    private static void assertBalance(TestContext context, BlockPos anchor, JsonObject state) {
        Map<String, Integer> actual = barrelItems(context, anchor);
        for (var element : state.getAsJsonArray("residents")) {
            var resident = element.getAsJsonObject();
            resident.getAsJsonObject("cargo").entrySet().forEach(entry -> actual.merge(entry.getKey(), entry.getValue().getAsInt(), Integer::sum));
            resident.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        Set<String> items = new HashSet<>(actual.keySet());
        for (String ledger : LEDGERS) items.addAll(state.getAsJsonObject(ledger).keySet());
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item) + count(state, "crafted", item)
                    + count(state, "imported", item) - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Food ledger differs from real barrel/cargo/tools for " + item);
        }
    }

    private static Map<String, Integer> barrelItems(TestContext context, BlockPos anchor) {
        context.assertTrue(context.getWorld().getBlockEntity(anchor) instanceof BarrelBlockEntity, "Food barrel missing");
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        Map<String, Integer> items = new HashMap<>();
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack stack = barrel.getStack(slot);
            if (!stack.isEmpty()) items.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        return items;
    }

    private static JsonObject jsonCounts(Map<String, Integer> counts) {
        var value = new JsonObject(); counts.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> value.addProperty(entry.getKey(), entry.getValue())); return value;
    }

    private static int count(JsonObject state, String ledger, String item) {
        var counts = state.getAsJsonObject(ledger); return counts.has(item) ? counts.get(item).getAsInt() : 0;
    }

    private static BlockPos position(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }
}
