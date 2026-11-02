package dev.genesis.fabric.live;

import dev.genesis.core.agent.AgentMiningAvailability;
import dev.genesis.core.agent.CandidatePolicyV4;
import dev.genesis.core.agent.CandidatePolicyV5;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.persistence.WorldTransactionStore;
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
import java.util.concurrent.atomic.AtomicReference;

/** Hand-written weights test versioning and real shared-worker plumbing; no pretrained V5 artifact is installed. */
public final class LiveLocalAgentV5GameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement", ID = "resident-1", PICK = "minecraft:wooden_pickaxe";

    @GameTest(templateName = EMPTY_STRUCTURE)
    public void strictV5DecoderIdentityAndMissingBundleNeverFallBackToOtherVersions(TestContext context) throws IOException {
        var model = fixtureModel(); var text = model.encode(); var identity = LiveLocalAgentRuntime.identity(model);
        var decoded = LiveLocalAgentRuntime.readModel(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), identity);
        context.assertTrue(decoded.version() == 5 && decoded.sha256().equals(model.sha256()) && decoded.encode().equals(text),
                "V5 loader lost exact family, canonical bytes or hash");
        try {
            LiveLocalAgentRuntime.readModel(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), "local-v4:" + model.sha256());
            throw new IllegalStateException("Cross-family expected identity accepted");
        } catch (IOException expected) { }
        context.assertTrue(LiveLocalAgentRuntime.class.getResourceAsStream(LiveLocalAgentRuntime.V5_MODEL_RESOURCE) == null,
                "Mechanism test requires the declared no-pretrained-V5 package");
        try { LiveLocalAgentRuntime.bundledModelForIdentity(identity); throw new IllegalStateException("Missing V5 silently fell back"); }
        catch (IOException expected) { context.assertTrue(expected.getMessage().contains("missing"), "V5 identity was not recognized explicitly"); }
        context.assertTrue(LiveLocalAgentRuntime.preferredBundledModel().version() <= 2, "Experimental V5 changed the default family");
        context.complete();
    }

    @GameTest(templateName = TEMPLATE)
    public void enablingUnsupportedV5PrivateLearningPreservesPriorV4StateAndRuntimeGeneration(TestContext context) throws Exception {
        try (var fixture = new Fixture(context, "v5-private-rejection")) {
            var previous = CandidatePolicyV4.fromWeights(new double[320]);
            fixture.colony.configureController("AGENT", LiveLocalAgentRuntime.identity(previous));
            fixture.colony.configurePersonalLearning(true, previous);
            String savedPrivate = fixture.colony.personalLearningState(ID).orElseThrow().sha256();
            var model = fixtureModel(); fixture.colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
            fixture.runtime = new LiveLocalAgentRuntime(fixture.colony, model);
            var before = fixture.colony.snapshot(); var runtimeBefore = fixture.runtime.diagnostics();
            try { fixture.runtime.configurePersonalLearning(true); throw new IllegalStateException("Unsupported V5 learning enabled"); }
            catch (IllegalArgumentException expected) {
                context.assertTrue(expected.getMessage().contains("V5 private learning is not supported"), "Unclear private-learning refusal");
            }
            try { fixture.colony.configurePersonalLearning(true, model); throw new IllegalStateException("Direct V5 learning bypassed guard"); }
            catch (IllegalArgumentException expected) {
                context.assertTrue(expected.getMessage().contains("V5 private learning is not supported"), "Direct rejection did not explain compatibility");
            }
            context.assertTrue(before.equals(fixture.colony.snapshot()) && !fixture.colony.personalLearningEnabled()
                            && fixture.runtime.diagnostics().get("generation").equals(runtimeBefore.get("generation"))
                            && fixture.colony.personalLearningState(ID).orElseThrow().sha256().equals(savedPrivate)
                            && PersonalLearning.compatible(fixture.colony.personalLearningState(ID).orElseThrow().contract()),
                    "V5 enable attempt changed prior private weights, state, generation or compatibility");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = "genesis_mining_availability_v5", tickLimit = 220)
    public void actualV5WorkerReceivesUnavailableFractionalSupportAndFiltersOnlyThatMiningChoice(TestContext context) throws Exception {
        var fixture = new Fixture(context, "v5-worker"); var model = fixtureModel();
        var observed = new AtomicReference<WorldAgentProtocol.Observation>(); var onServer = new AtomicBoolean();
        try {
            fixture.colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
            fixture.runtime = new LiveLocalAgentRuntime(fixture.colony, model, view -> {
                if (context.getWorld().getServer().isOnThread()) onServer.set(true);
                observed.set(view); return model.decide(view);
            }, System::nanoTime);
            fixture.colony.setPaused(false);
        } catch (Exception | Error failure) { fixture.failed(failure); throw failure; }
        boolean[] done = {false}, stopping = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick(); fixture.runtime.tick(); var diagnostics = fixture.runtime.diagnostics();
                context.assertTrue(!onServer.get() && diagnostics.get("queueSize").getAsInt() <= 1,
                        "V5 bypassed bounded shared off-thread inference");
                if (!stopping[0] && diagnostics.get("accepted").getAsLong() >= 1) {
                    var view = observed.get(); var ore = view.blocks().stream().filter(c -> c.position().equals(position(fixture.ore))).findFirst().orElseThrow();
                    context.assertTrue(AgentMiningAvailability.status(ore) == AgentMiningAvailability.Status.UNAVAILABLE
                                    && CandidatePolicyV4.candidates(view).stream().anyMatch(a -> a.kind() == WorldAgentProtocol.Kind.HARVEST && position(fixture.ore).equals(a.target()))
                                    && CandidatePolicyV5.candidates(view).stream().noneMatch(a -> a.kind() == WorldAgentProtocol.Kind.HARVEST && position(fixture.ore).equals(a.target()))
                                    && diagnostics.get("lastAction").getAsString().equals("WAIT")
                                    && diagnostics.get("modelVersion").getAsInt() == 5
                                    && diagnostics.get("sensorContract").getAsString().equals(model.sensorContract()),
                            "Actual runtime did not issue the separate V5 sensor contract/filter");
                    context.assertTrue(context.getWorld().getBlockState(fixture.ore).isOf(Blocks.COAL_ORE)
                                    && fixture.colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject()
                                    .getAsJsonObject("tools").get(PICK).getAsInt() == 59,
                            "Capability observation consumed ore or tool durability");
                    fixture.colony.setPaused(true); fixture.runtime.close(); stopping[0] = true;
                } else if (stopping[0] && fixture.runtime.computationExited() && fixture.runtime.workerTerminated()) {
                    done[0] = true; fixture.close(); context.complete();
                }
            } catch (Exception | Error failure) { done[0] = true; fixture.failed(failure); throw new RuntimeException(failure); }
        });
        context.runAtTick(200, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("V5 worker mechanism timed out: " + fixture.runtime.status());
            fixture.failed(failure); throw failure;
        });
    }

    private static CandidatePolicyV5 fixtureModel() {
        var weights = new double[320];
        weights[CandidatePolicyV5.FEATURES.indexOf("harvest.bias")] = 20;
        weights[CandidatePolicyV5.FEATURES.indexOf("wait.bias")] = 10;
        return CandidatePolicyV5.fromWeights(weights);
    }
    private static WorldAgentProtocol.Position position(BlockPos point) {
        return new WorldAgentProtocol.Position(point.getX(), point.getY(), point.getZ());
    }
    private static final class Fixture implements AutoCloseable {
        final Path file; final BlockPos ore; LiveSettlement colony; LiveLocalAgentRuntime runtime; boolean closed;
        Fixture(TestContext context, String name) throws IOException {
            var world = context.getWorld();
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
            BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24)); ore = barrel.south(2).east(2);
            world.setBlockState(barrel, Blocks.BARREL.getDefaultState()); world.setBlockState(ore, Blocks.COAL_ORE.getDefaultState());
            Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-v5-runtime-mechanisms");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(world, barrel, 1, file); colony.setPaused(true); colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG); colony.close();
            var store = WorldTransactionStore.open(file); var state = store.state();
            var person = state.getAsJsonArray("residents").get(0).getAsJsonObject();
            person.getAsJsonObject("tools").addProperty(PICK, 59); state.getAsJsonObject("initialItems").addProperty(PICK, 1);
            person.addProperty("x", ore.getX() + .4745); person.addProperty("y", (double) ore.getY() + 1); person.addProperty("z", ore.getZ() + 1.21);
            store.updateState(state); colony = LiveSettlement.open(world.getServer(), file); colony.tick();
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException {
            if (closed) return; closed = true; if (runtime != null) runtime.close(); colony.close();
        }
    }
}
