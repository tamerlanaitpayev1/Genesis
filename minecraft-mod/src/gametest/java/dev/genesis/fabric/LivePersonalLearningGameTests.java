package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
import dev.genesis.fabric.live.LiveAgentExperienceJson;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LivePersonalLearningJson;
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
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Explicit synthetic policy weights test native persistence/authority, not learned competence. */
public final class LivePersonalLearningGameTests implements FabricGameTest {
    private static final String ID = "resident-1", OTHER = "resident-2", BERRY = "minecraft:sweet_berries";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 80)
    public void optInStartsAtOwnCurrentSequenceAndRefusesReceiptlessOrForeignAction(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-opt-in", Kind.WAIT, false)) {
            context.assertTrue(!f.colony.personalLearningEnabled() && f.colony.personalLearningState(ID).isEmpty()
                    && person(f.state(), ID).get("personalLearning").isJsonNull(), "Fresh life was silently enrolled");
            var legacy = f.observe(null);
            context.assertTrue(f.colony.submitAgent(ID, new Intent(legacy.token(), legacy.nextSequence(), Kind.WAIT, null)).accepted(),
                    "Disabled personal learning changed ordinary action acceptance");
            f.colony.setPaused(true); f.colony.configurePersonalLearning(true, f.base);
            context.assertTrue(f.own().lastResolvedSequence() == 1 && f.own().updates() == 0 && f.own().revision() == 0
                    && f.own().residual().stream().allMatch(value -> value == 0), "Enrollment replayed old experience");
            f.colony.setPaused(false);
            var view = f.observe(null); var selected = f.adapter.select(view, f.own()); var before = f.state();
            context.assertTrue(f.colony.submitAgent(ID, selected.decision().intent()).reason().equals("PERSONAL_RECEIPT_REQUIRED")
                    && before.equals(f.state()), "Enabled external action bypassed exact receipt admission");
            var exact = selected.receipt();
            var foreign = new PersonalLearning.Receipt(OTHER, exact.contract(), exact.expectedRevision(), exact.sequence(),
                    exact.observedBody(), exact.action(), exact.features(), exact.baseScore());
            context.assertTrue(f.colony.submitPersonalAgent(ID, selected.decision().intent(), foreign).reason().equals("PERSONAL_CONTRACT_MISMATCH")
                    && before.equals(f.state()), "Foreign receipt changed the requested life");
            context.assertTrue(f.colony.submitPersonalAgent(ID, selected.decision().intent(), exact).accepted()
                    && f.own().pending().receipt().equals(exact) && f.own().pending().receipt().sequence() == 2,
                    "Exact receipt was not accepted with its own sequence");
            context.assertTrue(f.colony.personalLearningState(OTHER).orElseThrow().updates() == 0
                    && f.colony.personalLearningState(OTHER).orElseThrow().pending() == null,
                    "Owner acceptance changed another resident's private sample");
            var disk = WorldTransactionStore.open(f.file).state();
            context.assertTrue(person(disk, ID).get("personalLearning").equals(person(f.state(), ID).get("personalLearning"))
                    && person(disk, ID).get("agentExperience").equals(person(f.state(), ID).get("agentExperience")),
                    "Receipt and accepted episode were not durable together");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 80)
    public void failedReceiptAndUpdateWritesLeaveNoPartialLearningAndRetriesApplyExactlyOnce(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-write-failure", Kind.WAIT, true)) {
            var selected = f.select(null); var before = f.state(); boolean failed = false;
            try (var ignored = new JournalWriteFailure(f)) {
                try { f.colony.submitPersonalAgent(ID, selected.decision().intent(), selected.receipt()); }
                catch (IOException expected) { failed = true; }
            }
            context.assertTrue(failed && before.equals(f.state()) && before.equals(WorldTransactionStore.open(f.file).state()),
                    "Failed acceptance invented a receipt, episode or sequence");
            f.accept(null); var pending = f.own(); var proposal = PersonalLearning.propose(pending, f.memory());
            before = f.state(); failed = false;
            try (var ignored = new JournalWriteFailure(f)) {
                try { f.colony.applyPersonalLearningUpdate(ID, proposal); }
                catch (IOException expected) { failed = true; }
            }
            context.assertTrue(failed && before.equals(f.state()) && before.equals(WorldTransactionStore.open(f.file).state()),
                    "Failed update changed in-memory weights or disk receipt eligibility");
            context.assertTrue(f.colony.applyPersonalLearningUpdate(ID, proposal) == PersonalLearning.ApplyStatus.APPLIED
                    && f.own().updates() == 1 && f.own().pending() == null, "Retry did not resolve exactly one sample");
            var applied = f.own();
            context.assertTrue(f.colony.applyPersonalLearningUpdate(ID, proposal) == PersonalLearning.ApplyStatus.ALREADY_APPLIED
                    && applied.equals(f.own()), "Duplicate proposal learned twice");
            f.reopen();
            context.assertTrue(applied.equals(f.own()), "Disk reopen changed confirmed weights");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 240)
    public void realBerryAfterStateAndPrivateUpdateSurviveTwoDiskReopens(TestContext context) throws Exception {
        var f = new Fixture(context, "personal-real-harvest", Kind.HARVEST, true); int[] phase = {0};
        run(context, f, () -> {
            f.colony.tick();
            if (phase[0]++ == 0) {
                f.accept(f.berry);
                context.assertTrue(f.memory().episodes().getLast().result().equals("ACCEPTED") && f.own().updates() == 0,
                        "Unfinished harvesting was trained or reported as complete");
                return false;
            }
            if (!person(f.state(), ID).get("task").getAsString().equals("IDLE")) return false;
            var episode = f.memory().episodes().getLast(); var pending = f.own();
            int produced = f.state().getAsJsonObject("produced").get(BERRY).getAsInt();
            context.assertTrue(episode.result().equals("COMPLETED") && produced > 0
                    && episode.after().cargo().get(BERRY) == produced && pending.pending() != null
                    && context.getWorld().getBlockState(f.berry).get(SweetBerryBushBlock.AGE) == 1
                    && WorldTransactionStore.open(f.file).pending().isEmpty(), "Own outcome does not match checkpointed native berry harvest");
            var proposal = PersonalLearning.propose(pending, f.memory());
            f.reopen();
            context.assertTrue(pending.equals(f.own()) && episode.equals(f.memory().episodes().getLast())
                    && f.colony.applyPersonalLearningUpdate(ID, proposal) == PersonalLearning.ApplyStatus.STALE,
                    "Paused reopen changed pending evidence or permitted publication");
            f.colony.setPaused(false);
            context.assertTrue(f.colony.applyPersonalLearningUpdate(ID, proposal) == PersonalLearning.ApplyStatus.APPLIED,
                    "Exact recovered proposal did not publish");
            var learned = f.own(); f.reopen();
            context.assertTrue(learned.equals(f.own()) && learned.updates() == 1 && learned.pending() == null
                    && person(f.state(), ID).getAsJsonObject("cargo").get(BERRY).getAsInt() == produced
                    && f.state().getAsJsonObject("produced").get(BERRY).getAsInt() == produced,
                    "Second disk reopen duplicated materials or personal updates");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 80)
    public void pausePreservesPendingAndProfileInterventionSkipsWithoutForgingPhysicalOutcome(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-profile", Kind.REST, true)) {
            f.accept(null); var pending = f.own(); var episode = f.memory().episodes().getLast();
            var issued = f.observe(null); // Lease will be invalidated by the explicit intervention.
            f.colony.setPaused(true); f.colony.tick(); f.reopen();
            context.assertTrue(pending.equals(f.own()) && episode.equals(f.memory().episodes().getLast()),
                    "Pause or disk reopen falsely cancelled, completed or trained a pending action");
            f.colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
            context.assertTrue(f.colony.personalLearningEnabled() && f.own().pending() == null && f.own().updates() == 0
                    && pending.residual().equals(f.own().residual()) && episode.equals(f.memory().episodes().getLast())
                    && person(f.state(), ID).get("task").getAsString().equals("REST"),
                    "Profile exclusion changed the physical episode or erased retained weights");
            f.colony.setPaused(false);
            var stale = new Intent(issued.token(), issued.nextSequence(), Kind.CANCEL, null);
            context.assertTrue(f.colony.submitAgent(ID, stale).reason().equals("STALE_OBSERVATION"), "Profile intervention retained an old authority lease");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 80)
    public void explicitCancellationSkipsPendingBeforeAppendingReplacementEpisode(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-cancel", Kind.REST, true)) {
            f.accept(null); var pending = f.own(); var view = f.observe(null);
            var result = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.CANCEL, null));
            var entries = f.memory().episodes();
            context.assertTrue(result.accepted() && result.sequence() == 2 && entries.size() == 2
                    && entries.getFirst().result().equals("CANCELLED") && entries.getLast().action().kind() == Kind.CANCEL
                    && f.own().lastResolvedSequence() == 1 && f.own().pending() == null && f.own().updates() == 0
                    && f.own().residual().equals(pending.residual()), "Replacement stranded or trained its cancelled previous sample");
            var resolved = f.own(); f.reopen();
            context.assertTrue(resolved.equals(f.own()), "Cancellation resolution changed on disk");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 80)
    public void disableAndControllerSwitchRetainPrivateWeightsAndRejectOldPublication(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-disable", Kind.WAIT, true)) {
            f.accept(null); var first = PersonalLearning.propose(f.own(), f.memory());
            context.assertTrue(f.colony.applyPersonalLearningUpdate(ID, first) == PersonalLearning.ApplyStatus.APPLIED, "Fixture first update failed");
            var weights = f.own().residual(); f.accept(null); var obsolete = PersonalLearning.propose(f.own(), f.memory());
            f.colony.setPaused(true); f.colony.configurePersonalLearning(false, null);
            context.assertTrue(!f.colony.personalLearningEnabled() && f.own().pending() == null && f.own().updates() == 1
                    && weights.equals(f.own().residual()), "Disable reset weights or trained its excluded sample");
            f.colony.configurePersonalLearning(true, f.base);
            context.assertTrue(f.own().updates() == 1 && weights.equals(f.own().residual()), "Re-enable erased the same compatible life");
            f.colony.configureController("AGENT", "external-fixture");
            context.assertTrue(!f.colony.personalLearningEnabled() && weights.equals(f.own().residual()), "Controller switch kept learning enabled or erased weights");
            f.colony.setPaused(false);
            context.assertTrue(f.colony.applyPersonalLearningUpdate(ID, obsolete) == PersonalLearning.ApplyStatus.STALE,
                    "Old controller proposal published after its ownership change");
            f.colony.setPaused(true); var otherBase = policy(Kind.MOVE);
            f.colony.configureController("AGENT", PersonalLearning.contractFor(otherBase).controllerId());
            boolean rejected = false;
            try { f.colony.configurePersonalLearning(true, otherBase); } catch (IllegalArgumentException expected) { rejected = true; }
            context.assertTrue(rejected && !f.colony.personalLearningEnabled() && weights.equals(f.own().residual()),
                    "A different base silently reset or reinterpreted retained private weights");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 100)
    public void disabledIncompatibleLifeStillTerminatesAndCannotPublishAcrossDiskOpen(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-incompatible-death", Kind.WAIT, true)) {
            f.accept(null); var proposal = PersonalLearning.propose(f.own(), f.memory());
            f.colony.setPaused(true); f.colony.configurePersonalLearning(false, null); f.colony.close();
            var journal = WorldTransactionStore.open(f.file); var saved = journal.state();
            // Explicit compatibility fixture; this does not claim these weights came from another executable model.
            person(saved, ID).getAsJsonObject("personalLearning").getAsJsonObject("contract").addProperty("ruleHash", "f".repeat(64));
            journal.updateState(saved); f.colony = LiveSettlement.open(context.getWorld().getServer(), f.file); f.colony.tick();
            var incompatible = f.own();
            context.assertTrue(!PersonalLearning.compatible(incompatible.contract()) && !f.colony.personalLearningEnabled(),
                    "Fixture did not preserve disabled incompatible state");
            var body = f.colony.residents().stream().filter(entity -> entity.residentId().equals(ID)).findFirst().orElseThrow();
            context.assertTrue(body.damage(context.getWorld().getDamageSources().generic(), 1000), "Real native lethal hit was not delivered");
            var terminal = f.own();
            context.assertTrue(terminal.status() == PersonalLearning.Status.DEAD && terminal.residual().equals(incompatible.residual())
                    && terminal.contract().equals(incompatible.contract()) && terminal.updates() == incompatible.updates()
                    && f.colony.applyPersonalLearningUpdate(ID, proposal) == PersonalLearning.ApplyStatus.DEAD,
                    "Native death failed to seal incompatible disabled parameters");
            context.assertTrue(person(WorldTransactionStore.open(f.file).state(), ID).get("personalLearning")
                    .equals(LivePersonalLearningJson.json(terminal)), "Terminal state was not durable inside native callback");
            f.reopen();
            context.assertTrue(terminal.equals(f.own()) && f.colony.residents().stream().noneMatch(entity -> entity.residentId().equals(ID))
                    && f.colony.applyPersonalLearningUpdate(ID, proposal) == PersonalLearning.ApplyStatus.DEAD,
                    "Disk open resurrected a dead private life or publication authority");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 240)
    public void deathInsidePaidHarvestKeepsWorldAfterStateAndSealsReceiptWithoutGradient(TestContext context) throws Exception {
        var f = new Fixture(context, "personal-paid-death", Kind.HARVEST, true); int[] phase = {0};
        run(context, f, () -> {
            if (phase[0] == 0) { f.colony.tick(); f.accept(f.berry); phase[0] = 1; return false; }
            if (phase[0] == 1) {
                try (var injected = new DeathDuringBlockWrite(f)) {
                    f.colony.tick();
                    if (!injected.triggered) return false;
                }
                phase[0] = 2;
            }
            var terminal = f.own(); var episode = f.memory().episodes().getLast();
            int produced = f.state().getAsJsonObject("produced").get(BERRY).getAsInt();
            context.assertTrue(terminal.status() == PersonalLearning.Status.DEAD && terminal.updates() == 0 && terminal.pending() != null
                    && terminal.residual().stream().allMatch(value -> value == 0) && episode.result().equals("COMPLETED")
                    && episode.after().cargo().get(BERRY) == produced && person(f.state(), ID).getAsJsonObject("cargo").get(BERRY).getAsInt() == produced
                    && context.getWorld().getBlockState(f.berry).get(SweetBerryBushBlock.AGE) == 1
                    && WorldTransactionStore.open(f.file).pending().isEmpty(),
                    "Terminal overlay overwrote paid resources/outcome or learned after death");
            var saved = person(WorldTransactionStore.open(f.file).state(), ID).get("personalLearning");
            context.assertTrue(saved.equals(LivePersonalLearningJson.json(terminal)), "Paid death receipt was not checkpointed");
            f.reopen();
            context.assertTrue(terminal.equals(f.own()) && f.colony.residents().stream().noneMatch(entity -> entity.residentId().equals(ID))
                    && person(f.state(), ID).getAsJsonObject("cargo").get(BERRY).getAsInt() == produced,
                    "Reopen duplicated the harvest or revived its dead owner");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_personal_learning", tickLimit = 240)
    public void disabledIncompatiblePendingIsExcludedBeforeBaseHistoryEvictsItsEpisode(TestContext context) throws Exception {
        var f = new Fixture(context, "personal-disabled-pending", Kind.WAIT, true);
        try {
            f.accept(null);
            context.assertTrue(f.colony.applyPersonalLearningUpdate(ID, PersonalLearning.propose(f.own(), f.memory()))
                    == PersonalLearning.ApplyStatus.APPLIED, "Fixture did not create its declared own update");
            f.accept(null); // A real accepted outcome remains eligible, but has not been trained.
            f.colony.setPaused(true); f.colony.close();
            var journal = WorldTransactionStore.open(f.file); var saved = journal.state();
            // Explicit compatibility fixture: a valid disabled historical state may retain a pending sample.
            // This is not evidence that an unknown rule was executed or learned these declared weights.
            saved.addProperty("personalLearningEnabled", false);
            var personal = person(saved, ID).getAsJsonObject("personalLearning");
            personal.getAsJsonObject("contract").addProperty("ruleHash", "f".repeat(64));
            personal.getAsJsonObject("pending").getAsJsonObject("receipt").getAsJsonObject("contract")
                    .addProperty("ruleHash", "f".repeat(64));
            dev.genesis.fabric.live.LiveSnapshotValidator.validate(saved);
            journal.updateState(saved);
            f.colony = LiveSettlement.open(context.getWorld().getServer(), f.file); f.colony.tick(); f.colony.setPaused(false);
            var retained = f.own(); var oldEpisode = f.memory().episodes().getLast();
            var other = f.colony.personalLearningState(OTHER).orElseThrow(); var economy = f.state();
            context.assertTrue(!f.colony.personalLearningEnabled() && !PersonalLearning.compatible(retained.contract())
                    && retained.pending() != null && retained.updates() == 1
                    && retained.residual().stream().anyMatch(value -> value != 0),
                    "Fixture lost its disabled incompatible pending evidence or declared nonzero parameters");

            var view = f.observe(null); var beforeRejected = f.state();
            var rejected = f.colony.submitAgent(ID, new Intent("unissued-fixture-token", view.nextSequence(), Kind.WAIT, null));
            context.assertTrue(!rejected.accepted() && beforeRejected.equals(f.state()) && retained.equals(f.own()),
                    "Rejected base action consumed disabled learning eligibility");
            view = f.observe(null); var retry = new Intent(view.token(), view.nextSequence(), Kind.WAIT, null);
            boolean failed = false; var beforeFailed = f.state();
            try (var ignored = new JournalWriteFailure(f)) {
                try { f.colony.submitAgent(ID, retry); } catch (IOException expected) { failed = true; }
            }
            context.assertTrue(failed && retained.equals(f.own()) && beforeFailed.equals(f.state())
                    && beforeFailed.equals(WorldTransactionStore.open(f.file).state()),
                    "Failed base acceptance persisted half a skip or changed the retained receipt");

            int[] accepted = {0}; long[] last = {Long.MIN_VALUE}; PersonalLearning.State[] excluded = {null};
            run(context, f, () -> {
                f.colony.tick(); long now = context.getWorld().getTime();
                if (last[0] != Long.MIN_VALUE && now - last[0] < 6) return false;
                var observation = f.observe(null);
                var submitted = f.colony.submitAgent(ID, new Intent(observation.token(), observation.nextSequence(), Kind.WAIT, null));
                context.assertTrue(submitted.accepted(), "Disabled base action failed before/after bounded episode eviction: " + submitted);
                accepted[0]++; last[0] = now;
                if (accepted[0] == 1) {
                    excluded[0] = f.own();
                    context.assertTrue(excluded[0].pending() == null && excluded[0].lastResolvedSequence() == oldEpisode.sequence()
                            && excluded[0].revision() == retained.revision() + 1 && excluded[0].updates() == retained.updates()
                            && excluded[0].contract().equals(retained.contract()) && excluded[0].residual().equals(retained.residual())
                            && f.memory().episodes().stream().anyMatch(oldEpisode::equals),
                            "First accepted base action changed parameters/physical evidence instead of excluding only eligibility");
                    context.assertTrue(f.state().getAsJsonArray("history").asList().stream()
                            .anyMatch(entry -> entry.getAsString().contains("LEARNING_DISABLED sequence=" + oldEpisode.sequence())),
                            "The restored disabled sample was excluded without its intervention provenance");
                }
                context.assertTrue(excluded[0].equals(f.own()) && other.equals(f.colony.personalLearningState(OTHER).orElseThrow()),
                        "Later disabled base actions changed private parameters or another owner");
                if (accepted[0] <= AgentExperience.MAX_EPISODES) return false;
                var memory = f.memory();
                context.assertTrue(memory.episodes().size() == AgentExperience.MAX_EPISODES
                        && memory.episodes().stream().noneMatch(entry -> entry.sequence() == oldEpisode.sequence()),
                        "Fixture did not really exceed bounded history and evict the original episode");
                for (String key : List.of("initialItems", "produced", "consumed", "crafted", "imported", "exported"))
                    context.assertTrue(economy.get(key).equals(f.state().get(key)), "Disabled sample exclusion changed economic ledger " + key);
                for (String owner : List.of(ID, OTHER)) for (String key : List.of("cargo", "tools"))
                    context.assertTrue(person(economy, owner).get(key).equals(person(f.state(), owner).get(key)),
                            "Disabled sample exclusion changed a real carried resource/tool");
                f.reopen();
                context.assertTrue(excluded[0].equals(f.own()) && memory.equals(f.memory()) && !f.colony.personalLearningEnabled()
                        && !PersonalLearning.compatible(f.own().contract()) && WorldTransactionStore.open(f.file).pending().isEmpty(),
                        "Disk reopen reset incompatible parameters, replayed eligibility or lost accepted base history");
                return true;
            });
        } catch (Exception failure) { f.failed(failure); throw failure; }
        catch (Error failure) { f.failed(failure); throw failure; }
    }

    private static CandidatePolicy policy(Kind kind) {
        double[] weights = new double[CandidatePolicy.FEATURES.size()];
        int bias = CandidatePolicy.FEATURES.indexOf(kind.name().toLowerCase(Locale.ROOT) + ".bias");
        if (bias < 0) throw new IllegalArgumentException("No fixture action feature");
        weights[bias] = 2; return CandidatePolicy.fromWeights(weights);
    }
    private static Position position(BlockPos p) { return new Position(p.getX(), p.getY(), p.getZ()); }
    private static JsonObject person(JsonObject state, String id) {
        for (var value : state.getAsJsonArray("residents")) if (value.getAsJsonObject().get("id").getAsString().equals(id)) return value.getAsJsonObject();
        throw new IllegalArgumentException("Missing fixture resident");
    }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, Tick action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { f.close(); done[0] = true; context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(230, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new AssertionError("Personal native persistence test exceeded 230 ticks: " + f.colony.status());
            f.failed(failure); throw failure;
        });
    }

    private static final class JournalWriteFailure implements AutoCloseable {
        final Object store, original; final Field path;
        JournalWriteFailure(Fixture f) throws Exception {
            var field = LiveSettlement.class.getDeclaredField("store"); field.setAccessible(true); store = field.get(f.colony);
            path = WorldTransactionStore.class.getDeclaredField("path"); path.setAccessible(true); original = path.get(store);
            var blocker = f.file.resolveSibling(f.file.getFileName() + ".failure-" + UUID.randomUUID());
            Files.writeString(blocker, "Retained fixture: a regular file cannot be a journal parent.\n");
            path.set(store, blocker.resolve("unwritable.json"));
        }
        @Override public void close() throws IllegalAccessException { path.set(store, original); }
    }

    private static final class DeathDuringBlockWrite implements AutoCloseable {
        final Fixture f; final Field field; final WorldTransactionStore.WorldAccess original; boolean triggered;
        DeathDuringBlockWrite(Fixture f) throws Exception {
            this.f = f; field = LiveSettlement.class.getDeclaredField("access"); field.setAccessible(true);
            original = (WorldTransactionStore.WorldAccess) field.get(f.colony);
            field.set(f.colony, new WorldTransactionStore.WorldAccess() {
                @Override public String read(String key) throws IOException { return original.read(key); }
                @Override public void write(String key, String value) throws IOException {
                    original.write(key, value);
                    if (!triggered && key.startsWith("block/")) {
                        triggered = true;
                        var entity = f.colony.residents().stream().filter(body -> body.residentId().equals(ID)).findFirst().orElseThrow();
                        f.context.assertTrue(entity.damage(f.context.getWorld().getDamageSources().generic(), 1000), "Injected native WAL-boundary death failed");
                    }
                }
                @Override public void flush() throws IOException { original.flush(); }
            });
        }
        @Override public void close() throws IllegalAccessException { field.set(f.colony, original); }
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel, start, berry; final Path file;
        final CandidatePolicy base; final PersonalPolicyAdapter adapter; final Kind kind;
        LiveSettlement colony; boolean closed;
        Fixture(TestContext context, String name, Kind kind, boolean enable) throws IOException {
            this.context = context; this.kind = kind; base = policy(kind); adapter = new PersonalPolicyAdapter(base);
            barrel = SettlementFixture.prepare(context); start = barrel.south(3); berry = start.east(2);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            context.getWorld().setBlockState(berry, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 2, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", adapter.contract().controllerId());
                for (int i = 0; i < 2; i++) {
                    var pos = start.south(i * 3);
                    colony.residents().get(i).refreshPositionAndAngles(pos.getX() + .5, pos.getY(), pos.getZ() + .5, 0, 0);
                }
                if (enable) colony.configurePersonalLearning(true, base);
                colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        JsonObject state() { return colony.snapshot(); }
        PersonalLearning.State own() { return colony.personalLearningState(ID).orElseThrow(); }
        AgentExperience.State memory() {
            var state = state(); var owner = person(state, ID);
            return LiveAgentExperienceJson.read(owner.getAsJsonObject("agentExperience"), ID, state.get("tick").getAsLong(), owner.get("agentSequence").getAsLong());
        }
        Observation observe(BlockPos target) { return colony.observeAgent(ID, target == null ? List.of() : List.of(position(target))); }
        PersonalPolicyAdapter.Selection select(BlockPos target) { return adapter.select(observe(target), own()); }
        void accept(BlockPos target) throws IOException {
            var selected = select(target);
            context.assertTrue(selected.decision().intent().kind() == kind, "Explicit fixture policy selected an unexpected action");
            var accepted = colony.submitPersonalAgent(ID, selected.decision().intent(), selected.receipt());
            context.assertTrue(accepted.accepted(), "Exact personal action was rejected: " + accepted);
        }
        void reopen() throws IOException {
            colony.close(); colony = LiveSettlement.open(context.getWorld().getServer(), file);
            long tick = state().get("tick").getAsLong(); colony.tick();
            context.assertTrue(state().get("paused").getAsBoolean() && state().get("tick").getAsLong() == tick,
                    "Paused reopen advanced the physical clock");
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (!closed) { closed = true; colony.close(); } }
    }
}
