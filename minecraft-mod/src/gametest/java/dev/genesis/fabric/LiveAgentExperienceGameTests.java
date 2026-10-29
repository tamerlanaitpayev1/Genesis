package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.WorldAgentProtocol.Intent;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import dev.genesis.core.agent.WorldAgentProtocol.Observation;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Scripted test inputs prove executor memory, not learned behaviour or subjective experience. */
public final class LiveAgentExperienceGameTests implements FabricGameTest {
    private static final String ID = "resident-1", OTHER = "resident-2", BERRY = "minecraft:sweet_berries";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 60)
    public void observationAndRejectedCommandsDoNotInventOrSharePersonalHistory(TestContext context) throws Exception {
        try (var f = new Fixture(context, "private-experience")) {
            var before = f.state();
            var view = f.observe(f.berry);
            context.assertTrue(before.equals(f.state()) && view.memory().episodes().isEmpty(), "Observation changed durable state");
            var bad = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.MOVE, position(f.barrel)));
            context.assertTrue(!bad.accepted() && before.equals(f.state()), "Unseen target invented an experience or changed state");
            f.accept(context, Kind.WAIT, null);
            var own = f.observe(null);
            var other = f.colony.observeAgent(OTHER, List.of());
            context.assertTrue(own.memory().ownerId().equals(ID) && own.memory().episodes().size() == 1
                            && other.memory().ownerId().equals(OTHER) && other.memory().episodes().isEmpty(),
                    "Residents received another person's history");
            context.assertTrue(!memory(f.state(), ID).toString().contains(view.token()), "Observation capability was persisted in memory");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 240)
    public void realHarvestStoresObservedPlantAndPaidOutcomeAcrossTwoDiskOpens(TestContext context) throws Exception {
        var f = new Fixture(context, "harvest-experience"); int[] phase = {0};
        run(context, f, 230, () -> {
            f.colony.tick();
            if (phase[0] == 0) {
                var observed = f.accept(context, Kind.HARVEST, f.berry);
                var episode = last(memory(f.state(), ID));
                context.assertTrue(episode.get("result").getAsString().equals("ACCEPTED") && episode.get("after").isJsonNull()
                                && episode.getAsJsonObject("before").getAsJsonObject("body").get("tick").getAsLong() == observed.tick(),
                        "Acceptance was misreported as successful harvesting");
                phase[0] = 1; return false;
            }
            if (!person(f.state(), ID).get("task").getAsString().equals("IDLE")) return false;
            var learned = f.observe(null).memory(); var episode = learned.episodes().getLast();
            int produced = f.state().getAsJsonObject("produced").get(BERRY).getAsInt();
            context.assertTrue(episode.result().equals("COMPLETED") && produced > 0
                            && episode.before().body().cargo().isEmpty() && episode.after().cargo().get(BERRY) == produced
                            && episode.before().blocks().stream().anyMatch(block -> block.position().equals(position(f.berry))
                            && block.properties().get("age").equals("3"))
                            && context.getWorld().getBlockState(f.berry).get(SweetBerryBushBlock.AGE) == 1,
                    "Personal memory does not match the observed bush and real paid harvest");
            for (int opening = 0; opening < 2; opening++) {
                f.reopen();
                context.assertTrue(learned.equals(f.observe(null).memory()), "Reopen changed confirmed experience");
                context.assertTrue(person(f.state(), ID).getAsJsonObject("cargo").get(BERRY).getAsInt() == produced,
                        "Memory replay changed real carried resources");
            }
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 60)
    public void replacementCancelsOldEpisodeAndPauseReopenPreservesPendingAction(TestContext context) throws Exception {
        try (var f = new Fixture(context, "replacement-experience")) {
            f.accept(context, Kind.MOVE, f.start.west(2));
            var pending = memory(f.state(), ID).deepCopy();
            f.colony.setPaused(true); f.reopen();
            context.assertTrue(pending.equals(memory(f.state(), ID)), "Pause/close falsely completed or cancelled pending experience");
            f.colony.setPaused(false); f.accept(context, Kind.WAIT, null);
            var entries = f.observe(null).memory().episodes();
            context.assertTrue(entries.size() == 2 && entries.getFirst().result().equals("CANCELLED")
                            && entries.getLast().result().equals("COMPLETED") && entries.getLast().action().kind() == Kind.WAIT,
                    "Replacement claimed old movement completed, or waiting remained pending");
            var finalMemory = memory(f.state(), ID).deepCopy(); f.reopen();
            context.assertTrue(finalMemory.equals(memory(f.state(), ID)), "Disk reopen changed replacement result");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 60)
    public void deathFreezesPendingPersonalEpisodeAndRejectsOldIntentAfterDiskOpen(TestContext context) throws Exception {
        try (var f = new Fixture(context, "terminal-experience")) {
            f.accept(context, Kind.REST, null);
            var view = f.observe(null);
            var stale = new Intent(view.token(), view.nextSequence(), Kind.WAIT, null);
            var entity = f.colony.residents().stream().filter(resident -> resident.residentId().equals(ID)).findFirst().orElseThrow();
            context.assertTrue(entity.damage(context.getWorld().getDamageSources().generic(), 1000), "Native lethal damage was not applied");
            var archive = memory(f.state(), ID).deepCopy(); var episode = last(archive);
            context.assertTrue(episode.get("result").getAsString().equals("DIED")
                            && episode.getAsJsonObject("after").getAsJsonObject("needs").get("health").getAsDouble() == 0,
                    "Pending action failed to capture terminal death");
            for (int opening = 0; opening < 2; opening++) {
                f.reopen(); f.colony.tick();
                context.assertTrue(archive.equals(memory(f.state(), ID)) && memory(f.state(), OTHER).getAsJsonArray("episodes").isEmpty(),
                        "Death archive changed or leaked into another resident");
                context.assertTrue(f.colony.submitAgent(ID, stale).reason().equals("RESIDENT_DEAD"), "Archived experience restored action permission");
            }
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 280)
    public void historyRetentionIsBoundedAndDoesNotResetSequenceOnDisk(TestContext context) throws Exception {
        var f = new Fixture(context, "bounded-experience"); int[] submitted = {0}; long[] next = {0};
        run(context, f, 270, () -> {
            f.colony.tick(); long now = context.getWorld().getTime();
            if (now < next[0]) return false;
            f.accept(context, Kind.WAIT, null); submitted[0]++; next[0] = now + 21;
            if (submitted[0] < AgentExperience.MAX_EPISODES + 2) return false;
            var view = f.observe(null); var episodes = view.memory().episodes();
            context.assertTrue(episodes.size() == AgentExperience.MAX_EPISODES && episodes.getFirst().sequence() == 3
                            && episodes.getLast().sequence() == submitted[0] && view.nextSequence() == submitted[0] + 1,
                    "Retention grew without bound or reused discarded sequence numbers");
            f.reopen(); context.assertTrue(view.memory().equals(f.observe(null).memory()), "Bounded history failed disk preservation");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 80)
    public void changedTargetRecordsCancellationWithoutFabricatingHarvest(TestContext context) throws Exception {
        var f = new Fixture(context, "cancelled-experience"); int[] phase = {0};
        run(context, f, 70, () -> {
            f.colony.tick();
            if (phase[0] == 0) {
                f.accept(context, Kind.HARVEST, f.berry);
                context.getWorld().setBlockState(f.berry, Blocks.AIR.getDefaultState()); phase[0]++; return false;
            }
            if (!person(f.state(), ID).get("task").getAsString().equals("IDLE")) return false;
            var episode = f.observe(null).memory().episodes().getLast();
            context.assertTrue(episode.result().equals("CANCELLED") && episode.after().cargo().isEmpty()
                            && f.state().getAsJsonObject("produced").isEmpty(), "Missing plant was recorded as a paid successful harvest");
            var history = memory(f.state(), ID).deepCopy(); f.reopen();
            context.assertTrue(history.equals(memory(f.state(), ID)), "Cancellation was lost on disk reopen");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 60)
    public void restFinalResultOverridesItsInternalCleanupStatus(TestContext context) throws Exception {
        try (var f = new Fixture(context, "rest-experience")) {
            f.accept(context, Kind.REST, null); f.colony.tick();
            var episode = f.observe(null).memory().episodes().getLast();
            context.assertTrue(episode.result().equals("COMPLETED") && episode.after().tick() > episode.accepted().tick(),
                    "Internal REST cleanup was recorded as a cancellation or fabricated at acceptance time");
            var completed = memory(f.state(), ID).deepCopy(); f.reopen();
            context.assertTrue(completed.equals(memory(f.state(), ID)), "Free action result was not durably saved");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_experience", tickLimit = 60)
    public void failedAcceptanceSaveDoesNotInventExperienceAndRetryUsesOneSequence(TestContext context) throws Exception {
        try (var f = new Fixture(context, "failed-acceptance-experience")) {
            var view = f.observe(null); var before = f.state();
            var storeField = LiveSettlement.class.getDeclaredField("store"); storeField.setAccessible(true);
            var store = storeField.get(f.colony);
            var pathField = WorldTransactionStore.class.getDeclaredField("path"); pathField.setAccessible(true);
            var original = pathField.get(store);
            var blocker = f.file.resolveSibling(f.file.getFileName() + ".write-failure-fixture");
            Files.writeString(blocker, "Retained test fixture: regular file cannot be a journal parent.\n");
            boolean failed = false;
            try {
                pathField.set(store, blocker.resolve("unwritable.json"));
                f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.WAIT, null));
            } catch (IOException expected) { failed = true; }
            finally { pathField.set(store, original); }
            context.assertTrue(failed && before.equals(f.state()) && before.equals(WorldTransactionStore.open(f.file).state()),
                    "Failed acceptance persisted an invented decision or changed live state");
            f.accept(context, Kind.WAIT, null);
            var experience = f.observe(null).memory().episodes();
            context.assertTrue(experience.size() == 1 && experience.getFirst().sequence() == 1,
                    "Retry skipped a sequence or duplicated the failed attempt");
        }
        context.complete();
    }

    private static JsonObject person(JsonObject state, String id) {
        for (var value : state.getAsJsonArray("residents")) {
            var resident = value.getAsJsonObject(); if (resident.get("id").getAsString().equals(id)) return resident;
        }
        throw new IllegalArgumentException("Missing resident " + id);
    }
    private static JsonObject memory(JsonObject state, String id) { return person(state, id).getAsJsonObject("agentExperience"); }
    private static JsonObject last(JsonObject memory) { var entries = memory.getAsJsonArray("episodes"); return entries.get(entries.size() - 1).getAsJsonObject(); }
    private static Position position(BlockPos pos) { return new Position(pos.getX(), pos.getY(), pos.getZ()); }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Tick action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Experience test timed out: " + f.colony.status());
            f.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel, start, berry; final Path file;
        LiveSettlement colony; boolean closed;
        Fixture(TestContext context, String name) throws IOException {
            this.context = context; barrel = SettlementFixture.prepare(context); start = barrel.south(3); berry = start.east(2);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            context.getWorld().setBlockState(berry, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 2, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", "gametest-experience");
                for (int i = 0; i < 2; i++) {
                    var pos = start.south(i * 3);
                    colony.residents().get(i).refreshPositionAndAngles(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0, 0);
                }
                colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        JsonObject state() { return colony.snapshot(); }
        Observation observe(BlockPos target) { return colony.observeAgent(ID, target == null ? List.of() : List.of(position(target))); }
        Observation accept(TestContext context, Kind kind, BlockPos target) throws IOException {
            var view = observe(target);
            var result = colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), kind, target == null ? null : position(target)));
            context.assertTrue(result.accepted(), "Prepared intention rejected: " + result); return view;
        }
        void reopen() throws IOException {
            colony.close(); colony = LiveSettlement.open(context.getWorld().getServer(), file);
            long tick = state().get("tick").getAsLong();
            colony.tick(); // Paused projection refresh after disk open, not simulated action progress.
            context.assertTrue(state().get("paused").getAsBoolean() && state().get("tick").getAsLong() == tick,
                    "Projection refresh advanced biological time during disk verification");
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (!closed) { closed = true; colony.close(); } }
    }
}
