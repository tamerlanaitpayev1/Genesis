package dev.genesis.fabric.live;

import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Codec/attachment and actual worker plumbing tests. Hand-authored v2 weights are not training evidence. */
public final class LiveLocalAgentPolicyVersionsGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = EMPTY_STRUCTURE)
    public void strictLoaderKeepsBothCanonicalFamiliesWithoutPaddingOrCrossVersionIdentity(TestContext context) throws IOException {
        CandidatePolicy first = CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        CandidatePolicyV2 second = fixtureV2();
        for (AgentPolicy expected : new AgentPolicy[]{first, second}) {
            AgentPolicy decoded = LiveLocalAgentRuntime.readModel(stream(expected.encode()), LiveLocalAgentRuntime.identity(expected));
            context.assertTrue(decoded.version() == expected.version() && decoded.sha256().equals(expected.sha256())
                            && decoded.encode().equals(expected.encode()) && decoded.semantics().equals(expected.semantics())
                            && decoded.sensorContract().equals(expected.sensorContract()), "Canonical model family/weights/provenance changed in loader");
            int otherVersion = expected.version() == 1 ? 2 : 1;
            rejects(context, expected.encode(), "local-v" + otherVersion + ":" + expected.sha256());
        }
        rejects(context, "GENESIS_LOCAL_AGENT_V999\n", null);
        rejects(context, second.encode() + "unexpected=true\n", null);
        context.assertTrue(LiveLocalAgentRuntime.identity(first).equals("local-v1:" + first.sha256()),
                "Original model identity changed when adding the new interface");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE)
    public void reopeningSavedV1UsesItsExactOriginalBundleRegardlessOfNewDefault(TestContext context) throws IOException {
        CandidatePolicy first = LiveLocalAgentRuntime.bundledModel();
        AgentPolicy reopened = LiveLocalAgentRuntime.bundledModelForIdentity(LiveLocalAgentRuntime.identity(first));
        context.assertTrue(reopened.version() == 1 && reopened.encode().equals(first.encode())
                && reopened.sha256().equals(first.sha256()), "Saved v1 policy silently upgraded or changed weights");
        AgentPolicy preferred = LiveLocalAgentRuntime.preferredBundledModel();
        try (var resource = LiveLocalAgentRuntime.class.getResourceAsStream(LiveLocalAgentRuntime.V2_MODEL_RESOURCE)) {
            context.assertTrue(preferred.version() == (resource == null ? 1 : 2),
                    "New explicit selection did not match the published model-family availability");
        }
        try {
            LiveLocalAgentRuntime.bundledModelForIdentity("local-v1:" + "0".repeat(64));
            throw new IllegalStateException("Saved v1 hash mismatch was silently replaced");
        } catch (IOException correct) { }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE)
    public void futureLocalVersionCannotBypassPausedAttachmentAndRecordingGuards(TestContext context) throws Exception {
        try (Fixture fixture = new Fixture(context, "unsupported-local-family")) {
            fixture.colony.setPaused(true);
            fixture.colony.configureController("AGENT", "local-v99:" + "0".repeat(64));
            var bridge = new LiveBridge(context.getWorld().getServer(), fixture.file, fixture.colony, System::nanoTime);
            var source = context.getWorld().getServer().getCommandSource().withWorld(context.getWorld());
            var before = fixture.colony.snapshot();
            String name = "unknown-version-" + UUID.randomUUID().toString().substring(0, 8);
            context.assertTrue(bridge.resume(source) == 0 && bridge.experimentStart(source, name, 1) == 0
                    && bridge.configureLocalController(source) == 0, "Unsupported local family escaped an availability guard");
            context.assertTrue(before.equals(fixture.colony.snapshot()) && fixture.colony.agentPaused(),
                    "Unavailable family changed the saved state");
            context.assertTrue(!Files.exists(fixture.file.getParent().resolve("experiments").resolve(name)),
                    "Unavailable model created a misleading recording directory");
            context.assertTrue(bridge.configureController(source, "AGENT", "local-v2:" + "0".repeat(64)) == 0,
                    "Generic agent command bypassed verified local selection");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 220)
    public void v2FixtureUsesTheSameOwnedWorkerAndItsOwnProvenance(TestContext context) throws Exception {
        Fixture fixture = new Fixture(context, "v2-worker-fixture");
        AgentPolicy model = fixtureV2();
        AtomicBoolean onServerThread = new AtomicBoolean();
        try {
            fixture.colony.setPaused(true);
            fixture.colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
            fixture.runtime = new LiveLocalAgentRuntime(fixture.colony, model, observation -> {
                if (context.getWorld().getServer().isOnThread()) onServerThread.set(true);
                return model.decide(observation);
            }, System::nanoTime);
            fixture.colony.setPaused(false);
        } catch (Exception | Error failure) { fixture.failed(failure); throw failure; }
        boolean[] done = {false}, stopping = {false}; long[] accepted = {0};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick(); fixture.runtime.tick();
                var diagnostics = fixture.runtime.diagnostics();
                context.assertTrue(!onServerThread.get() && diagnostics.get("queueSize").getAsInt() <= 1,
                        "v2 bypassed the shared off-thread/bounded executor");
                context.assertTrue(diagnostics.get("modelVersion").getAsInt() == 2
                                && diagnostics.get("algorithmSemantics").getAsString().equals(model.semantics())
                                && diagnostics.get("sensorContract").getAsString().equals(model.sensorContract()),
                        "Runtime reported v1 constants for a v2 model instance");
                if (!stopping[0] && diagnostics.get("accepted").getAsLong() >= 2) {
                    accepted[0] = diagnostics.get("accepted").getAsLong();
                    fixture.colony.setPaused(true); fixture.runtime.close(); stopping[0] = true;
                } else if (stopping[0] && fixture.runtime.computationExited() && fixture.runtime.workerTerminated()) {
                    context.assertTrue(diagnostics.get("accepted").getAsLong() == accepted[0], "v2 published a result after stop");
                    done[0] = true; fixture.close(); context.complete();
                }
            } catch (Exception | Error failure) {
                done[0] = true; fixture.failed(failure); throw new RuntimeException(failure);
            }
        });
        context.runAtTick(200, () -> {
            if (done[0]) return;
            done[0] = true;
            var failure = new IllegalStateException("v2 fixture worker did not complete: " + fixture.runtime.status());
            fixture.failed(failure); throw failure;
        });
    }

    private static CandidatePolicyV2 fixtureV2() {
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()];
        weights[CandidatePolicyV2.FEATURES.indexOf("wait.bias")] = 10;
        return CandidatePolicyV2.fromWeights(weights);
    }
    private static ByteArrayInputStream stream(String text) { return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)); }
    private static void rejects(TestContext context, String text, String identity) {
        try { LiveLocalAgentRuntime.readModel(stream(text), identity); }
        catch (IOException expected) { return; }
        context.assertTrue(false, "Invalid or cross-family artifact was accepted");
    }
    private static final class Fixture implements AutoCloseable {
        final Path file;
        final LiveSettlement colony;
        LiveLocalAgentRuntime runtime;
        boolean closed;
        Fixture(TestContext context, String name) throws IOException {
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
            BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 1, file);
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            if (runtime != null) runtime.close();
            colony.close();
        }
    }
}
