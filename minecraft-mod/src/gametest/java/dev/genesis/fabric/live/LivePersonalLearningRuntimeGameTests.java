package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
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
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/** Real native jobs and owned threads with explicit fixture weights, NOT learned-model quality/survival evidence. */
public final class LivePersonalLearningRuntimeGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_runtime", tickLimit = 240)
    public void actualOwnOutcomesUseOneWorkerAndPreserveOtherOwnersUntilTheirOwnCompletion(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "personal-worker-isolation", 2, true);
        AtomicReference<String> thread = new AtomicReference<>(); AtomicBoolean wrongThread = new AtomicBoolean();
        var adapter = new PersonalPolicyAdapter(f.model);
        f.attach((view, state) -> {
            checkWorker(thread, wrongThread); return adapter.select(view, state);
        }, (state, memory) -> {
            checkWorker(thread, wrongThread); return PersonalLearning.propose(state, memory);
        }, System::nanoTime);
        long start = context.getWorld().getTime(); boolean[] sawIsolation = {false};
        String originalModel = f.model.encode();
        run(context, f, 220, () -> {
            f.pump();
            var a = f.own(f.first);
            var b = f.own(f.second);
            if (a.updates() == 1 && b.updates() == 0) {
                sawIsolation[0] = true;
                context.assertTrue(b.residual().stream().allMatch(value -> value == 0), "Another owner's outcome changed this private vector");
            }
            context.assertTrue(f.runtime.diagnostics().get("dispatched").getAsLong() <= (context.getWorld().getTime() - start) / 5 + 1
                    && f.runtime.diagnostics().get("queueSize").getAsInt() <= 1, "Combined SELECT/LEARN scheduler exceeded its work budget");
            if (a.updates() < 1 || b.updates() < 1) return false;
            context.assertTrue(sawIsolation[0] && !wrongThread.get() && thread.get().startsWith("genesis-local-agent-"),
                    "Private updates were not isolated or did not share the one owned worker");
            context.assertTrue(a.residual().stream().anyMatch(value -> value != 0) && b.residual().stream().anyMatch(value -> value != 0)
                    && originalModel.equals(f.model.encode()), "Actual completed outcomes did not change only the private vectors");
            JsonObject trace = f.runtime.learningDiagnostics();
            context.assertTrue(trace.get("learningApplied").getAsLong() >= 2 && trace.get("personalAccepted").getAsLong() >= 2
                    && trace.getAsJsonArray("events").asList().stream().anyMatch(entry -> {
                        var event = entry.getAsJsonObject();
                        return event.get("event").getAsString().equals("APPLIED") && event.get("updateHash").getAsString().matches("[0-9a-f]{64}")
                                && event.get("receiptHash").getAsString().matches("[0-9a-f]{64}") && event.has("resultStateHash");
                    }), "Adapted decisions/updates lost their separate bounded provenance");
            var copy = f.runtime.learningDiagnostics(); copy.getAsJsonArray("events").remove(0);
            context.assertTrue(copy.getAsJsonArray("events").size() + 1 == f.runtime.learningDiagnostics().getAsJsonArray("events").size(),
                    "Diagnostics exposed mutable internal audit state");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_runtime", tickLimit = 260)
    public void pausedPendingOutcomeResumesFromDiskExactlyOnceBeforeAnotherSelection(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "personal-worker-reopen", 1);
        var adapter = new PersonalPolicyAdapter(f.model); CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean started = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = release::countDown;
        f.attach(adapter::select, (state, memory) -> {
            started.set(true);
            try { release.await(3, TimeUnit.SECONDS); return PersonalLearning.propose(state, memory); }
            catch (InterruptedException expected) { Thread.currentThread().interrupt(); throw new CancellationException("Paused learning"); }
            finally { exited.set(true); }
        }, System::nanoTime);
        int[] phase = {0}; PersonalLearning.State[] saved = {null}, learned = {null};
        run(context, f, 240, () -> {
            if (phase[0] == 0) {
                f.pump(); if (!started.get()) return false;
                f.colony.setPaused(true); f.runtime.suspend(); saved[0] = f.own(f.first);
                context.assertTrue(saved[0].pending() != null && saved[0].updates() == 0, "Pause lost pending outcome or invented a gradient");
                phase[0] = 1;
            } else if (phase[0] == 1) {
                f.runtime.tick(); if (!exited.get() || !f.runtime.computationExited()) return false;
                f.runtime.close(); phase[0] = 2;
            } else if (phase[0] == 2) {
                if (!f.runtime.workerTerminated()) return false;
                f.reopenPaused();
                context.assertTrue(saved[0].equals(f.own(f.first)), "Disk reopen changed the exact accepted receipt/vector");
                f.attachDefault(); phase[0] = 3;
            } else if (phase[0] == 3) {
                f.pump(); if (f.own(f.first).updates() == 0) return false;
                f.colony.setPaused(true); f.runtime.suspend(); learned[0] = f.own(f.first);
                context.assertTrue(learned[0].updates() == 1 && learned[0].pending() == null
                        && learned[0].lastResolvedSequence() == saved[0].pending().receipt().sequence()
                        && f.runtime.learningDiagnostics().get("personalSelections").getAsLong() == 0,
                        "Reopen selected new work before consuming the exact pending outcome once");
                f.runtime.close(); phase[0] = 4;
            } else {
                if (!f.runtime.workerTerminated()) return false;
                f.reopenPaused();
                context.assertTrue(learned[0].equals(f.own(f.first)), "Second paused disk reopen replayed a consumed gradient");
                return true;
            }
            return false;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_runtime", tickLimit = 240)
    public void nativeDeathInterruptsLearningAndSurvivorContinuesOnTheSameWorker(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "personal-worker-death", 2);
        var adapter = new PersonalPolicyAdapter(f.model); CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean started = new AtomicBoolean(), interrupted = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = release::countDown;
        f.attach(adapter::select, (state, memory) -> {
            if (!state.ownerId().equals(f.first)) return PersonalLearning.propose(state, memory);
            started.set(true);
            try { release.await(3, TimeUnit.SECONDS); return PersonalLearning.propose(state, memory); }
            catch (InterruptedException expected) { interrupted.set(true); Thread.currentThread().interrupt(); throw new CancellationException("Native death"); }
            finally { exited.set(true); }
        }, System::nanoTime);
        boolean[] killed = {false};
        run(context, f, 220, () -> {
            f.pump();
            if (!killed[0] && started.get()) {
                context.assertTrue(f.entity(f.first).damage(context.getWorld().getDamageSources().generic(), 1000), "Native lethal damage failed");
                killed[0] = true;
            }
            if (!killed[0] || !exited.get() || f.own(f.second).updates() == 0) return false;
            var terminal = f.own(f.first);
            context.assertTrue(interrupted.get() && terminal.status() == PersonalLearning.Status.DEAD && terminal.updates() == 0
                    && terminal.residual().stream().allMatch(value -> value == 0) && !f.colony.agentResidentIds().contains(f.first),
                    "Dead life learned, revived, or retained running owned computation");
            context.assertTrue(f.runtime.learningDiagnostics().get("learningApplied").getAsLong() >= 1, "Survivor lost access to the shared bounded worker");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_runtime", tickLimit = 200)
    public void timedOutLearningCannotPublishOrCreateReplacementWorkBeforeActualExit(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "personal-worker-timeout", 1);
        var adapter = new PersonalPolicyAdapter(f.model); AtomicLong clock = new AtomicLong();
        AtomicBoolean started = new AtomicBoolean(), release = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = () -> release.set(true);
        f.attach(adapter::select, (state, memory) -> {
            started.set(true);
            try { boundedUncooperativeWait(release); return PersonalLearning.propose(state, memory); }
            finally { exited.set(true); }
        }, clock::get);
        boolean[] stopped = {false}; long[] dispatched = {0};
        run(context, f, 180, () -> {
            f.colony.tick();
            if (!stopped[0]) {
                f.runtime.tick(); if (!started.get()) return false;
                dispatched[0] = f.runtime.diagnostics().get("dispatched").getAsLong();
                clock.set(LiveLocalAgentRuntime.DECISION_TIMEOUT_NANOS + 1);
                try { f.runtime.tick(); throw new IllegalStateException("Overdue learning did not stop"); }
                catch (IOException expected) { }
                context.assertTrue(f.runtime.closed() && !f.runtime.computationExited(), "Cancelled Future was falsely reported as learning exit");
                stopped[0] = true; return false;
            }
            f.runtime.tick();
            context.assertTrue(f.own(f.first).updates() == 0 && f.own(f.first).pending() != null
                    && f.runtime.diagnostics().get("dispatched").getAsLong() == dispatched[0], "Late learning published or spawned replacement work");
            release.set(true);
            return exited.get() && f.runtime.computationExited() && f.runtime.workerTerminated();
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_runtime", tickLimit = 240)
    public void disableSkipsEligibilityAndLateLearningCannotAlterRetainedState(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "personal-worker-disable", 1);
        var adapter = new PersonalPolicyAdapter(f.model);
        AtomicBoolean started = new AtomicBoolean(), release = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = () -> release.set(true);
        f.attach(adapter::select, (state, memory) -> {
            started.set(true);
            try { boundedUncooperativeWait(release); return PersonalLearning.propose(state, memory); }
            finally { exited.set(true); }
        }, System::nanoTime);
        PersonalLearning.State[] disabled = {null}; long[] accepted = {0};
        run(context, f, 220, () -> {
            if (disabled[0] == null) {
                f.pump(); if (!started.get()) return false;
                f.colony.setPaused(true); f.colony.configurePersonalLearning(false, f.model);
                disabled[0] = f.own(f.first); accepted[0] = f.runtime.diagnostics().get("accepted").getAsLong();
                context.assertTrue(disabled[0].pending() == null && disabled[0].updates() == 0, "Disable did not resolve eligibility without a gradient");
                f.colony.setPaused(false); release.set(true); return false;
            }
            f.pump();
            context.assertTrue(disabled[0].equals(f.own(f.first)), "Old enabled worker changed disabled retained weights/metadata");
            if (!exited.get() || f.runtime.diagnostics().get("accepted").getAsLong() <= accepted[0]) return false;
            context.assertTrue(f.runtime.learningDiagnostics().get("learningApplied").getAsLong() == 0
                    && f.runtime.learningDiagnostics().get("lastDecisionMode").getAsString().equals("BASE"),
                    "Disabled mode learned or mislabeled its ordinary base decision");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_runtime", tickLimit = 180)
    public void enabledIncompatibleSavedContractFailsClosedWithoutResetOrBaseFallback(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "personal-worker-incompatible", 1);
        String preserved;
        try {
            f.colony.close();
            var store = WorldTransactionStore.open(f.file); var saved = store.state();
            for (var resident : saved.getAsJsonArray("residents")) resident.getAsJsonObject().getAsJsonObject("personalLearning")
                    .getAsJsonObject("contract").addProperty("ruleHash", "f".repeat(64));
            store.updateState(saved); f.colony = LiveSettlement.open(context.getWorld().getServer(), f.file); f.colony.tick();
            preserved = f.own(f.first).sha256();
            f.attachDefault();
        } catch (IOException | RuntimeException | Error failure) { f.failed(failure); throw failure; }
        run(context, f, 160, () -> {
            f.colony.tick(); if (!f.colony.agentDispatchAvailable()) return false;
            try { f.runtime.tick(); throw new IllegalStateException("Incompatible private contract silently continued"); }
            catch (IOException expected) { }
            context.assertTrue(f.runtime.closed() && f.own(f.first).sha256().equals(preserved)
                    && f.runtime.diagnostics().get("dispatched").getAsLong() == 0
                    && f.runtime.diagnostics().get("accepted").getAsLong() == 0,
                    "Incompatible state was reset, used or bypassed through base-only fallback");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_runtime", tickLimit = 220)
    public void unchangedOperatorSettingStillRevokesSelectionWithoutPendingReceipt(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "personal-worker-noop-barrier", 1);
        var adapter = new PersonalPolicyAdapter(f.model);
        AtomicBoolean started = new AtomicBoolean(), release = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = () -> release.set(true);
        f.attach((view, state) -> {
            started.set(true);
            try { boundedUncooperativeWait(release); return adapter.select(view, state); }
            finally { exited.set(true); }
        }, PersonalLearning::propose, System::nanoTime);
        boolean[] requested = {false}; PersonalLearning.State initial = f.own(f.first); long[] generation = {0};
        run(context, f, 200, () -> {
            if (!requested[0]) {
                f.pump(); if (!started.get()) return false;
                context.assertTrue(f.own(f.first).pending() == null, "Fixture accidentally accepted a receipt before the operator barrier");
                f.colony.setPaused(true); generation[0] = f.runtime.diagnostics().get("generation").getAsLong();
                try { f.runtime.configurePersonalLearning(true); throw new AssertionError("Configuration claimed an uncooperative worker had exited"); }
                catch (IllegalStateException expected) { }
                context.assertTrue(f.runtime.diagnostics().get("generation").getAsLong() > generation[0] && !f.runtime.computationExited(),
                        "No-op configuration failed to revoke its old computation generation");
                requested[0] = true; release.set(true); return false;
            }
            f.runtime.tick(); if (!exited.get() || !f.runtime.computationExited()) return false;
            f.runtime.configurePersonalLearning(true);
            context.assertTrue(initial.equals(f.own(f.first)) && f.runtime.diagnostics().get("accepted").getAsLong() == 0
                    && f.runtime.verifiedBasePolicy().sha256().equals(f.model.sha256()),
                    "Retried no-op configuration reset state or published pre-barrier selection");
            return true;
        });
    }

    private static void checkWorker(AtomicReference<String> name, AtomicBoolean wrong) {
        String current = Thread.currentThread().getName(); name.compareAndSet(null, current);
        if (!name.get().equals(current) || !current.startsWith("genesis-local-agent-")) wrong.set(true);
    }
    private static void boundedUncooperativeWait(AtomicBoolean release) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!release.get() && System.nanoTime() < deadline) {
            try { Thread.sleep(2); } catch (InterruptedException deliberatelyIgnored) { }
        }
    }
    @FunctionalInterface private interface Step { boolean tick() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Step action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.tick()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception | Error failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return;
            done[0] = true; var error = new IllegalStateException("Personal runtime fixture timed out: " + (f.runtime == null ? "no runtime" : f.runtime.status()));
            f.failed(error); throw error;
        });
    }
    private static final class Fixture implements AutoCloseable {
        final TestContext context; final Path file; final AgentPolicy model; final String first, second;
        LiveSettlement colony; LiveLocalAgentRuntime runtime; Runnable cleanup = () -> { }; boolean closed;
        Fixture(TestContext context, String name, int population) throws IOException {
            this(context, name, population, false);
        }
        Fixture(TestContext context, String name, int population, boolean secondVersion) throws IOException {
            this.context = context;
            var features = secondVersion ? CandidatePolicyV2.FEATURES : CandidatePolicy.FEATURES;
            double[] weights = new double[features.size()]; weights[features.indexOf("wait.bias")] = 2;
            model = secondVersion ? CandidatePolicyV2.fromWeights(weights) : CandidatePolicy.fromWeights(weights);
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
            BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24)); context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, population, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
                first = colony.agentResidentIds().getFirst(); second = population > 1 ? colony.agentResidentIds().get(1) : "";
                int offset = 0;
                for (var resident : colony.residents()) {
                    var start = barrel.south(3 + offset++ * 3);
                    resident.refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0);
                }
                colony.configurePersonalLearning(true, model);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        void attachDefault() throws IOException { runtime = new LiveLocalAgentRuntime(colony, model); colony.setPaused(false); }
        void attach(LiveLocalAgentRuntime.PersonalInference selector, LiveLocalAgentRuntime.Learning learner, LongSupplier clock) throws IOException {
            runtime = new LiveLocalAgentRuntime(colony, model, selector, learner, clock); colony.setPaused(false);
        }
        PersonalLearning.State own(String id) { return colony.personalLearningState(id).orElseThrow(); }
        LiveResident entity(String id) { return colony.residents().stream().filter(body -> body.residentId().equals(id)).findFirst().orElseThrow(); }
        void pump() throws IOException { colony.tick(); runtime.tick(); }
        void reopenPaused() throws IOException {
            colony.close(); colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.tick();
            context.assertTrue(colony.agentPaused(), "Reopened fixture must remain paused");
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); } }
        @Override public void close() throws IOException {
            if (closed) return; closed = true; cleanup.run(); if (runtime != null) runtime.close(); colony.close();
        }
    }
}
