package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Real controller ticks and resource transactions; no accelerated world growth or supplied finished tools. */
public final class NeedsGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 1000)
    public void schemaSevenPendingRealBuildRecoversOnceWithLegacyProfileAcrossTwoOpens(TestContext context) throws Exception {
        BlockPos barrel = ground(context); Path file = journal(context, "needs-legacy-pending");
        ((BarrelBlockEntity) context.getWorld().getBlockEntity(barrel)).setStack(0, new ItemStack(Items.OAK_LOG));
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, file)};
        var failureField = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        failureField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var failures = (java.util.concurrent.atomic.AtomicReference<IOException>) failureField.get(context.getWorld().getServer());
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                if (!person(before).get("task").getAsString().equals("BUILD") || person(before).get("work").getAsInt() != 11) {
                    colony[0].tick(); return;
                }
                context.assertTrue(count(person(before), "cargo", "minecraft:oak_log") == 1
                                && count(before, "consumed", "minecraft:oak_log") == 0,
                        "Failure point did not hold exactly one real unpaid-to-building log");
                IOException prior = failures.get();
                context.assertTrue(prior == null, "Server already has an actual chunk-save failure");
                boolean rejected = false;
                failures.set(new IOException("Injected needs schema migration build checkpoint failure"));
                try { colony[0].tick(); } catch (IOException expected) { rejected = true; }
                finally { failures.set(prior); }
                WorldTransactionStore pending = WorldTransactionStore.open(file);
                context.assertTrue(rejected && !pending.pending().isEmpty(), "Actual failed build did not retain its WAL");
                context.assertTrue(pending.pending().stream().anyMatch(change -> change.key().startsWith("block/")),
                        "Pending fixture contains no real world block operation");
                // Explicit derived legacy fixture, not an archival save: retain the real operation unchanged.
                JsonObject legacy = versionSevenProjection(pending.state());
                JsonObject expected = LiveSnapshotValidator.upgrade(legacy); expected.addProperty("paused", true);
                var originalPending = pending.pending(); pending.updateState(legacy);
                context.assertTrue(WorldTransactionStore.open(file).pending().equals(originalPending),
                        "Legacy projection altered the actual pending world operation");
                colony[0].residents().forEach(net.minecraft.entity.Entity::discard);
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (var restored = LiveSettlement.open(context.getWorld().getServer(), file)) {
                        JsonObject recovered = restored.snapshot();
                        assertLegacyLearningDefaults(context, recovered);
                        context.assertTrue(recovered.equals(expected) && restored.needsConfig().equals(LiveNeeds.Config.legacy()),
                                "Migration/recovery changed authoritative state or selected experimental needs");
                        context.assertTrue(WorldTransactionStore.open(file).pending().isEmpty(), "Recovered WAL was not checkpointed");
                        context.assertTrue(recovered.getAsJsonArray("built").size() == 1
                                        && count(recovered, "initialItems", "minecraft:oak_log") == 1
                                        && count(recovered, "consumed", "minecraft:oak_log") == 1
                                        && count(recovered, "produced", "minecraft:oak_log") == 0
                                        && person(recovered).getAsJsonObject("cargo").isEmpty()
                                        && ((BarrelBlockEntity) context.getWorld().getBlockEntity(barrel)).isEmpty(),
                                "Recovered build duplicated or lost its real material");
                        JsonObject built = recovered.getAsJsonArray("built").get(0).getAsJsonObject();
                        context.assertTrue(context.getWorld().getBlockState(new BlockPos(built.get("x").getAsInt(),
                                        built.get("y").getAsInt(), built.get("z").getAsInt())).isOf(Blocks.OAK_LOG),
                                "Recovered committed log is absent from the real world");
                    }
                }
                done[0] = true; context.complete();
            } catch (IOException failure) { throw new RuntimeException(failure); }
        });
        context.runAtTick(900, () -> context.assertTrue(done[0], "Never reached real BUILD WAL failure point: " + colony[0].status()));
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void schemaSevenKeepsLegacyRatesAndExplicitNativeProfilePersistsItsActualDeltas(TestContext context) throws IOException {
        BlockPos barrel = ground(context); Path file = journal(context, "needs-migration");
        JsonObject old;
        try (var colony = LiveSettlement.create(context.getWorld(), barrel, 1, file)) {
            context.assertTrue(colony.needsConfig().equals(LiveNeeds.Config.legacy()), "New default was silently recalibrated");
            colony.setPaused(true); old = colony.snapshot();
        }
        old = versionSevenProjection(old);
        WorldTransactionStore.open(file).updateState(old);
        JsonObject configured;
        try (var colony = LiveSettlement.open(context.getWorld().getServer(), file)) {
            JsonObject migrated = colony.snapshot(), previousDomain = versionSevenProjection(migrated);
            assertLegacyLearningDefaults(context, migrated);
            context.assertTrue(previousDomain.equals(old) && colony.needsConfig().equals(LiveNeeds.Config.legacy()),
                    "Schema seven changed old values or silently selected experimental pacing");
            colony.setPaused(false); JsonObject before = colony.snapshot();
            ticks(colony, 20);
            assertDelta(context, before, colony.snapshot(), "hunger", 20 * 0.012);
            assertDelta(context, before, colony.snapshot(), "thirst", 20 * 0.015);
            assertDelta(context, before, colony.snapshot(), "fatigue", 20 * 0.008);
            colony.setPaused(true); before = colony.snapshot();
            colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG); configured = colony.snapshot();
            assertInterventionOnly(context, before, configured);
            context.assertTrue(configured.getAsJsonArray("history").get(configured.getAsJsonArray("history").size() - 1)
                    .getAsString().contains("LEGACY v1 to NATIVE_LONG v1 (experimental)"), "Profile history lacks exact old/new policy");
        }
        try (var colony = LiveSettlement.open(context.getWorld().getServer(), file)) {
            context.assertTrue(configured.equals(colony.snapshot()), "Profile reopen changed current state");
            ticks(colony, 20);
            context.assertTrue(configured.equals(colony.snapshot()), "Paused profile advanced physiology");
            colony.setPaused(false); JsonObject before = colony.snapshot(); ticks(colony, 20);
            assertDelta(context, before, colony.snapshot(), "hunger", 20 * 0.0006);
            assertDelta(context, before, colony.snapshot(), "thirst", 20 * 0.00075);
            assertDelta(context, before, colony.snapshot(), "fatigue", 20 * 0.0004);
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void nativeProfileScalesRealRestHealingAndDeprivationTogether(TestContext context) throws IOException {
        BlockPos barrel = ground(context); Path file = journal(context, "needs-rest"); JsonObject state;
        try (var colony = LiveSettlement.create(context.getWorld(), barrel, 1, file)) { colony.setPaused(true); state = colony.snapshot(); }
        state.add("needs", new LiveNeeds.Config(1, LiveNeeds.Profile.NATIVE_LONG).json());
        JsonObject person = person(state);
        person.addProperty("health", 80); person.addProperty("fatigue", 50);
        person.addProperty("task", "REST"); person.add("target", state.get("stockpile").deepCopy());
        LiveSnapshotValidator.validate(state); WorldTransactionStore.open(file).updateState(state);
        try (var colony = LiveSettlement.open(context.getWorld().getServer(), file)) {
            colony.setPaused(false); JsonObject before = colony.snapshot(); ticks(colony, 20); state = colony.snapshot();
            assertDelta(context, before, state, "health", 20 * 0.001);
            assertDelta(context, before, state, "fatigue", 20 * (0.0004 - 0.025));
            context.assertTrue(person(state).get("task").getAsString().equals("REST")
                    && person(state).get("work").getAsInt() == 20, "Real unsheltered rest did not continue");
            colony.setPaused(true); state = colony.snapshot();
        }
        person(state).addProperty("hunger", 96);
        LiveSnapshotValidator.validate(state); WorldTransactionStore.open(file).updateState(state);
        try (var colony = LiveSettlement.open(context.getWorld().getServer(), file)) {
            colony.setPaused(false); JsonObject before = colony.snapshot(); ticks(colony, 20);
            assertDelta(context, before, colony.snapshot(), "health", -20 * 0.005);
            context.assertTrue(colony.snapshot().getAsJsonObject("consumed").isEmpty(), "Needs calibration supplied or consumed phantom food");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void runningAndRecordedTrialsRejectProfileChangesWithoutPartialMutation(TestContext context) throws IOException {
        BlockPos barrel = ground(context); Path file = journal(context, "needs-command");
        try (var colony = LiveSettlement.create(context.getWorld(), barrel, 1, file)) {
            var bridge = new LiveBridge(context.getWorld().getServer(), file, colony, () -> 0L);
            var source = context.getWorld().getServer().getCommandSource().withWorld(context.getWorld());
            colony.setPaused(false); JsonObject before = colony.snapshot();
            context.assertTrue(bridge.configureNeeds(source, LiveNeeds.Profile.NATIVE_LONG) == 0 && before.equals(colony.snapshot()),
                    "Running profile change mutated the colony");
            colony.setPaused(true);
            context.assertTrue(bridge.experimentStart(source, "needs-guard-" + UUID.randomUUID().toString().substring(0, 8), 1) == 1,
                    "Controlled recording did not start");
            colony.setPaused(true); before = colony.snapshot();
            byte[] saved = Files.readAllBytes(file);
            context.assertTrue(bridge.configureNeeds(source, LiveNeeds.Profile.NATIVE_LONG) == 0
                    && before.equals(colony.snapshot()) && java.util.Arrays.equals(saved, Files.readAllBytes(file)),
                    "Paused active recording accepted or partially persisted a new profile");
            context.assertTrue(bridge.experimentStop(source) == 1
                    && bridge.configureNeeds(source, LiveNeeds.Profile.NATIVE_LONG) == 1,
                    "Stopped recording prevented a valid explicit profile change");
            context.assertTrue(colony.needsConfig().profile() == LiveNeeds.Profile.NATIVE_LONG, "Command did not apply selected profile");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 1000)
    public void paidCarriedLogAndOngoingBuildSurviveProfileChangeAndReopenWithoutDuplication(TestContext context) throws IOException {
        BlockPos barrel = ground(context); Path file = journal(context, "needs-paid-build");
        ((BarrelBlockEntity) context.getWorld().getBlockEntity(barrel)).setStack(0, new ItemStack(Items.OAK_LOG));
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, file)};
        boolean[] changed = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick(); JsonObject state = colony[0].snapshot();
                if (!changed[0] && person(state).get("task").getAsString().equals("BUILD")
                        && count(person(state), "cargo", "minecraft:oak_log") == 1) {
                    context.assertTrue(count(state, "consumed", "minecraft:oak_log") == 0, "Carried input already consumed");
                    colony[0].setPaused(true); JsonObject before = colony[0].snapshot();
                    colony[0].configureNeeds(LiveNeeds.Profile.NATIVE_LONG); JsonObject configured = colony[0].snapshot();
                    assertInterventionOnly(context, before, configured);
                    colony[0].close(); colony[0] = LiveSettlement.open(context.getWorld().getServer(), file);
                    context.assertTrue(configured.equals(colony[0].snapshot()), "Reopen lost ongoing work, paid cargo or new policy");
                    colony[0].setPaused(false); changed[0] = true;
                }
                if (!changed[0] || state.getAsJsonArray("built").isEmpty()) return;
                JsonObject built = state.getAsJsonArray("built").get(0).getAsJsonObject();
                context.assertTrue(context.getWorld().getBlockState(new BlockPos(built.get("x").getAsInt(),
                                built.get("y").getAsInt(), built.get("z").getAsInt())).isOf(Blocks.OAK_LOG),
                        "Completion marker has no physical log");
                context.assertTrue(count(state, "initialItems", "minecraft:oak_log") == 1
                                && count(state, "consumed", "minecraft:oak_log") == 1
                                && count(state, "produced", "minecraft:oak_log") == 0
                                && person(state).getAsJsonObject("cargo").isEmpty()
                                && ((BarrelBlockEntity) context.getWorld().getBlockEntity(barrel)).isEmpty(),
                        "Profile/reopen duplicated or lost the single paid log");
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException failure) { throw new RuntimeException(failure); }
        });
        context.runAtTick(900, () -> context.assertTrue(done[0], "Profile transition interrupted actual paid construction: " + colony[0].status()));
    }

    private static void ticks(LiveSettlement colony, int ticks) throws IOException { for (int i = 0; i < ticks; i++) colony.tick(); }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static int count(JsonObject state, String field, String item) {
        return state.getAsJsonObject(field).has(item) ? state.getAsJsonObject(field).get(item).getAsInt() : 0;
    }
    private static void assertDelta(TestContext context, JsonObject before, JsonObject after, String need, double expected) {
        context.assertTrue(Math.abs(person(after).get(need).getAsDouble() - person(before).get(need).getAsDouble() - expected) < 1e-6,
                "Unexpected real " + need + " delta: " + person(before).get(need) + " -> " + person(after).get(need));
    }
    private static JsonObject versionSevenProjection(JsonObject state) {
        JsonObject old = state.deepCopy();
        old.remove("needs"); old.remove("autonomousDevelopment"); old.remove("lastDevelopmentPlanTick"); old.remove("mechanicalPlan");
        old.remove("controller"); old.remove("controllerId"); old.remove("agentBlocks");
        old.remove("personalLearningEnabled");
        old.addProperty("version", 7);
        for (var entry : old.getAsJsonArray("residents")) {
            JsonObject resident = entry.getAsJsonObject();
            resident.remove("resourceMemory"); resident.remove("agentSequence");
            resident.remove("decisionSource"); resident.remove("actionResult");
            resident.remove("agentCount");
            resident.remove("agentExperience");
            resident.remove("witnessMemory");
            resident.remove("environmentalBurden");
            resident.remove("personalLearning");
            resident.remove("spatialMemory");
        }
        return old;
    }

    private static void assertLegacyLearningDefaults(TestContext context, JsonObject state) {
        context.assertTrue(!state.get("personalLearningEnabled").getAsBoolean()
                        && state.getAsJsonArray("residents").asList().stream()
                        .allMatch(entry -> entry.getAsJsonObject().get("personalLearning").isJsonNull()),
                "Legacy migration enabled private learning or invented personal parameters");
    }

    private static void assertInterventionOnly(TestContext context, JsonObject before, JsonObject after) {
        JsonObject a = before.deepCopy(), b = after.deepCopy();
        for (String field : List.of("needs", "history")) { a.remove(field); b.remove(field); }
        context.assertTrue(a.equals(b), "Profile intervention changed needs values, ongoing tasks, cargo, calendar or other state");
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
