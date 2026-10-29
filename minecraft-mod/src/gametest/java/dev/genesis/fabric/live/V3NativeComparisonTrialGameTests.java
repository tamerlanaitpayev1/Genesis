package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.AgentSensorV3;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.CandidatePolicyV3;
import dev.genesis.core.agent.SelectionDiagnostic;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.GameRules;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/** Explicit candidate-file trial, excluded from the default manifest. Direct dispatch is not async-runtime evidence. */
public final class V3NativeComparisonTrialGameTests implements FabricGameTest {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final String V2_HASH = "078cad98d16783cdd2e7714143e1a936045326c152a47cbf3daab10f43cb4c18";
    private static final String PICK = "minecraft:wooden_pickaxe", FOOD = "minecraft:sweet_berries";
    private static final int ARM_TICKS = 600, DECISION_INTERVAL = 10;

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_candidate_trial", tickLimit = 670)
    public void frozenV2AndExplicitV3CandidateRecordActualFoodOutcomesWithoutAssumingImprovement(TestContext context) throws Exception {
        new Pair(context).run();
    }

    private record CandidateFile(Path projectRoot, Path path, String bytesSha256, CandidatePolicyV3 model) { }
    private static CandidateFile readCandidate(TestContext context) throws IOException {
        String rootText = System.getProperty("genesis.v3Trial.projectRoot");
        String pathText = System.getProperty("genesis.v3Trial.model");
        String expected = System.getProperty("genesis.v3Trial.sha256");
        if (rootText == null || pathText == null || expected == null || !expected.matches("[0-9a-f]{64}"))
            throw new IOException("Explicit project root, candidate file and exact lowercase SHA256 are required; no fallback weights");
        Path root = Path.of(rootText).toRealPath();
        Path source = Path.of(pathText);
        Path path = (source.isAbsolute() ? source : root.resolve(source)).toRealPath();
        Path run = root.resolve("minecraft-mod/build/gametest").toRealPath();
        if (!Files.isRegularFile(root.resolve("settings.gradle")) || !path.startsWith(root) || !Files.isRegularFile(path)
                || !context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).toRealPath().startsWith(run))
            throw new IOException("Candidate and test world must resolve inside this project; external and escaped symlink paths are rejected");
        byte[] bytes;
        try (var input = Files.newInputStream(path)) { bytes = input.readNBytes(AgentPolicy.MAX_MODEL_BYTES + 1); }
        if (bytes.length == 0 || bytes.length > AgentPolicy.MAX_MODEL_BYTES || !expected.equals(sha256(bytes)))
            throw new IOException("Candidate bytes are empty, oversized or differ from explicit SHA256");
        var model = CandidatePolicyV3.decode(new String(bytes, StandardCharsets.UTF_8));
        if (!expected.equals(model.sha256())) throw new IOException("Candidate is not canonical version3 data");
        return new CandidateFile(root, path, expected, model);
    }

    private static final class Pair implements AutoCloseable {
        static final long MAX_TRACE_BYTES = 16L * 1024 * 1024;
        final TestContext context;
        final CandidateFile candidate;
        final CandidatePolicyV2 baseline;
        final Path directory, trace;
        final long started = System.nanoTime();
        Arm v2, v3;
        int calls;
        long bytes, firstWorldTick = -1, lastWorldTick = -1;
        boolean done, closed;

        Pair(TestContext context) throws IOException {
            this.context = context;
            candidate = readCandidate(context);
            var pinned = LiveLocalAgentRuntime.bundledModelForIdentity("local-v2:" + V2_HASH);
            if (!(pinned instanceof CandidatePolicyV2 exact) || !V2_HASH.equals(exact.sha256()))
                throw new IOException("Pinned bundled v2 is absent or changed; comparison must not substitute a preferred model");
            baseline = exact;
            directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT)
                    .resolve("genesis-v3-native-comparisons").resolve("matched-direct-" + UUID.randomUUID());
            Files.createDirectories(directory); trace = directory.resolve("events.jsonl");
            try {
                Files.writeString(directory.resolve("v2-model.txt"), baseline.encode(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                Files.writeString(directory.resolve("v3-candidate-model.txt"), candidate.model().encode(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                v2 = new Arm(this, "v2", baseline, new BlockPos(12, 1, 12), null);
                v3 = new Arm(this, "v3", candidate.model(), new BlockPos(36, 1, 36), v2.colony.snapshot().getAsJsonObject("society"));
                var matched = v2.normalizedInitialState();
                context.assertTrue(matched.equals(v3.normalizedInitialState()),
                        "Prepared arms differ in founder biology/society, own initial state, relative pose, needs or inventory");
                writeNew(directory.resolve("matched-initial-state.json"), matched);
                var header = row("initial-conditions");
                header.addProperty("scope", "Actual Minecraft blocks/actions in two translated prepared arenas; frozen model comparison with direct synchronous scoring/submission; no asynchronous runtime worker used");
                header.addProperty("limits", "600 distinct native ticks and 600 colony.tick calls per arm; one decision opportunity per 10 ticks; two residents; bounded 64-cell views/128 candidates/16 MiB trace");
                header.addProperty("declaredInputsPerArm", "Empty barrel;one wooden pickaxe in own cargo;one coal ore;one oak log;four mature berry bushes;one water block;checkerboard short grass except clear founding plot x5..7,z-4..-3 relative to barrel;needs45/35/15,health100;NATIVE_LONG");
                header.addProperty("limitations", "Finite prepared arenas; plant growth follows the recorded TestServer rule; absolute coordinates differ; no FPS measurement, self-sufficiency proof, population experiment or inference of training provenance");
                header.addProperty("randomTickSpeed", context.getWorld().getGameRules().getInt(GameRules.RANDOM_TICK_SPEED));
                header.addProperty("worldSeed", context.getWorld().getSeed());
                header.addProperty("comparison", "Bundled frozen v2 plus frozen explicit v3 candidate with their own versioned sensors/features; model and interface change together, so this is not an isolated feature ablation");
                header.addProperty("candidateRelativeFile", candidate.projectRoot().relativize(candidate.path()).toString());
                header.addProperty("candidateFileSha256", candidate.bytesSha256());
                header.addProperty("matchedInitialStateSha256", sha256File(directory.resolve("matched-initial-state.json")));
                header.addProperty("founderMatching", "Both use the same freshly initialized society/biology before measured callbacks; native origin-dependent founder randomness is explicitly normalized; no learned state or completed history is copied");
                header.addProperty("candidateTrainingProvenance", "Not inferred from weights or this trial; retain the separate training record before describing a candidate as trained");
                header.addProperty("runtimeWorkerUsed", false); header.addProperty("onlineLearningEnabled", false);
                header.add("v2", v2.summary(true)); header.add("v3", v3.summary(true)); write(header);
            } catch (IOException | RuntimeException | Error failure) { fail(failure); throw failure; }
        }

        void run() {
            context.runAtEveryTick(() -> {
                if (done) return;
                try {
                    if (System.nanoTime() - started > 120_000_000_000L) throw new IOException("Native candidate trial exceeded 120 seconds; retained partial evidence");
                    long worldTick = context.getWorld().getTime();
                    context.assertTrue(worldTick > lastWorldTick, "Trial reused a native world tick");
                    if (calls == 0) firstWorldTick = worldTick;
                    lastWorldTick = worldTick; calls++;
                    if ((calls & 1) == 0) { v3.pump(); v2.pump(); } else { v2.pump(); v3.pump(); }
                    if (calls % 100 == 0) { var sample = row("actual-sample"); sample.add("v2", v2.summary(false)); sample.add("v3", v3.summary(false)); write(sample); }
                    if (calls < ARM_TICKS) return;
                    v2.recordOutcomes(); v3.recordOutcomes();
                    var summary = row("measured-summary");
                    summary.add("v2", v2.summary(true)); summary.add("v3", v3.summary(true));
                    summary.addProperty("foodProducedDeltaV3MinusV2", v3.amount("produced", FOOD) - v2.amount("produced", FOOD));
                    summary.addProperty("foodConsumedDeltaV3MinusV2", v3.amount("consumed", FOOD) - v2.amount("consumed", FOOD));
                    boolean advantage = v3.amount("produced", FOOD) > v2.amount("produced", FOOD)
                            && v3.amount("consumed", FOOD) > 0 && v3.need("health") >= v2.need("health")
                            && v3.need("hunger") <= v2.need("hunger") && v3.need("thirst") <= v2.need("thirst")
                            && v3.rejected == 0 && v3.failedOutcomes == 0 && v3.movesOutsideTarget == 0;
                    summary.addProperty("improvementClaim", false);
                    summary.addProperty("reason", "One finite pair cannot establish a general policy improvement; tied/failed resource outcomes do not pass the food-supply comparison");
                    var unverified = summary.deepCopy(); unverified.addProperty("phase", "unverified-measurements");
                    unverified.addProperty("outcome", "NO_IMPROVEMENT_CLAIM_PENDING_VERIFICATION");
                    writeNew(directory.resolve("measurements.json"), unverified);
                    context.assertTrue(calls == ARM_TICKS && v2.pumpCalls == ARM_TICKS && v3.pumpCalls == ARM_TICKS
                                    && lastWorldTick - firstWorldTick >= ARM_TICKS - 1,
                            "Comparison did not execute all 600 actual callbacks and 1200 native colony tick calls");
                    v2.verify(); v3.verify();
                    context.assertTrue(readCandidate(context).bytesSha256().equals(candidate.bytesSha256()), "Candidate file changed during the trial");
                    close();
                    String traceHash = sha256File(trace);
                    String v2FileHash = sha256File(directory.resolve("v2-model.txt"));
                    String v3FileHash = sha256File(directory.resolve("v3-candidate-model.txt"));
                    context.assertTrue(V2_HASH.equals(v2FileHash) && candidate.bytesSha256().equals(v3FileHash),
                            "Retained canonical model bytes differ from the actual frozen models");
                    summary.addProperty("phase", "verified-measured-summary");
                    summary.addProperty("strictFoodOutcomeAdvantageInThisPair", advantage);
                    summary.addProperty("outcome", advantage ? "HIGHER_MEASURED_FOOD_SUPPLY_IN_THIS_PAIR" : "NO_MEASURED_IMPROVEMENT");
                    writeNew(directory.resolve("summary.json"), summary);
                    var verification = row("mechanism-verified-and-colonies-closed");
                    verification.addProperty("mechanismVerified", true); verification.addProperty("improvementClaim", false);
                    verification.addProperty("v2ModelSha256", baseline.sha256()); verification.addProperty("v3ModelSha256", candidate.bytesSha256());
                    verification.addProperty("v2ActualScoringCalls", v2.scoringCalls); verification.addProperty("v3ActualScoringCalls", v3.scoringCalls);
                    verification.addProperty("traceSha256", traceHash); verification.addProperty("v2ModelFileSha256", v2FileHash);
                    verification.addProperty("v3ModelFileSha256", v3FileHash);
                    verification.addProperty("summarySha256", sha256File(directory.resolve("summary.json")));
                    verification.addProperty("matchedInitialStateSha256", sha256File(directory.resolve("matched-initial-state.json")));
                    verification.addProperty("traceBytes", bytes); writeNew(directory.resolve("verification.json"), verification);
                    context.assertTrue(summary.equals(JSON.fromJson(Files.readString(directory.resolve("summary.json")), JsonObject.class))
                                    && verification.equals(JSON.fromJson(Files.readString(directory.resolve("verification.json")), JsonObject.class))
                                    && bytes > 0 && Files.size(trace) == bytes && !Files.exists(directory.resolve("failure.json")),
                            "Required measured evidence is missing, changed or records a failure");
                    done = true; context.complete();
                } catch (Exception failure) { done = true; fail(failure); throw new RuntimeException(failure); }
                catch (Error failure) { done = true; fail(failure); throw failure; }
            });
            context.runAtTick(650, () -> {
                if (done) return;
                done = true; var failure = new IllegalStateException("Native v3 comparison reached its explicit tick bound"); fail(failure); throw failure;
            });
        }
        JsonObject row(String phase) {
            var value = new JsonObject(); value.addProperty("phase", phase); value.addProperty("pairTickCalls", calls);
            value.addProperty("worldTime", context.getWorld().getTime()); value.addProperty("firstPumpWorldTick", firstWorldTick);
            value.addProperty("lastPumpWorldTick", lastWorldTick); value.addProperty("elapsedPumpWorldTicks", calls == 0 ? 0 : lastWorldTick - firstWorldTick);
            value.addProperty("elapsedWallSeconds", (System.nanoTime() - started) / 1_000_000_000.0); return value;
        }
        void write(JsonObject value) throws IOException {
            byte[] line = (value + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes + line.length > MAX_TRACE_BYTES) throw new IOException("Trial trace reached 16 MiB; prior evidence retained");
            Files.write(trace, line, bytes == 0 ? new StandardOpenOption[]{StandardOpenOption.CREATE_NEW} : new StandardOpenOption[]{StandardOpenOption.APPEND}); bytes += line.length;
        }
        void fail(Throwable failure) {
            try {
                var value = row("failed"); value.addProperty("type", failure.getClass().getName());
                String message = String.valueOf(failure.getMessage()); value.addProperty("message", message.substring(0, Math.min(1024, message.length())));
                value.addProperty("improvementClaim", false); value.addProperty("outcome", "NO_MEASURED_IMPROVEMENT_FAILURE");
                writeNew(directory.resolve("failure.json"), value);
            } catch (Exception error) { failure.addSuppressed(error); }
            try { close(); } catch (Exception error) { failure.addSuppressed(error); }
        }
        @Override public void close() throws IOException {
            if (closed) return;
            IOException failure = null;
            for (Arm arm : new Arm[]{v2, v3}) if (arm != null) {
                try { arm.colony.close(); } catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
            if (failure != null) throw failure; closed = true;
        }
    }

    private static final class Arm {
        final Pair pair;
        final String name, id, originalBytes;
        final AgentPolicy model;
        final BlockPos barrel;
        final Map<String, Integer> selected = new HashMap<>(), accepted = new HashMap<>(), completed = new HashMap<>();
        LiveSettlement colony;
        long pumpCalls, scoringCalls, capturedScoringCalls, rejected, lastResolvedSequence, failedOutcomes, movesOutsideTarget, sameCellMoves;
        long initialActiveTick;

        Arm(Pair pair, String name, AgentPolicy model, BlockPos localBarrel, JsonObject matchedSociety) throws IOException {
            this.pair = pair; this.name = name; this.model = model; originalBytes = model.encode();
            prepareArena(pair.context, localBarrel);
            barrel = pair.context.getAbsolutePos(localBarrel);
            var world = pair.context.getWorld(); var start = barrel.south(2);
            world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
            world.setBlockState(start, Blocks.AIR.getDefaultState());
            world.setBlockState(start.east(2), Blocks.COAL_ORE.getDefaultState());
            world.setBlockState(start.north(4), Blocks.OAK_LOG.getDefaultState());
            for (BlockPos berry : java.util.List.of(start.south(2), start.south(4), start.west(4), start.east(4)))
                world.setBlockState(berry, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
            world.setBlockState(start.west(2), Blocks.AIR.getDefaultState());
            world.setBlockState(start.west(2).down(), Blocks.WATER.getDefaultState());
            Path file = pair.directory.resolve(name + "-colony.json");
            colony = LiveSettlement.create(world, barrel, 1, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
                colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
                id = colony.agentResidentIds().getFirst();
                var body = colony.residents().getFirst(); body.refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0);
                colony.close();
                var store = WorldTransactionStore.open(file); var state = store.state();
                var resident = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                resident.addProperty("hunger", 45); resident.addProperty("thirst", 35); resident.addProperty("fatigue", 15); resident.addProperty("health", 100);
                resident.getAsJsonObject("cargo").addProperty(PICK, 1); state.getAsJsonObject("initialItems").addProperty(PICK, 1);
                if (matchedSociety != null) state.add("society", matchedSociety.deepCopy());
                LiveSnapshotValidator.validate(state);
                store.updateState(state); // Declared matched initial inventory/body before measured callbacks begin.
                colony = LiveSettlement.open(world.getServer(), file); colony.tick(); colony.setPaused(false);
                initialActiveTick = colony.agentTick();
                verifyPhysicalReadiness();
            } catch (IOException | RuntimeException | Error failure) {
                try { colony.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } throw failure;
            }
        }
        void pump() throws IOException {
            colony.tick(); pumpCalls++; checkBalance(); recordOutcomes();
            if (!colony.agentIdle(id) || pair.calls % DECISION_INTERVAL != 0) return;
            var body = colony.residents().stream().filter(entity -> id.equals(entity.residentId())).findFirst().orElseThrow();
            var targets = model.version() == 3 ? AgentSensorV3.targets(LiveAgentView.position(body.getBlockPos()))
                    : LiveLocalAgentRuntime.sensorTargets(body.getBlockPos());
            var view = colony.observeAgent(id, targets);
            var capture = new SelectionDiagnostic.Capture();
            CandidatePolicy.Decision decision = model instanceof CandidatePolicyV3 third ? third.decide(view, capture)
                    : ((CandidatePolicyV2) model).decide(view, capture);
            scoringCalls++;
            // Same-thread scoring has returned; there is no outstanding worker or second scoring pass.
            var diagnostic = capture.snapshot();
            pair.context.assertTrue(diagnostic.complete() && diagnostic.selected() != null
                            && diagnostic.candidates().size() == decision.candidateCount() && model.sha256().equals(decision.modelHash())
                            && view.blocks().size() <= 64 && decision.candidateCount() <= 128,
                    "Actual scoring diagnostic is incomplete or violated model/observation/candidate bounds");
            capturedScoringCalls++;
            var submission = colony.submitAgent(id, decision.intent());
            selected.merge(decision.intent().kind().name(), 1, Integer::sum);
            if (submission.accepted()) accepted.merge(decision.intent().kind().name(), 1, Integer::sum); else rejected++;
            var value = pair.row("actual-scoring-and-submission"); value.addProperty("arm", name); value.addProperty("scoringCall", scoringCalls);
            var observation = JSON.toJsonTree(view).getAsJsonObject(); observation.remove("token");
            var chosen = JSON.toJsonTree(decision).getAsJsonObject(); chosen.getAsJsonObject("intent").remove("token");
            value.add("issuedObservationWithoutAuthority", observation); value.add("actualScoringDiagnostic", JSON.toJsonTree(diagnostic));
            value.add("decisionWithoutAuthority", chosen); value.add("submission", JSON.toJsonTree(submission)); pair.write(value);
        }
        void recordOutcomes() throws IOException {
            var state = colony.snapshot(); var resident = person();
            var memory = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), id,
                    state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
            for (var episode : memory.episodes()) if (episode.sequence() > lastResolvedSequence && !episode.result().equals("ACCEPTED")) {
                lastResolvedSequence = episode.sequence();
                if (episode.result().equals("COMPLETED")) {
                    completed.merge(episode.action().kind().name(), 1, Integer::sum);
                    if (episode.action().kind() == dev.genesis.core.agent.WorldAgentProtocol.Kind.MOVE) {
                        if (episode.after() == null || !episode.action().target().equals(episode.after().position())) movesOutsideTarget++;
                        if (episode.after() != null && episode.before().body().position().equals(episode.after().position())) sameCellMoves++;
                    }
                } else failedOutcomes++;
                var value = pair.row("actual-terminal-outcome"); value.addProperty("arm", name); value.add("episode", JSON.toJsonTree(episode)); pair.write(value);
            }
        }
        JsonObject person() { return colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject(); }
        JsonObject normalizedInitialState() {
            var state = colony.snapshot(); var value = new JsonObject(); var resident = person().deepCopy();
            var relative = new JsonObject();
            relative.addProperty("x", resident.get("x").getAsDouble() - barrel.getX());
            relative.addProperty("y", resident.get("y").getAsDouble() - barrel.getY());
            relative.addProperty("z", resident.get("z").getAsDouble() - barrel.getZ());
            resident.remove("x"); resident.remove("y"); resident.remove("z");
            resident.remove("lastDecision"); // Operator text embeds the deliberately different model identity.
            value.add("residentOwnInitialState", resident); value.add("relativePosition", relative);
            for (String field : new String[]{"tick", "needs", "society", "personalLearningEnabled", "initialItems", "produced", "consumed", "crafted", "imported", "exported"}) value.add(field, state.get(field).deepCopy());
            value.add("nativeInventory", JSON.toJsonTree(inventoryCounts()));
            pair.context.assertTrue(resident.get("agentSequence").getAsLong() == 0
                            && resident.get("personalLearning").isJsonNull()
                            && resident.getAsJsonObject("agentExperience").getAsJsonArray("episodes").isEmpty()
                            && resident.getAsJsonObject("spatialMemory").getAsJsonArray("cells").isEmpty(),
                    "Matched initial founder fixture contains action history or learned state");
            return value;
        }
        double need(String name) { return person().get(name).getAsDouble(); }
        long amount(String ledger, String item) { var values = colony.snapshot().getAsJsonObject(ledger); return values.has(item) ? values.get(item).getAsLong() : 0; }
        JsonObject summary(boolean full) {
            var state = colony.snapshot(); var value = new JsonObject(); value.addProperty("arm", name);
            value.addProperty("physicalPumpCalls", pumpCalls); value.addProperty("actualScoringCalls", scoringCalls); value.addProperty("capturedScoringCalls", capturedScoringCalls);
            value.addProperty("modelIdentity", LiveLocalAgentRuntime.identity(model)); value.addProperty("sensorContract", model.sensorContract());
            value.addProperty("initialActiveTick", initialActiveTick);
            value.addProperty("elapsedActiveTicks", colony.agentTick() - initialActiveTick);
            value.addProperty("rejected", rejected); value.addProperty("failedTerminalOutcomes", failedOutcomes); value.addProperty("completedMovesOutsideTarget", movesOutsideTarget);
            value.addProperty("completedMovesWithinSameCell", sameCellMoves); value.addProperty("lastRecordedTerminalSequence", lastResolvedSequence);
            value.add("selected", JSON.toJsonTree(selected)); value.add("accepted", JSON.toJsonTree(accepted)); value.add("completed", JSON.toJsonTree(completed));
            value.add("nativeInventory", JSON.toJsonTree(inventoryCounts()));
            for (String field : new String[]{"tick", "paused", "controllerId", "personalLearningEnabled", "initialItems", "produced", "consumed", "crafted", "imported", "exported"}) value.add(field, state.get(field).deepCopy());
            var resident = person();
            for (String field : new String[]{"health", "hunger", "thirst", "fatigue", "cargo", "tools", "task", "actionResult", "agentSequence", "spatialMemory"}) value.add(field, resident.get(field).deepCopy());
            value.addProperty("acceptedActionPendingAtCutoff", resident.get("agentSequence").getAsLong() > lastResolvedSequence);
            if (full) value.add("snapshot", state); return value;
        }
        void verifyPhysicalReadiness() {
            var bodies = colony.residents();
            var body = bodies.stream().filter(entity -> id.equals(entity.residentId())).findFirst().orElse(null);
            var world = pair.context.getWorld();
            pair.context.assertTrue(colony.agentDispatchAvailable() && colony.agentResidentIds().contains(id)
                            && bodies.size() == 1 && body != null && body.isAlive() && !body.isRemoved()
                            && !body.physicallyDead() && world.isChunkLoaded(body.getBlockPos())
                            && world.shouldTickEntity(body.getBlockPos()),
                    "Native pair body/chunks are not ready for a full active comparison: " + name);
        }
        void verify() {
            checkBalance(); var state = colony.snapshot();
            verifyPhysicalReadiness();
            pair.context.assertTrue(colony.agentTick() - initialActiveTick == ARM_TICKS,
                    "Native pair did not advance 600 active settlement ticks: " + name);
            pair.context.assertTrue(scoringCalls > 0 && scoringCalls == capturedScoringCalls && scoringCalls <= ARM_TICKS / DECISION_INTERVAL,
                    "Actual selection capture missing or exceeded explicit decision budget: " + name);
            pair.context.assertTrue(!accepted.isEmpty() && originalBytes.equals(model.encode())
                            && LiveLocalAgentRuntime.identity(model).equals(state.get("controllerId").getAsString())
                            && !colony.personalLearningEnabled() && colony.personalLearningState(id).isEmpty(),
                    "Frozen native arm had no accepted model action or its declared model/controller changed: " + name);
            pair.context.assertTrue(movesOutsideTarget == 0, "Completed native MOVE did not reach its requested cell: " + name);
        }
        Map<String, Long> inventoryCounts() {
            var result = new HashMap<String, Long>(); var inventory = (BarrelBlockEntity) pair.context.getWorld().getBlockEntity(barrel);
            if (inventory == null) throw new IllegalStateException("Declared barrel disappeared");
            for (int slot = 0; slot < inventory.size(); slot++) {
                var stack = inventory.getStack(slot);
                if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
            return result;
        }
        void checkBalance() {
            var state = colony.snapshot(); var expected = new HashMap<String, Long>(); var actual = inventoryCounts();
            for (String source : new String[]{"initialItems", "produced", "crafted", "imported"})
                state.getAsJsonObject(source).entrySet().forEach(entry -> expected.merge(entry.getKey(), entry.getValue().getAsLong(), Long::sum));
            for (String sink : new String[]{"consumed", "exported"})
                state.getAsJsonObject(sink).entrySet().forEach(entry -> actual.merge(entry.getKey(), entry.getValue().getAsLong(), Long::sum));
            for (var item : state.getAsJsonArray("residents")) {
                var resident = item.getAsJsonObject();
                resident.getAsJsonObject("cargo").entrySet().forEach(entry -> actual.merge(entry.getKey(), entry.getValue().getAsLong(), Long::sum));
                resident.getAsJsonObject("tools").entrySet().forEach(entry -> actual.merge(entry.getKey(), 1L, Long::sum));
            }
            actual.entrySet().removeIf(entry -> entry.getValue() == 0); expected.entrySet().removeIf(entry -> entry.getValue() == 0);
            pair.context.assertTrue(expected.equals(actual), "Native resource balance failed for " + name + ": " + expected + " versus " + actual);
        }
    }
    private static void prepareArena(TestContext context, BlockPos centre) {
        for (int x = -8; x <= 8; x++) for (int z = -8; z <= 8; z++) {
            context.setBlockState(centre.add(x, -1, z), Blocks.DIRT);
            boolean edge = Math.abs(x) == 8 || Math.abs(z) == 8;
            for (int y = 0; y < 3; y++) context.setBlockState(centre.add(x, y, z), edge ? Blocks.BEDROCK : Blocks.AIR);
            // The normal founding validator requires one clear 3x2 shelter footprint, even in AGENT mode.
            boolean foundingPlot = x >= 5 && x <= 7 && z >= -4 && z <= -3;
            if (!edge && !foundingPlot && Math.floorMod(x + 2 * z, 3) == 0)
                context.setBlockState(centre.add(x, 0, z), Blocks.SHORT_GRASS);
        }
    }
    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String sha256File(Path path) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static void writeNew(Path path, JsonObject value) throws IOException {
        Files.writeString(path, value + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }
}
