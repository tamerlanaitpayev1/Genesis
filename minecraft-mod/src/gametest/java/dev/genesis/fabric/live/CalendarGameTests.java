package dev.genesis.fabric.live;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Explicit calendar configuration, durable state and bounded future aging; no accelerated world ticks. */
public final class CalendarGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void calendarPersistsWithoutChangingAgeNeedsOrInventoriesAndOnlyFutureTicksAge(TestContext context) throws IOException {
        BlockPos barrel = ground(context);
        Path journal = journal(context, "calendar-persistence");
        JsonObject configured;
        try (var colony = LiveSettlement.create(context.getWorld(), barrel, 1, journal)) {
            colony.setPaused(true);
            JsonObject before = colony.snapshot();
            colony.configureCalendar(20);
            configured = colony.snapshot();
            assertUnchangedLife(context, before, configured);
            context.assertTrue(configured.getAsJsonObject("society").getAsJsonObject("config").get("ticksPerMonth").getAsInt() == 20,
                    "Explicit calendar configuration was not installed");
            String event = configured.getAsJsonArray("history").get(configured.getAsJsonArray("history").size() - 1).getAsString();
            context.assertTrue(event.contains("Operator changed biological calendar from 1200 to 20"),
                    "Calendar intervention omitted its old and new values from history");
        }
        try (var restored = LiveSettlement.open(context.getWorld().getServer(), journal)) {
            var reopened = restored.snapshot();
            context.assertTrue(reopened.get("society").equals(configured.get("society")), "Reopening changed the configured calendar or biography");
            for (int tick = 0; tick < 20; tick++) restored.tick();
            assertUnchangedLife(context, configured, restored.snapshot());
            restored.setPaused(false);
            for (int tick = 0; tick < 20; tick++) restored.tick();
            var advanced = restored.snapshot();
            context.assertTrue(advanced.get("tick").getAsLong() == configured.get("tick").getAsLong() + 20,
                    "Fast biological calendar multiplied physical colony ticks");
            int oldAge = age(configured), newAge = age(advanced);
            context.assertTrue(newAge == oldAge + 1, "Twenty future active ticks should age exactly one month, not catch up past time");
            double beforeHunger = configured.getAsJsonArray("residents").get(0).getAsJsonObject().get("hunger").getAsDouble();
            double afterHunger = advanced.getAsJsonArray("residents").get(0).getAsJsonObject().get("hunger").getAsDouble();
            context.assertTrue(Math.abs(afterHunger - beforeHunger - 20 * 0.012) < 1e-8,
                    "Calendar configuration multiplied physiological need ticks");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void runningAndInvalidCalendarChangesLeaveStateUntouched(TestContext context) throws IOException {
        BlockPos barrel = ground(context);
        try (var colony = LiveSettlement.create(context.getWorld(), barrel, 1, journal(context, "calendar-refusal"))) {
            colony.setPaused(false);
            JsonObject before = colony.snapshot();
            boolean rejected = false;
            try { colony.configureCalendar(20); } catch (IllegalArgumentException expected) { rejected = true; }
            context.assertTrue(rejected && before.equals(colony.snapshot()), "Running colony accepted a calendar change or partially mutated its state");
            colony.setPaused(true);
            for (int invalid : new int[]{19, 1_000_001}) {
                before = colony.snapshot(); rejected = false;
                try { colony.configureCalendar(invalid); } catch (IllegalArgumentException expected) { rejected = true; }
                context.assertTrue(rejected && before.equals(colony.snapshot()), "Out-of-range calendar modified persisted state");
            }
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void activeFamilyPlanPreventsCalendarChangeAndRetainsItsDueTick(TestContext context) throws IOException {
        BlockPos barrel = ground(context);
        Path journal = journal(context, "calendar-family-plan");
        JsonObject state;
        try (var initial = LiveSettlement.create(context.getWorld(), barrel, 2, journal)) { state = initial.snapshot(); }
        // A controlled existing-plan fixture: its future dueTick must never be silently rescaled.
        LiveSociety.State society = plannedPair();
        state.addProperty("tick", society.lastTick());
        state.add("society", new GsonBuilder().serializeNulls().create().toJsonTree(society));
        LiveSnapshotValidator.validate(state); WorldTransactionStore.open(journal).updateState(state);
        try (var colony = LiveSettlement.open(context.getWorld().getServer(), journal)) {
            JsonObject before = colony.snapshot();
            boolean rejected = false;
            try { colony.configureCalendar(20); } catch (IllegalArgumentException expected) { rejected = true; }
            context.assertTrue(rejected && before.equals(colony.snapshot()), "Calendar change altered an existing family plan or its deadline");
        }
        try (var reopened = LiveSettlement.open(context.getWorld().getServer(), journal)) {
            context.assertTrue(reopened.snapshot().getAsJsonObject("society").get("plans")
                            .equals(state.getAsJsonObject("society").get("plans")),
                    "Rejected calendar update changed the family plan on disk");
        }
        context.complete();
    }

    private static LiveSociety.State plannedPair() {
        for (int seed = 1; seed <= 100; seed++) {
            var state = LiveSociety.founders(seed, 0, List.of("resident-1", "resident-2"));
            var observations = List.of(new LiveSociety.Observation("resident-1", 0, 64, 0, 100, 10, 10, 10, 0),
                    new LiveSociety.Observation("resident-2", 1, 64, 0, 100, 10, 10, 10, 0));
            for (int tick = 200; tick <= 600; tick += 200)
                state = LiveSociety.advance(state, tick, observations, new LiveSociety.Habitat(64, 4, true));
            if (!state.plans().isEmpty()) return state;
        }
        throw new AssertionError("Controlled seed range produced no compatible founder pair");
    }
    private static void assertUnchangedLife(TestContext context, JsonObject before, JsonObject after) {
        for (String field : List.of("tick", "residents", "initialItems", "produced", "consumed", "crafted", "imported", "exported"))
            context.assertTrue(before.get(field).equals(after.get(field)), "Calendar configuration changed " + field);
        for (String field : List.of("startedAtTick", "lastTick", "nextPlanId", "nextEventId", "people", "bonds", "plans"))
            context.assertTrue(before.getAsJsonObject("society").get(field).equals(after.getAsJsonObject("society").get(field)),
                    "Calendar configuration changed biological history: " + field);
    }
    private static int age(JsonObject state) {
        return state.getAsJsonObject("society").getAsJsonArray("people").get(0).getAsJsonObject()
                .getAsJsonObject("biology").get("ageMonths").getAsInt();
    }
    private static BlockPos ground(TestContext context) {
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState()); return barrel;
    }
    private static Path journal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory); return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
}
