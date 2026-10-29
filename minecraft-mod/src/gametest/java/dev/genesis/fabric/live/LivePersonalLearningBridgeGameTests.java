package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Direct real command-handler tests, not a GUI trial or proof that private calibration improves behaviour. */
public final class LivePersonalLearningBridgeGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement", ID = "resident-1";

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_bridge", tickLimit = 100)
    public void explicitPausedCommandsUseAttachedPolicyAndRetainExistingPrivateState(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-command-opt-in", true)) {
            context.assertTrue(!f.colony.personalLearningEnabled() && f.colony.personalLearningState(ID).isEmpty(), "Controller attachment implicitly enabled learning");
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, true) == 1 && f.colony.agentPaused(), "Explicit verified opt-in did not remain paused");
            var initial = f.colony.personalLearningState(ID).orElseThrow();
            context.assertTrue(initial.contract().equals(PersonalLearning.contractFor(f.model)) && initial.updates() == 0
                    && initial.pending() == null && initial.residual().stream().allMatch(value -> value == 0), "Command reset/reinterpreted the base or invented old learning");
            String status = f.bridge.personalLearningStatus(context.getWorld().getServer());
            context.assertTrue(status.contains("Personal learning: ON") && status.contains("compatible=1/1")
                    && status.contains("saved updates (living)=0") && status.contains("improvement has not been evaluated"),
                    "Status confused compatibility, saved counts or evidence of improvement: " + status);
            f.colony.setPaused(false); var running = f.colony.snapshot();
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, false) == 0 && running.equals(f.colony.snapshot()),
                    "Unpaused command mutated private learning state");
            f.colony.setPaused(true);
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, false) == 1 && !f.colony.personalLearningEnabled()
                    && initial.equals(f.colony.personalLearningState(ID).orElseThrow()), "Disable erased unchanged private parameters");
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, true) == 1
                    && initial.equals(f.colony.personalLearningState(ID).orElseThrow()), "Re-enable replaced the same life with a fresh one");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_bridge", tickLimit = 100)
    public void noAttachedModelIsReportedUnverifiedAndCannotImplicitlyEnableOrReset(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-command-unattached", false)) {
            var before = f.colony.snapshot(); String status = f.bridge.personalLearningStatus(context.getWorld().getServer());
            context.assertTrue(status.contains("Personal learning: OFF") && status.contains("unverified (no attached verified model)"),
                    "Identity text was treated as a verified attached policy");
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, true) == 0
                    && f.bridge.configurePersonalLearning(f.source, false) == 0 && before.equals(f.colony.snapshot()),
                    "Missing-model command loaded a policy or modified state implicitly");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_bridge", tickLimit = 100)
    public void activeRecordingRejectsLearningNeedsAndCalendarInterventions(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-command-recording", true)) {
            String name = "personal-guard-" + UUID.randomUUID().toString().substring(0, 8);
            context.assertTrue(f.bridge.experimentStart(f.source, name, 1) == 1, "Fixture recording failed to start");
            f.colony.setPaused(true); var before = f.colony.snapshot();
            Path metadata = f.file.getParent().resolve("experiments").resolve(name).resolve("metadata.json");
            String recorded = Files.readString(metadata);
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, true) == 0
                    && f.bridge.configureNeeds(f.source, LiveNeeds.Profile.NATIVE_LONG) == 0
                    && f.bridge.configureCalendar(f.source, 24_000) == 0 && before.equals(f.colony.snapshot()),
                    "Paused but active recording allowed a treatment/profile change");
            context.assertTrue(recorded.equals(Files.readString(metadata)) && !f.colony.personalLearningEnabled(),
                    "Rejected interventions rewrote historical metadata or silently enabled learning");
            context.assertTrue(f.bridge.experimentStop(f.source) == 1, "Fixture recorder did not stop gracefully");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_bridge", tickLimit = 100)
    public void incompatibleSavedEnabledStateStaysPausedWithoutCreatingRecordingOrResettingWeights(TestContext context) throws Exception {
        try (var f = new Fixture(context, "personal-command-incompatible", true)) {
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, true) == 1, "Initial verified fixture enrollment failed");
            f.runtime.close(); f.colony.close();
            var journal = WorldTransactionStore.open(f.file); var saved = journal.state();
            owner(saved).getAsJsonObject("personalLearning").getAsJsonObject("contract").addProperty("ruleHash", "e".repeat(64));
            journal.updateState(saved); f.colony = LiveSettlement.open(context.getWorld().getServer(), f.file); f.colony.tick();
            f.attachBridge(); var retained = f.colony.personalLearningState(ID).orElseThrow(); var before = f.colony.snapshot();
            String name = "incompatible-personal-" + UUID.randomUUID().toString().substring(0, 8);
            context.assertTrue(f.bridge.resume(f.source) == 0 && f.bridge.experimentStart(f.source, name, 1) == 0
                    && before.equals(f.colony.snapshot()) && f.colony.agentPaused(), "Incompatible personal contract escaped resume/recording guards");
            context.assertTrue(!Files.exists(f.file.getParent().resolve("experiments").resolve(name))
                    && f.bridge.personalLearningStatus(context.getWorld().getServer()).contains("compatible=0/1"),
                    "Incompatible save created misleading trial files or a compatible status");
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, false) == 1
                    && retained.equals(f.colony.personalLearningState(ID).orElseThrow()), "Explicit disable could not preserve incompatible private state");
            context.assertTrue(f.bridge.configurePersonalLearning(f.source, true) == 0 && !f.colony.personalLearningEnabled()
                    && retained.equals(f.colony.personalLearningState(ID).orElseThrow()), "Re-enable silently reset an incompatible life");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_personal_learning_bridge", tickLimit = 240)
    public void commandWaitsForActualOldWorkerExitEvenWhenThereIsNoPendingReceipt(TestContext context) throws Exception {
        var f = new Fixture(context, "personal-command-owned-exit", true);
        var release = new CountDownLatch(1); var started = new AtomicBoolean(); var exited = new AtomicBoolean();
        f.cleanup = release::countDown; f.runtime.close();
        f.runtime = new LiveLocalAgentRuntime(f.colony, f.model, observation -> {
            started.set(true); long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            try {
                // Explicit bounded uncooperative fixture: cancellation does not prove EXITED.
                while (release.getCount() != 0 && System.nanoTime() < deadline) {
                    try { release.await(20, TimeUnit.MILLISECONDS); } catch (InterruptedException expected) { }
                }
                if (release.getCount() != 0) throw new IllegalStateException("Fixture release exceeded its three-second cap");
                return f.model.decide(observation);
            } finally { exited.set(true); }
        }, () -> 0L);
        setRuntime(f.bridge, context, f.runtime); f.colony.setPaused(false);
        boolean[] requested = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                f.colony.tick(); f.runtime.tick();
                if (!requested[0] && started.get()) {
                    f.colony.setPaused(true); var before = f.colony.snapshot();
                    context.assertTrue(!f.runtime.computationExited() && f.colony.personalLearningState(ID).isEmpty(),
                            "Fixture already completed or created a receipt before the intervention");
                    context.assertTrue(f.bridge.configurePersonalLearning(f.source, false) == 0 && before.equals(f.colony.snapshot()),
                            "No-op learning command treated cancellation as actual task exit");
                    release.countDown(); requested[0] = true; return;
                }
                if (!requested[0] || !exited.get() || !f.runtime.computationExited()) return;
                context.assertTrue(f.bridge.configurePersonalLearning(f.source, true) == 1 && f.colony.agentPaused(),
                        "Verified enable did not proceed after confirmed old worker exit");
                context.assertTrue(owner(f.colony.snapshot()).get("agentSequence").getAsLong() == 0
                        && f.runtime.diagnostics().get("accepted").getAsLong() == 0
                        && f.colony.personalLearningState(ID).orElseThrow().pending() == null,
                        "Cancelled receiptless old computation published after the setting changed");
                done[0] = true; f.close(); context.complete();
            } catch (Exception | Error failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
        });
        context.runAtTick(220, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Learning command worker-exit fixture exceeded 220 ticks"); f.failed(failure); throw failure;
        });
    }

    private static JsonObject owner(JsonObject snapshot) { return snapshot.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static Object session(LiveBridge bridge, TestContext context) throws ReflectiveOperationException {
        var field = LiveBridge.class.getDeclaredField("sessions"); field.setAccessible(true);
        return ((Map<?, ?>) field.get(bridge)).get(context.getWorld().getServer());
    }
    private static LiveLocalAgentRuntime runtime(LiveBridge bridge, TestContext context) throws ReflectiveOperationException {
        Object session = session(bridge, context); var field = session.getClass().getDeclaredField("localAgent"); field.setAccessible(true);
        return (LiveLocalAgentRuntime) field.get(session);
    }
    private static void setRuntime(LiveBridge bridge, TestContext context, LiveLocalAgentRuntime value) throws ReflectiveOperationException {
        Object session = session(bridge, context); var field = session.getClass().getDeclaredField("localAgent"); field.setAccessible(true); field.set(session, value);
    }
    private static final class Fixture implements AutoCloseable {
        final TestContext context; final Path file; final ServerCommandSource source; final AgentPolicy model;
        LiveSettlement colony; LiveBridge bridge; LiveLocalAgentRuntime runtime; boolean closed; Runnable cleanup = () -> { };
        Fixture(TestContext context, String name, boolean attach) throws Exception {
            this.context = context; model = LiveLocalAgentRuntime.preferredBundledModel();
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
            BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24)); context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            source = context.getWorld().getServer().getCommandSource().withWorld(context.getWorld());
            colony = LiveSettlement.create(context.getWorld(), barrel, 1, file);
            try {
                colony.setPaused(true);
                if (attach) colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
                attachBridge();
            } catch (Exception | Error failure) { failed(failure); throw failure; }
        }
        void attachBridge() throws ReflectiveOperationException {
            bridge = new LiveBridge(context.getWorld().getServer(), file, colony, System::nanoTime);
            runtime = runtime(bridge, context);
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); } }
        @Override public void close() throws IOException {
            if (closed) return; closed = true; cleanup.run();
            if (runtime != null) runtime.close();
            colony.close();
        }
    }
}
