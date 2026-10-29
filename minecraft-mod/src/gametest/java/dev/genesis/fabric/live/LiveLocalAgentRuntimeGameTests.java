package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.CandidatePolicy;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.LeavesBlock;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Native runtime/thread tests with explicitly hand-authored fixture weights, NOT training or survival evidence. */
public final class LiveLocalAgentRuntimeGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = EMPTY_STRUCTURE)
    public void packagedArtifactContractRejectsMalformedOversizedAndWrongIdentity(TestContext context) throws IOException {
        CandidatePolicy model = fixturePolicy("wait.bias");
        byte[] bytes = model.encode().getBytes(StandardCharsets.UTF_8);
        context.assertTrue(LiveLocalAgentRuntime.readModel(new ByteArrayInputStream(bytes),
                LiveLocalAgentRuntime.identity(model)).sha256().equals(model.sha256()), "Valid canonical fixture was rejected");
        rejectedArtifact(context, bytes, "local-v1:" + "0".repeat(64));
        rejectedArtifact(context, new byte[]{(byte) 0xc3, 0x28}, null);
        rejectedArtifact(context, "GENESIS_LOCAL_AGENT_V999\n".getBytes(StandardCharsets.UTF_8), null);
        rejectedArtifact(context, new byte[LiveLocalAgentRuntime.MAX_ARTIFACT_BYTES + 1], null);
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE)
    public void sensorGeometryIsBoundedAndIncludesNavigationHeadAndFloor(TestContext context) {
        BlockPos origin = new BlockPos(10, 70, -10);
        var targets = LiveLocalAgentRuntime.sensorTargets(origin);
        context.assertTrue(targets.size() == 64 && new HashSet<>(targets).size() == 64, "Sensor mask is not bounded and unique");
        context.assertTrue(targets.stream().allMatch(point -> Math.pow(point.x() - origin.getX(), 2)
                + Math.pow(point.y() - origin.getY(), 2) + Math.pow(point.z() - origin.getZ(), 2) <= 17),
                "Sensor mask exceeds its declared local range");
        context.assertTrue(targets.stream().anyMatch(point -> point.x() == 14 && point.y() == 69 && point.z() == -10)
                && targets.stream().anyMatch(point -> point.x() == 14 && point.y() == 71 && point.z() == -10),
                "Distant navigation samples lost floor or headroom");
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 240)
    public void actualWorkerUsesImmutableObservationAndFairBoundedScheduling(TestContext context) throws Exception {
        CandidatePolicy model = fixturePolicy("wait.bias");
        Fixture f = new Fixture(context, "local-worker-fairness", model, 2);
        AtomicBoolean onMainThread = new AtomicBoolean();
        f.attach(model, observation -> {
            if (context.getWorld().getServer().isOnThread()) onMainThread.set(true);
            return model.decide(observation);
        }, System::nanoTime);
        long start = context.getWorld().getTime();
        run(context, f, 220, () -> {
            f.pump();
            JsonObject diagnostics = f.runtime.diagnostics();
            long elapsed = context.getWorld().getTime() - start;
            context.assertTrue(diagnostics.get("dispatched").getAsLong() <= elapsed / 5 + 1,
                    "Dispatcher exceeded one job per five world ticks");
            context.assertTrue(diagnostics.get("queueSize").getAsInt() <= 1, "Inference queue is unbounded");
            context.assertTrue(!onMainThread.get(), "Model ran on the Minecraft server thread");
            if (diagnostics.get("accepted").getAsLong() < 4) return false;
            for (var person : f.colony.snapshot().getAsJsonArray("residents"))
                context.assertTrue(person.getAsJsonObject().get("agentSequence").getAsLong() >= 1,
                        "Round-robin scheduling starved a living resident");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 240)
    public void nativeDeathInterruptsActualTaskAndSurvivorStillReceivesDecisions(TestContext context) throws Exception {
        CandidatePolicy model = fixturePolicy("wait.bias");
        Fixture f = new Fixture(context, "local-worker-native-death", model, 2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean started = new AtomicBoolean(), interrupted = new AtomicBoolean(), exited = new AtomicBoolean();
        String dead = f.colony.agentResidentIds().getFirst();
        f.cleanup = release::countDown;
        f.attach(model, observation -> {
            if (!observation.residentId().equals(dead)) return model.decide(observation);
            started.set(true);
            try {
                if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("Death test did not release its worker");
                return model.decide(observation);
            } catch (InterruptedException expected) {
                interrupted.set(true); Thread.currentThread().interrupt(); throw new CancellationException("Resident died");
            } finally { exited.set(true); }
        }, System::nanoTime);
        boolean[] killed = {false};
        run(context, f, 220, () -> {
            f.pump();
            if (!killed[0] && started.get()) {
                context.assertTrue(f.entity(dead).damage(context.getWorld().getDamageSources().generic(), 1000),
                        "Native damage did not kill the resident");
                killed[0] = true;
            }
            if (!killed[0] || !exited.get() || f.runtime.diagnostics().get("accepted").getAsLong() == 0) return false;
            context.assertTrue(interrupted.get(), "Actual resident inference did not receive interruption");
            context.assertTrue(person(f.colony, dead).get("agentSequence").getAsLong() == 0,
                    "Dead resident published an intention after its native death");
            context.assertTrue(!f.colony.agentResidentIds().contains(dead), "Dead identity reappeared in the dispatcher");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 240)
    public void pauseInterruptsActualTaskAndResumeRequiresFreshObservation(TestContext context) throws Exception {
        CandidatePolicy model = fixturePolicy("wait.bias");
        Fixture f = new Fixture(context, "local-worker-pause", model, 1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean started = new AtomicBoolean(), exited = new AtomicBoolean(), first = new AtomicBoolean(true);
        f.cleanup = release::countDown;
        f.attach(model, observation -> {
            if (!first.compareAndSet(true, false)) return model.decide(observation);
            started.set(true);
            try { release.await(3, TimeUnit.SECONDS); return model.decide(observation); }
            catch (InterruptedException expected) { Thread.currentThread().interrupt(); throw new CancellationException("Paused"); }
            finally { exited.set(true); }
        }, System::nanoTime);
        int[] phase = {0}; long[] pausedAt = {0};
        run(context, f, 220, () -> {
            f.pump();
            if (phase[0] == 0 && started.get()) {
                f.colony.setPaused(true); pausedAt[0] = context.getWorld().getTime(); phase[0] = 1;
            } else if (phase[0] == 1) {
                context.assertTrue(f.runtime.diagnostics().get("accepted").getAsLong() == 0, "Paused inference changed the world");
                context.assertTrue(f.runtime.diagnostics().get("dispatched").getAsLong() == 1, "Pause dispatched new inference");
                if (!exited.get() || context.getWorld().getTime() - pausedAt[0] < 10) return false;
                f.colony.setPaused(false); phase[0] = 2;
            } else if (phase[0] == 2 && f.runtime.diagnostics().get("accepted").getAsLong() > 0) {
                context.assertTrue(f.runtime.diagnostics().get("dispatched").getAsLong() >= 2, "Resume reused stale computation");
                return true;
            }
            return false;
        });
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 240)
    public void acceptedLongHarvestIsNotReplacedByRepeatedInference(TestContext context) throws Exception {
        CandidatePolicy model = fixturePolicy("harvest.bias");
        Fixture f = new Fixture(context, "local-worker-long-harvest", model, 1);
        BlockPos log = f.start.east(2);
        for (int y = 0; y < 3; y++) context.getWorld().setBlockState(log.up(y), Blocks.OAK_LOG.getDefaultState());
        // Natural-tree harvesting intentionally refuses arbitrary wooden pillars. This fixture needs a canopy.
        context.getWorld().setBlockState(log.up(3), Blocks.OAK_LEAVES.getDefaultState()
                .with(LeavesBlock.PERSISTENT, false).with(LeavesBlock.DISTANCE, 1));
        context.assertTrue(LiveEcology.planOakTree(context.getWorld(), log).map(plan -> plan.changes().size() == 3).orElse(false),
                "Fixture must be a harvestable natural oak before inference begins");
        f.attach(model, model::decide, System::nanoTime);
        LiveBridge bridge = fixtureBridge(f);
        int[] observedActiveTicks = {0}; boolean[] accepted = {false};
        run(context, f, 220, () -> {
            f.pump();
            JsonObject resident = person(f.colony, f.residentId);
            if (f.runtime.diagnostics().get("accepted").getAsLong() > 0) accepted[0] = true;
            if (!accepted[0]) return false;
            if (!resident.get("task").getAsString().equals("IDLE")) {
                observedActiveTicks[0]++;
                if (observedActiveTicks[0] == 1) {
                    JsonObject beforeSave = f.colony.snapshot();
                    bridge.beforeServerSave(context.getWorld().getServer(), false, false);
                    context.assertTrue(beforeSave.equals(f.colony.snapshot()), "Native save suspension cancelled accepted physical work");
                }
                context.assertTrue(f.runtime.diagnostics().get("dispatched").getAsLong() == 1
                        && resident.get("agentSequence").getAsLong() == 1,
                        "Runtime replaced a still-active paid action with another decision");
                return false;
            }
            context.assertTrue(observedActiveTicks[0] >= 10, "Fixture did not exercise a long physical action");
            context.assertTrue(context.getWorld().getBlockState(log).isAir(), "Model-selected harvest did not change its real target");
            context.assertTrue(resident.get("actionResult").getAsString().equals("COMPLETED")
                            && resident.getAsJsonObject("cargo").get("minecraft:oak_log").getAsInt() == 3
                            && f.colony.snapshot().getAsJsonObject("produced").get("minecraft:oak_log").getAsInt() == 3,
                    "Completed harvest failed to account for the three removed logs exactly");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 200)
    public void nativeSavePauseHandlerInterruptsActualComputationWithoutChangingAcceptedWorldState(TestContext context) throws Exception {
        CandidatePolicy model = fixturePolicy("wait.bias");
        Fixture f = new Fixture(context, "local-native-save-pause", model, 1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean started = new AtomicBoolean(), interrupted = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = release::countDown;
        f.attach(model, observation -> {
            started.set(true);
            try { release.await(3, TimeUnit.SECONDS); return model.decide(observation); }
            catch (InterruptedException expected) {
                interrupted.set(true); Thread.currentThread().interrupt(); throw new CancellationException("Native save boundary");
            } finally { exited.set(true); }
        }, System::nanoTime);
        LiveBridge bridge = fixtureBridge(f);
        boolean[] saveCalled = {false};
        run(context, f, 180, () -> {
            if (!saveCalled[0]) {
                f.pump();
                if (!started.get()) return false;
                JsonObject state = f.colony.snapshot();
                // This is the exact endpoint registered with BEFORE_SAVE; no global listener/test-world mutation.
                bridge.beforeServerSave(context.getWorld().getServer(), false, false);
                context.assertTrue(state.equals(f.colony.snapshot()), "Save hook modified paused state, inventory or physical action");
                saveCalled[0] = true;
                return false;
            }
            // IntegratedServer no longer pumps MinecraftServer.tick while its pause menu is open.
            if (!exited.get() || !f.runtime.computationExited()) return false;
            context.assertTrue(interrupted.get() && !f.runtime.closed(), "Save boundary failed to suspend its actual worker non-destructively");
            context.assertTrue(f.runtime.diagnostics().get("accepted").getAsLong() == 0
                            && f.runtime.diagnostics().get("dispatched").getAsLong() == 1,
                    "Pre-pause computation was published or replaced while the lifecycle pump was suspended");
            context.assertTrue(f.runtime.diagnostics().get("sensorContract").getAsString().equals(CandidatePolicy.SENSOR_CONTRACT),
                    "Runtime omitted the versioned perception contract");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE)
    public void savedModelMismatchCannotResumeThroughExperimentStartOrLocalAttachment(TestContext context) throws Exception {
        Fixture f = new Fixture(context, "local-mismatch-command", fixturePolicy("wait.bias"), 1);
        try {
            f.colony.configureController("AGENT", "local-v1:" + "0".repeat(64));
            LiveBridge bridge = new LiveBridge(context.getWorld().getServer(), f.file, f.colony, System::nanoTime);
            var source = context.getWorld().getServer().getCommandSource().withWorld(context.getWorld());
            JsonObject initial = f.colony.snapshot();
            String name = "blocked-model-" + UUID.randomUUID().toString().substring(0, 8);
            context.assertTrue(bridge.resume(source) == 0 && bridge.experimentStart(source, name, 1) == 0
                            && bridge.configureLocalController(source) == 0,
                    "A local model mismatch was bypassed by a resume, recording or attachment command");
            context.assertTrue(initial.equals(f.colony.snapshot()) && f.colony.agentPaused(),
                    "Refused controller command changed the saved colony");
            context.assertTrue(!Files.exists(f.file.getParent().resolve("experiments").resolve(name)),
                    "Unavailable model created a misleading experiment directory");
            context.assertTrue(bridge.localControllerStatus(context.getWorld().getServer()).contains("hash differs"),
                    "Saved hash mismatch was not visible in operator diagnostics");
        } finally { f.close(); }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 200)
    public void stopCommandReportsPendingActualExitAndBlocksRecordingUntilRestart(TestContext context) throws Exception {
        CandidatePolicy model = fixturePolicy("wait.bias");
        Fixture f = new Fixture(context, "local-stop-status", model, 1);
        AtomicBoolean started = new AtomicBoolean(), release = new AtomicBoolean(), exited = new AtomicBoolean();
        f.cleanup = () -> release.set(true);
        f.attach(model, observation -> {
            started.set(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            try {
                while (!release.get() && System.nanoTime() < deadline) {
                    try { Thread.sleep(2); } catch (InterruptedException deliberatelyIgnored) { }
                }
                return model.decide(observation);
            } finally { exited.set(true); }
        }, System::nanoTime);
        LiveBridge bridge = fixtureBridge(f);
        var source = context.getWorld().getServer().getCommandSource().withWorld(context.getWorld());
        boolean[] stopped = {false};
        run(context, f, 180, () -> {
            if (!stopped[0]) {
                f.pump();
                if (!started.get()) return false;
                context.assertTrue(bridge.stopLocalController(source) == 1, "Explicit stop command failed");
                String status = bridge.localControllerStatus(context.getWorld().getServer());
                context.assertTrue(status.contains("stop requested") && status.contains("taskExit=false")
                                && status.contains("workerTerminated=false"),
                        "Stop status claimed termination or hid the pending actual task exit");
                context.assertTrue(bridge.resume(source) == 0
                                && bridge.experimentStart(source, "stopped-model-" + UUID.randomUUID().toString().substring(0, 8), 1) == 0,
                        "An explicitly stopped controller was bypassed by resume or experiment start");
                stopped[0] = true; release.set(true);
                return false;
            }
            f.runtime.tick();
            if (!exited.get() || !f.runtime.workerTerminated()) return false;
            String status = bridge.localControllerStatus(context.getWorld().getServer());
            context.assertTrue(status.contains("taskExit=true") && status.contains("workerTerminated=true")
                            && status.contains("; stopped;"), "Confirmed exit did not become visible after stop");
            context.assertTrue(f.runtime.diagnostics().get("accepted").getAsLong() == 0,
                    "Stopped controller published a late model result");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 160)
    public void timeoutRetainsOwnerUntilActualExitWithoutReplacementWorker(TestContext context) throws Exception {
        CandidatePolicy model = fixturePolicy("wait.bias");
        Fixture f = new Fixture(context, "local-worker-timeout", model, 1);
        AtomicBoolean started = new AtomicBoolean(), release = new AtomicBoolean(), exited = new AtomicBoolean();
        AtomicLong clock = new AtomicLong();
        f.cleanup = () -> release.set(true);
        f.attach(model, observation -> {
            started.set(true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            try {
                // Deliberately uncooperative fixture, bounded by its own independent safety deadline.
                while (!release.get() && System.nanoTime() < deadline) {
                    try { Thread.sleep(2); } catch (InterruptedException deliberatelyIgnored) { }
                }
                return model.decide(observation);
            } finally { exited.set(true); }
        }, clock::get);
        int[] phase = {0};
        run(context, f, 140, () -> {
            f.colony.tick();
            if (phase[0] == 0) {
                f.runtime.tick();
                if (!started.get()) return false;
                clock.set(LiveLocalAgentRuntime.DECISION_TIMEOUT_NANOS + 1);
                try { f.runtime.tick(); throw new IllegalStateException("Expired inference did not stop the runtime"); }
                catch (IOException expected) { /* The timeout requests cancellation without blocking. */ }
                context.assertTrue(f.runtime.closed() && !f.runtime.computationExited(),
                        "Cancelled Future was falsely reported as actual worker exit");
                phase[0] = 1;
            } else {
                f.runtime.tick();
                context.assertTrue(f.runtime.diagnostics().get("dispatched").getAsLong() == 1,
                        "Stopped runtime started replacement work while previous work survived cancellation");
                context.assertTrue(f.runtime.diagnostics().get("accepted").getAsLong() == 0, "Timed-out result reached the world");
                release.set(true);
                if (exited.get() && f.runtime.computationExited() && f.runtime.workerTerminated()) return true;
            }
            return false;
        });
    }

    private static CandidatePolicy fixturePolicy(String feature) {
        double[] weights = new double[CandidatePolicy.FEATURES.size()];
        weights[CandidatePolicy.FEATURES.indexOf(feature)] = 10;
        return CandidatePolicy.decode(CandidatePolicy.fromWeights(weights).encode());
    }
    private static void rejectedArtifact(TestContext context, byte[] bytes, String expected) {
        try { LiveLocalAgentRuntime.readModel(new ByteArrayInputStream(bytes), expected); }
        catch (IOException correct) { return; }
        context.assertTrue(false, "Invalid model artifact was accepted");
    }
    private static JsonObject person(LiveSettlement colony, String id) {
        for (var entry : colony.snapshot().getAsJsonArray("residents"))
            if (entry.getAsJsonObject().get("id").getAsString().equals(id)) return entry.getAsJsonObject();
        throw new IllegalStateException("Missing resident " + id);
    }

    /** Use the existing isolated bridge; replace only its test worker, without registering global listeners. */
    private static LiveBridge fixtureBridge(Fixture fixture) throws ReflectiveOperationException {
        var server = fixture.context.getWorld().getServer();
        LiveBridge bridge = new LiveBridge(server, fixture.file, fixture.colony, System::nanoTime);
        var sessionsField = LiveBridge.class.getDeclaredField("sessions"); sessionsField.setAccessible(true);
        Object session = ((java.util.Map<?, ?>) sessionsField.get(bridge)).get(server);
        var runtimeField = session.getClass().getDeclaredField("localAgent"); runtimeField.setAccessible(true);
        var previous = (LiveLocalAgentRuntime) runtimeField.get(session);
        if (previous != null) previous.close();
        runtimeField.set(session, fixture.runtime);
        var issueField = session.getClass().getDeclaredField("localAgentIssue"); issueField.setAccessible(true); issueField.set(session, null);
        return bridge;
    }
    @FunctionalInterface private interface Step { boolean tick() throws Exception; }
    private static void run(TestContext context, Fixture fixture, int timeout, Step step) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                if (step.tick()) { done[0] = true; fixture.close(); context.complete(); }
            } catch (Exception | Error failure) {
                done[0] = true; fixture.failed(failure); throw new RuntimeException(failure);
            }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return;
            done[0] = true;
            var failure = new IllegalStateException("Actual local worker fixture timed out: " + fixture.runtime.status());
            fixture.failed(failure); throw failure;
        });
    }
    private static final class Fixture implements AutoCloseable {
        final TestContext context;
        final BlockPos start;
        final String residentId;
        final Path file;
        final LiveSettlement colony;
        LiveLocalAgentRuntime runtime;
        Runnable cleanup = () -> { };
        private boolean closed;
        Fixture(TestContext context, String name, CandidatePolicy model, int population) throws IOException {
            this.context = context;
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
            BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            start = barrel.south(3);
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory);
            file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, population, file);
            colony.setPaused(true); colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
            residentId = colony.agentResidentIds().getFirst();
            int offset = 0;
            for (var resident : colony.residents()) resident.refreshPositionAndAngles(start.getX() + 0.5 + offset++, start.getY(), start.getZ() + 0.5, 0, 0);
        }
        void attach(CandidatePolicy model, LiveLocalAgentRuntime.Inference inference, LongSupplier clock) throws IOException {
            runtime = new LiveLocalAgentRuntime(colony, model, inference, clock); colony.setPaused(false);
        }
        LiveResident entity(String id) { return colony.residents().stream().filter(body -> body.residentId().equals(id)).findFirst().orElseThrow(); }
        void pump() throws IOException { colony.tick(); runtime.tick(); }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); } }
        @Override public void close() throws IOException {
            if (closed) return;
            closed = true; cleanup.run();
            if (runtime != null) runtime.close();
            colony.close();
        }
    }
}
