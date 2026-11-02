package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.CandidatePolicyV4;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Real native async SELECT/LEARN integration. Hand-weighted fixtures are not trained-policy quality evidence. */
public final class LiveCarriedFoodRuntimeGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement", BERRY = "minecraft:sweet_berries";

    @GameTest(templateName = TEMPLATE, batchId = "genesis_carried_food_runtime", tickLimit = 260)
    public void actualV4MealsAndPrivateUpdatesShareOneWorkerAndKeepOwnersSeparate(TestContext context) throws Exception {
        var f = new Fixture(context, "v4-worker-meals", 2); var adapter = new PersonalPolicyAdapter(f.model);
        AtomicReference<String> worker = new AtomicReference<>(); AtomicBoolean wrong = new AtomicBoolean();
        f.attach((view, own) -> { checkWorker(worker, wrong); return adapter.select(view, own); },
                (own, memory) -> { checkWorker(worker, wrong); return PersonalLearning.propose(own, memory); });
        boolean[] sawIsolation = {false}; String frozenModel = f.model.encode();
        run(context, f, 240, () -> {
            f.pump(); var first = f.own(f.first); var second = f.own(f.second);
            if (first.updates() == 1 && second.updates() == 0) {
                sawIsolation[0] = true;
                context.assertTrue(second.residual().stream().allMatch(value -> value == 0), "Another owner changed a private vector before its own outcome");
            }
            context.assertTrue(f.runtime.diagnostics().get("queueSize").getAsInt() <= 1, "V4 overflowed the shared one-request queue");
            if (first.updates() < 1 || second.updates() < 1) return false;
            context.assertTrue(sawIsolation[0] && !wrong.get() && worker.get() != null && worker.get().startsWith("genesis-local-agent-"),
                    "V4 selection/learning escaped the one owned worker or lost owner isolation");
            context.assertTrue(first.contract().featureCount() == 320 && second.contract().featureCount() == 320
                            && first.residual().stream().anyMatch(value -> value != 0) && second.residual().stream().anyMatch(value -> value != 0)
                            && frozenModel.equals(f.model.encode()), "Actual paid meals did not update only their 320-value private vectors");
            for (String id : List.of(f.first, f.second)) {
                var person = f.person(id); var episodes = person.getAsJsonObject("agentExperience").getAsJsonArray("episodes");
                context.assertTrue(episodes.asList().stream().anyMatch(entry -> {
                    var episode = entry.getAsJsonObject(); return episode.getAsJsonObject("action").get("kind").getAsString().equals("EAT_CARRIED")
                            && episode.get("result").getAsString().equals("COMPLETED");
                }), "Runtime never completed the own-food action for " + id);
                context.assertTrue(count(person, "cargo", BERRY) == 0 && person.get("hunger").getAsDouble() >= 35
                        && person.get("hunger").getAsDouble() < 36, "Runtime meal has wrong item payment or hunger effect");
            }
            context.assertTrue(count(f.colony.snapshot(), "consumed", BERRY) == 2 && f.runtime.learningDiagnostics().get("learningApplied").getAsLong() >= 2,
                    "Two independent paid meals did not produce their own physical/private outcomes");
            f.balance(); return true;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_carried_food_runtime", tickLimit = 280)
    public void pendingV4MealLearningSurvivesPauseAndDiskReopenExactlyOnce(TestContext context) throws Exception {
        var f = new Fixture(context, "v4-worker-meal-reopen", 1); var adapter = new PersonalPolicyAdapter(f.model);
        CountDownLatch release = new CountDownLatch(1); AtomicBoolean started = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = release::countDown;
        f.attach(adapter::select, (own, memory) -> {
            started.set(true);
            try { release.await(3, TimeUnit.SECONDS); return PersonalLearning.propose(own, memory); }
            catch (InterruptedException expected) { Thread.currentThread().interrupt(); throw new CancellationException("Paused V4 meal learning"); }
            finally { exited.set(true); }
        });
        int[] phase = {0}; PersonalLearning.State[] saved = {null}, learned = {null};
        run(context, f, 260, () -> {
            if (phase[0] == 0) {
                f.pump(); if (!started.get()) return false;
                f.colony.setPaused(true); f.runtime.suspend(); saved[0] = f.own(f.first);
                context.assertTrue(saved[0].updates() == 0 && saved[0].pending() != null
                                && saved[0].pending().receipt().action().kind().name().equals("EAT_CARRIED")
                                && count(f.colony.snapshot(), "consumed", BERRY) == 1 && count(f.person(f.first), "cargo", BERRY) == 0,
                        "Pause lost the real paid meal/receipt or invented its private update"); phase[0] = 1;
            } else if (phase[0] == 1) {
                f.runtime.tick(); if (!exited.get() || !f.runtime.computationExited()) return false;
                f.runtime.close(); phase[0] = 2;
            } else if (phase[0] == 2) {
                if (!f.runtime.workerTerminated()) return false;
                f.reopenPaused(); context.assertTrue(saved[0].equals(f.own(f.first)), "Disk reopen changed the exact320-value pending meal state");
                // Use the public production constructor on the restored physical outcome.
                f.attachDefault(); phase[0] = 3;
            } else if (phase[0] == 3) {
                f.pump(); if (f.own(f.first).updates() == 0) return false;
                f.colony.setPaused(true); f.runtime.suspend(); learned[0] = f.own(f.first);
                context.assertTrue(learned[0].updates() == 1 && learned[0].pending() == null
                                && learned[0].lastResolvedSequence() == saved[0].pending().receipt().sequence()
                                && f.person(f.first).get("agentSequence").getAsLong() == saved[0].pending().receipt().sequence(),
                        "Restored runtime selected/accepted another action before resolving the exact paid meal once");
                f.runtime.close(); phase[0] = 4;
            } else {
                if (!f.runtime.workerTerminated()) return false;
                f.reopenPaused(); context.assertTrue(learned[0].equals(f.own(f.first)) && count(f.colony.snapshot(), "consumed", BERRY) == 1
                        && count(f.person(f.first), "cargo", BERRY) == 0, "Second disk reopen replayed the private update or food effect");
                f.balance(); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_carried_food_runtime", tickLimit = 260)
    public void deathRevokesPendingV4SelectionWhileSurvivorEatsAndLearnsOnSameWorker(TestContext context) throws Exception {
        var f = new Fixture(context, "v4-worker-meal-death", 2); var adapter = new PersonalPolicyAdapter(f.model);
        CountDownLatch release = new CountDownLatch(1); AtomicBoolean started = new AtomicBoolean(), interrupted = new AtomicBoolean(), exited = new AtomicBoolean();
        AtomicReference<String> worker = new AtomicReference<>(); AtomicBoolean wrong = new AtomicBoolean(); f.cleanup = release::countDown;
        f.attach((view, own) -> {
            checkWorker(worker, wrong);
            if (!view.residentId().equals(f.first)) return adapter.select(view, own);
            started.set(true);
            try { release.await(3, TimeUnit.SECONDS); return adapter.select(view, own); }
            catch (InterruptedException expected) { interrupted.set(true); Thread.currentThread().interrupt(); throw new CancellationException("Native death before V4 selection publication"); }
            finally { exited.set(true); }
        }, (own, memory) -> { checkWorker(worker, wrong); return PersonalLearning.propose(own, memory); });
        boolean[] killed = {false};
        run(context, f, 240, () -> {
            f.pump();
            if (!killed[0] && started.get()) {
                context.assertTrue(f.colony.residents().stream().filter(body -> body.residentId().equals(f.first)).findFirst().orElseThrow()
                        .damage(context.getWorld().getDamageSources().generic(), 1000), "Native death did not revoke V4 selection"); killed[0] = true;
            }
            if (!killed[0] || !exited.get() || f.own(f.second).updates() == 0) return false;
            var dead = f.own(f.first);
            context.assertTrue(interrupted.get() && !wrong.get() && worker.get().startsWith("genesis-local-agent-")
                            && dead.status() == PersonalLearning.Status.DEAD && dead.updates() == 0 && dead.pending() == null
                            && f.person(f.first).get("agentSequence").getAsLong() == 0 && count(f.person(f.first), "cargo", BERRY) == 1
                            && count(f.person(f.second), "cargo", BERRY) == 0 && count(f.colony.snapshot(), "consumed", BERRY) == 1,
                    "Late V4 selection spent dead cargo, learned for the deceased, or blocked the survivor");
            f.balance(); return true;
        });
    }

    private static int count(JsonObject state, String field, String item) { var values = state.getAsJsonObject(field); return values.has(item) ? values.get(item).getAsInt() : 0; }
    private static void checkWorker(AtomicReference<String> expected, AtomicBoolean wrong) {
        String name = Thread.currentThread().getName(); expected.compareAndSet(null, name);
        if (!name.equals(expected.get()) || !name.startsWith("genesis-local-agent-")) wrong.set(true);
    }
    @FunctionalInterface private interface Step { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Step action) {
        boolean[] done = {false}; context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> { if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("V4 async own-food fixture timed out: " + f.colony.status()); f.failed(failure); throw failure; });
    }
    private static final class Fixture implements AutoCloseable {
        final TestContext context; final Path file; final CandidatePolicyV4 model; final String first, second; final int population;
        LiveSettlement colony; LiveLocalAgentRuntime runtime; Runnable cleanup = () -> { }; boolean closed;
        Fixture(TestContext context, String name, int population) throws IOException {
            this.context = context; this.population = population; double[] weights = new double[CandidatePolicyV4.FEATURES.size()];
            weights[CandidatePolicyV4.FEATURES.indexOf("v4.eat_carried.bias")] = 1; model = CandidatePolicyV4.fromWeights(weights);
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
            var barrel = context.getAbsolutePos(new BlockPos(24, 1, 24)); context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest"); Files.createDirectories(directory);
            file = directory.resolve(name + "-" + UUID.randomUUID() + ".json"); colony = LiveSettlement.create(context.getWorld(), barrel, population, file);
            colony.setPaused(true); colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model)); colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
            first = colony.agentResidentIds().getFirst(); second = population > 1 ? colony.agentResidentIds().get(1) : "";
            int index = 0; for (var body : colony.residents()) { var start = barrel.south(3 + index++ * 3);
                body.refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0); }
            colony.close(); var journal = WorldTransactionStore.open(file); var state = journal.state();
            state.getAsJsonObject("initialItems").addProperty(BERRY, population);
            for (var entry : state.getAsJsonArray("residents")) { var person = entry.getAsJsonObject();
                person.addProperty("hunger", 70); person.addProperty("thirst", 0); person.addProperty("fatigue", 0);
                person.getAsJsonObject("cargo").addProperty(BERRY, 1); }
            journal.updateState(state); colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.tick();
            colony.configurePersonalLearning(true, model);
        }
        void attachDefault() throws IOException { runtime = new LiveLocalAgentRuntime(colony, model); colony.setPaused(false); }
        void attach(LiveLocalAgentRuntime.PersonalInference selector, LiveLocalAgentRuntime.Learning learning) throws IOException {
            runtime = new LiveLocalAgentRuntime(colony, model, selector, learning, System::nanoTime); colony.setPaused(false);
        }
        void pump() throws IOException { colony.tick(); runtime.tick(); }
        PersonalLearning.State own(String id) { return colony.personalLearningState(id).orElseThrow(); }
        JsonObject person(String id) { return colony.snapshot().getAsJsonArray("residents").asList().stream().map(entry -> entry.getAsJsonObject())
                .filter(value -> value.get("id").getAsString().equals(id)).findFirst().orElseThrow(); }
        void balance() { var state = colony.snapshot(); int retained = 0;
            for (var entry : state.getAsJsonArray("residents")) retained += count(entry.getAsJsonObject(), "cargo", BERRY);
            context.assertTrue(count(state, "initialItems", BERRY) == population && count(state, "consumed", BERRY) + retained == population
                    && count(state, "produced", BERRY) == 0 && count(state, "imported", BERRY) == 0 && count(state, "exported", BERRY) == 0,
                    "Async fixture created or lost berries across living and deceased owners"); }
        void reopenPaused() throws IOException { colony.close(); colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.tick();
            context.assertTrue(colony.agentPaused(), "Disk reopen unexpectedly resumed the shared worker"); }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (closed) return; closed = true; cleanup.run(); if (runtime != null) runtime.close(); colony.close(); }
    }
}
