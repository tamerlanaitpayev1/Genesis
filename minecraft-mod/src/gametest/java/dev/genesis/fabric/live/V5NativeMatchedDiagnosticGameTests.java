package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.AgentFood;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentMiningAvailability;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.core.agent.AgentSensorV3;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.CandidatePolicyV3;
import dev.genesis.core.agent.CandidatePolicyV4;
import dev.genesis.core.agent.CandidatePolicyV5;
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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/** Optional four-arm mechanism diagnostic. Same weights within each V4/V5 pair; no learning promotion gate. */
public final class V5NativeMatchedDiagnosticGameTests implements FabricGameTest {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final String ZERO_HASH = "60822a46b001bb936efaaa6f9c569c0ad01f7a79cb7d2f4dce2c00170ae9a451";
    private static final String SUFFIX_HASH = "339cb6141f5062b80140eac084a4e9e709c6c38184179a0598f72fc51fd04950";
    private static final String ZERO_PROVENANCE_HASH = "00c799804b0e35ddc9b23e0c8bdfafac0badd0db9b141ef2296bcd0ad28d0351";
    private static final String SUFFIX_PROVENANCE_HASH = "d5ebf3c24e573271bf1bf9d13df01747592bd3dca62ffeaab5ce84dfaa064570";
    private static final String ZERO_PRIOR_V3_HASH = "57a1559bb1f42102341328498af2e853f79e171800c1bfe4fbc95acb6a1d1902";
    private static final String PROTOCOL = "native-v5-matched-mining-availability-v1-20261030";
    private static final String PICK = "minecraft:wooden_pickaxe", FOOD = "minecraft:sweet_berries";
    private static final double USEFUL_MEAL_RELIEF = 5.0, EFFECT_EPSILON = 1e-7;
    private static final int ARM_TICKS = 2400, DECISION_INTERVAL = 10;

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v5_matched_diagnostic", tickLimit = 2470)
    public void equalWeightV4V5PairsRecordRealMiningRefusalsWithoutClaimingLearningOrSustainability(TestContext context) throws Exception {
        new Trial(context).run();
    }

    private record Source(Path projectRoot, Path modelPath, Path provenancePath, String modelHash,
                          String provenanceHash, byte[] provenanceBytes, CandidatePolicyV4 model) { }
    private static Source readSource(TestContext context, boolean zero) throws IOException {
        String prefix = "genesis.v5Trial." + (zero ? "zero" : "suffix");
        String rootText = System.getProperty("genesis.v5Trial.projectRoot");
        String modelText = System.getProperty(prefix + "Model"), modelHash = System.getProperty(prefix + "Sha256");
        String provenanceText = System.getProperty(prefix + "Provenance"), provenanceHash = System.getProperty(prefix + "ProvenanceSha256");
        String pinnedModel = zero ? ZERO_HASH : SUFFIX_HASH, pinnedProvenance = zero ? ZERO_PROVENANCE_HASH : SUFFIX_PROVENANCE_HASH;
        if (rootText == null || modelText == null || provenanceText == null
                || !pinnedModel.equals(modelHash) || !pinnedProvenance.equals(provenanceHash))
            throw new IOException("Explicit project-local source/provenance and exact frozen V4 hashes are required; no fallback weights");
        Path root = Path.of(rootText).toRealPath();
        Path modelPath = localFile(root, modelText), provenancePath = localFile(root, provenanceText);
        Path run = root.resolve("minecraft-mod/build/gametest").toRealPath();
        if (!Files.isRegularFile(root.resolve("settings.gradle")) || !modelPath.getParent().equals(provenancePath.getParent())
                || !context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).toRealPath().startsWith(run))
            throw new IOException("Source/provenance must share their project-local run directory; test world must be in the project GameTest directory");
        byte[] bytes = boundedBytes(modelPath, AgentPolicy.MAX_MODEL_BYTES);
        byte[] provenance = boundedBytes(provenancePath, 1024 * 1024);
        if (!modelHash.equals(sha256(bytes)) || !provenanceHash.equals(sha256(provenance)))
            throw new IOException("Supplied source or provenance bytes differ from the pinned protocol");
        var model = CandidatePolicyV4.decode(new String(bytes, StandardCharsets.UTF_8));
        if (!modelHash.equals(model.sha256())) throw new IOException("Source model is not canonical V4 data");
        var parsed = JSON.fromJson(new String(provenance, StandardCharsets.UTF_8), JsonObject.class);
        if (parsed == null || !parsed.has("zeroShotHash") || !ZERO_HASH.equals(parsed.get("zeroShotHash").getAsString()))
            throw new IOException("Pinned provenance does not declare this zero-shot prior");
        var weights = model.weights();
        if (weights.length != 320 || !ZERO_PRIOR_V3_HASH.equals(CandidatePolicyV3.fromWeights(java.util.Arrays.copyOf(weights, 256)).sha256()))
            throw new IOException("V4 source lost the exact frozen V3 prefix");
        if (zero) for (int i = 256; i < weights.length; i++)
            if (Double.doubleToLongBits(weights[i]) != Double.doubleToLongBits(0.0)) throw new IOException("Zero-shot suffix is not exact positive zero");
        return new Source(root, modelPath, provenancePath, modelHash, provenanceHash, provenance, model);
    }
    private static Path localFile(Path root, String supplied) throws IOException {
        Path source = Path.of(supplied); Path resolved = (source.isAbsolute() ? source : root.resolve(source)).toRealPath();
        if (!resolved.startsWith(root) || !Files.isRegularFile(resolved)) throw new IOException("Source escapes project or is not a file");
        return resolved;
    }
    private static byte[] boundedBytes(Path path, int maximum) throws IOException {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length == 0 || bytes.length > maximum) throw new IOException("Missing or oversized explicit artifact");
            return bytes;
        }
    }
    private static void assertSameWeights(TestContext context, CandidatePolicyV4 source, CandidatePolicyV5 wrapped) {
        var before = source.weights(); var after = wrapped.weights();
        context.assertTrue(before.length == 320 && after.length == 320, "Wrong paired feature count");
        for (int i = 0; i < before.length; i++) context.assertTrue(Double.doubleToLongBits(before[i]) == Double.doubleToLongBits(after[i]),
                "Paired V5 coefficient differs from supplied V4 at " + i);
    }

    private static final class Trial implements AutoCloseable {
        static final long MAX_TRACE_BYTES = 88L * 1024 * 1024, MAX_OUTPUT_BYTES = 96L * 1024 * 1024;
        final TestContext context;
        final Source zero, suffix;
        final CandidatePolicyV5 zeroV5, suffixV5;
        final Path directory, trace;
        final Arm[] arms = new Arm[4];
        final long started = System.nanoTime();
        int calls;
        long bytes, traceWriteNanos, evidenceCheckNanos, firstWorldTick = -1, lastWorldTick = -1, observedOutputBytes, maximumObservedOutputBytes;
        boolean done, closed;

        Trial(TestContext context) throws IOException {
            this.context = context; zero = readSource(context, true); suffix = readSource(context, false);
            if (!zero.projectRoot().equals(suffix.projectRoot())) throw new IOException("Source roots differ");
            zeroV5 = CandidatePolicyV5.fromWeights(zero.model().weights()); suffixV5 = CandidatePolicyV5.fromWeights(suffix.model().weights());
            assertSameWeights(context, zero.model(), zeroV5); assertSameWeights(context, suffix.model(), suffixV5);
            directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT)
                    .resolve("genesis-v5-native-matched-diagnostic-protocol1").resolve("four-arms-direct-" + UUID.randomUUID());
            Files.createDirectories(directory); trace = directory.resolve("events.jsonl");
            try {
                writeSourceCopies();
                arms[0] = new Arm(this, "zero-v4", zero.model(), new BlockPos(12, 1, 12), null);
                var society = arms[0].colony.snapshot().getAsJsonObject("society");
                arms[1] = new Arm(this, "zero-v5", zeroV5, new BlockPos(36, 1, 12), society);
                arms[2] = new Arm(this, "suffix-v4", suffix.model(), new BlockPos(12, 1, 36), society);
                arms[3] = new Arm(this, "suffix-v5", suffixV5, new BlockPos(36, 1, 36), society);
                var matched = arms[0].normalizedInitialState();
                for (Arm arm : arms) context.assertTrue(matched.equals(arm.normalizedInitialState()), "Initial founder/body/ledger state differs: " + arm.name);
                writeNew(directory.resolve("matched-initial-state.json"), matched);
                var header = row("initial-conditions");
                header.addProperty("scope", "Four native translated finite arenas; paired exact320 weights differ only by V5 sensor/filter interface; direct synchronous scoring/submission");
                header.addProperty("limits", "2400 active ticks per arm;9600 colony calls;10-tick idle decision cadence;max960 captured selections;120wall seconds;88MiB stream plus8MiB reserve;96MiB monitored total");
                header.addProperty("declaredInputsPerArm", "Same protocol3 arena:empty barrel;own wooden pickaxe;one coal ore;one oak log;four mature berry bushes;one water;patterned grass;clear founding footprint x5..7,z-4..-3;needs45/35/15,health100;NATIVE_LONG");
                header.addProperty("arenaIsolation", "Four17x17 arenas centred12,12/36,12/12,36/36,36 in48x48;10-block interior separation,bedrock barriers,boundary and empty-person checks");
                header.addProperty("armOrder", "Rotate first arm by callback modulo4; each arm is first once per four callbacks");
                header.addProperty("founderMatching", "Same freshly initialized society/biology and relative initial body state;no action history,private weights or completed outcomes copied");
                header.addProperty("worldSeed", context.getWorld().getSeed());
                header.addProperty("randomTickSpeed", context.getWorld().getGameRules().getInt(GameRules.RANDOM_TICK_SPEED));
                header.addProperty("nativeRandomnessLimit", "Native loot/growth RNG is shared world state; translated arms and rotated callback order do not guarantee paired random draws; causal evidence concerns exact availability/filter and real submissions,not deterministic yield superiority");
                header.addProperty("sensingLimit", AgentMiningAvailability.DEFINITION);
                header.addProperty("v5FeatureContract", "Exact unchanged320 V4 coordinates and weights;separate V5 identity/catalog;filter only explicit unavailable observed mineral candidates;unknown remains offered");
                header.addProperty("timingScope", "Cumulative wall nanoseconds per arm:colony.tick including its journaling,observation,actualscoring,submission including journaling,validation excluding trace writes,candidateaudit;shared trace-write/output-check times separately. Native world/entity ticks outside callbacks are not timed. Direct server-thread diagnostic,not async latency,FPS or throughput benchmark");
                header.addProperty("usefulMealMinimumHungerRelief", USEFUL_MEAL_RELIEF);
                header.addProperty("mealAttribution", "Same protocol3 completed food episode plus exact single edible ledger delta;native hungerincrement corrected;planting excluded;potential waste reported");
                header.addProperty("workerLifecycle", "No LiveLocalAgentRuntime or inference worker created;all scoring returns synchronously. All colonies close on completion/failure;empty WAL and validated disk snapshots checked");
                header.addProperty("runtimeWorkersCreated", 0); header.addProperty("runtimeWorkersToDispose", 0);
                header.addProperty("onlineLearningEnabled", false); header.addProperty("improvementClaim", false); header.addProperty("promotionAllowed", false);
                header.addProperty("gateScope", "Diagnostic integrity only;no new or weakened learning promotion gate. Existing failed V4 training gates remain failed;raw paired outcomes cannot promote a policy");
                header.addProperty("limitations", "Independent of synthetic training layouts;finite2400 ticks,one resident per arm;not autonomous sustainability,population or generalization evidence. Physiology permits at most2 useful meals per founder in this horizon");
                header.add("sources", sourceMetadata()); header.add("arms", summaries(true));
                header.addProperty("matchedInitialStateSha256", sha256File(directory.resolve("matched-initial-state.json")));
                write(header); checkOutput();
            } catch (IOException | RuntimeException | Error failure) { fail(failure); throw failure; }
        }
        void writeSourceCopies() throws IOException {
            Files.writeString(directory.resolve("zero-v4-model.txt"), zero.model().encode(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            Files.writeString(directory.resolve("zero-v5-model.txt"), zeroV5.encode(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            Files.writeString(directory.resolve("suffix-v4-model.txt"), suffix.model().encode(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            Files.writeString(directory.resolve("suffix-v5-model.txt"), suffixV5.encode(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            Files.write(directory.resolve("zero-source-provenance.json"), zero.provenanceBytes(), StandardOpenOption.CREATE_NEW);
            Files.write(directory.resolve("suffix-source-provenance.json"), suffix.provenanceBytes(), StandardOpenOption.CREATE_NEW);
        }
        JsonObject sourceMetadata() {
            var result = new JsonObject();
            for (var entry : Map.of("zero", zero, "suffix", suffix).entrySet()) {
                var source = entry.getValue(); var value = new JsonObject();
                value.addProperty("modelFile", source.projectRoot().relativize(source.modelPath()).toString()); value.addProperty("modelSha256", source.modelHash());
                value.addProperty("provenanceFile", source.projectRoot().relativize(source.provenancePath()).toString()); value.addProperty("provenanceSha256", source.provenanceHash());
                result.add(entry.getKey(), value);
            }
            result.addProperty("zeroV5DerivedModelSha256", zeroV5.sha256()); result.addProperty("suffixV5DerivedModelSha256", suffixV5.sha256());
            result.addProperty("derivation", "V5.fromWeights(sourceV4.weights());every320 double bit compared;new model header/catalog only;no training or installation");
            return result;
        }
        void run() {
            context.runAtEveryTick(() -> {
                if (done) return;
                try {
                    if (System.nanoTime() - started > 120_000_000_000L) throw new IOException("Diagnostic exceeded120wall seconds;partial evidence retained");
                    long worldTick = context.getWorld().getTime();
                    context.assertTrue(worldTick > lastWorldTick, "Diagnostic reused a native tick");
                    if (calls == 0) firstWorldTick = worldTick;
                    lastWorldTick = worldTick; calls++;
                    int first = (calls - 1) % arms.length;
                    for (int offset = 0; offset < arms.length; offset++) arms[(first + offset) % arms.length].pump();
                    if (calls % 100 == 0) { var sample = row("actual-sample"); sample.add("arms", summaries(false)); write(sample); checkOutput(); }
                    if (System.nanoTime() - started > 120_000_000_000L) throw new IOException("Diagnostic exceeded120wall seconds during callback;partial evidence retained");
                    if (calls < ARM_TICKS) return;
                    var summary = row("unverified-measurements"); summary.add("arms", summaries(true));
                    summary.add("zeroPairV5MinusV4", pairedDelta(arms[0], arms[1]));
                    summary.add("suffixPairV5MinusV4", pairedDelta(arms[2], arms[3])); summary.add("sources", sourceMetadata());
                    summary.addProperty("improvementClaim", false); summary.addProperty("promotionAllowed", false);
                    summary.addProperty("outcome", "DIAGNOSTIC_MEASUREMENTS_PENDING_VERIFICATION");
                    summary.addProperty("scope", "Actual matched native mechanism comparison;not a new learning gate or autonomous survival claim");
                    writeNew(directory.resolve("measurements.json"), summary);
                    context.assertTrue(calls == ARM_TICKS && lastWorldTick - firstWorldTick >= ARM_TICKS - 1,
                            "Did not execute2400 distinct native callbacks");
                    for (Arm arm : arms) { context.assertTrue(arm.pumpCalls == ARM_TICKS, "Mismatched arm horizon"); arm.verify(); }
                    assertSameWeights(context, zero.model(), zeroV5); assertSameWeights(context, suffix.model(), suffixV5);
                    readSource(context, true); readSource(context, false); // Revalidates exact pinned model/provenance bytes after execution.
                    close();
                    var verification = row("mechanism-verified-and-colonies-closed"); var files = new JsonObject();
                    for (Arm arm : arms) {
                        Path path = directory.resolve(arm.name + "-colony.json"); var retained = WorldTransactionStore.open(path);
                        context.assertTrue(retained.pending().isEmpty(), "Closed diagnostic retains pending operations: " + arm.name);
                        LiveSnapshotValidator.validate(retained.state()); files.addProperty(arm.name + "ClosedSnapshotSha256", sha256File(path));
                        String modelHash = sha256File(directory.resolve(arm.name + "-model.txt"));
                        context.assertTrue(arm.model.sha256().equals(modelHash), "Retained canonical model bytes differ: " + arm.name);
                        files.addProperty(arm.name + "ModelSha256", modelHash);
                    }
                    context.assertTrue(zero.provenanceHash().equals(sha256File(directory.resolve("zero-source-provenance.json")))
                                    && suffix.provenanceHash().equals(sha256File(directory.resolve("suffix-source-provenance.json"))), "Retained provenance differs");
                    summary.addProperty("phase", "verified-measured-summary"); summary.addProperty("outcome", "DIAGNOSTIC_COMPLETE_NO_PROMOTION");
                    summary.addProperty("traceWriteNanos", traceWriteNanos); summary.addProperty("outputCheckNanos", evidenceCheckNanos);
                    writeNew(directory.resolve("summary.json"), summary);
                    verification.addProperty("mechanismVerified", true); verification.addProperty("improvementClaim", false); verification.addProperty("promotionAllowed", false);
                    verification.addProperty("runtimeWorkersCreated", 0); verification.addProperty("runtimeWorkersDisposed", 0); verification.addProperty("coloniesClosed", 4);
                    verification.addProperty("activeColonyCalls", 9600); verification.addProperty("traceSha256", sha256File(trace)); verification.addProperty("traceBytes", bytes);
                    verification.addProperty("summarySha256", sha256File(directory.resolve("summary.json")));
                    verification.addProperty("matchedInitialStateSha256", sha256File(directory.resolve("matched-initial-state.json"))); verification.add("retainedFiles", files);
                    checkOutput(); verification.addProperty("retainedBytesBeforeVerificationFile", observedOutputBytes);
                    verification.addProperty("maximumObservedRetainedBytesBeforeVerificationFile", maximumObservedOutputBytes);
                    writeNew(directory.resolve("verification.json"), verification); checkOutput();
                    if (System.nanoTime() - started > 120_000_000_000L) throw new IOException("Diagnostic verification exceeded120wall seconds;partial evidence retained");
                    context.assertTrue(summary.equals(JSON.fromJson(Files.readString(directory.resolve("summary.json")), JsonObject.class))
                                    && verification.equals(JSON.fromJson(Files.readString(directory.resolve("verification.json")), JsonObject.class))
                                    && bytes > 0 && Files.size(trace) == bytes && !Files.exists(directory.resolve("failure.json")), "Diagnostic evidence missing or changed");
                    done = true; context.complete();
                } catch (Exception failure) { done = true; fail(failure); throw new RuntimeException(failure); }
                catch (Error failure) { done = true; fail(failure); throw failure; }
            });
            context.runAtTick(2450, () -> { if (done) return; done = true;
                var failure = new IllegalStateException("V5 diagnostic reached explicit tick limit"); fail(failure); throw failure; });
        }
        JsonObject summaries(boolean full) { var result = new JsonObject(); for (Arm arm : arms) result.add(arm.name, arm.summary(full)); return result; }
        JsonObject pairedDelta(Arm before, Arm after) {
            var value = new JsonObject(); value.addProperty("weightsEqualBitwise", true);
            value.addProperty("v4ModelIdentity", LiveLocalAgentRuntime.identity(before.model)); value.addProperty("v5ModelIdentity", LiveLocalAgentRuntime.identity(after.model));
            value.addProperty("miningUnavailableRejections", after.miningUnavailable - before.miningUnavailable);
            value.addProperty("acceptedHarvest", after.accepted.getOrDefault("HARVEST", 0) - before.accepted.getOrDefault("HARVEST", 0));
            value.addProperty("completedHarvest", after.completed.getOrDefault("HARVEST", 0) - before.completed.getOrDefault("HARVEST", 0));
            value.addProperty("coalProduced", after.amount("produced", "minecraft:coal") - before.amount("produced", "minecraft:coal"));
            value.addProperty("foodProduced", after.amount("produced", FOOD) - before.amount("produced", FOOD));
            value.addProperty("actualMeals", after.meals - before.meals); value.addProperty("usefulMeals", after.usefulMeals - before.usefulMeals);
            value.addProperty("usefulHungerRelief", after.usefulRelief - before.usefulRelief); value.addProperty("aliveCount", after.aliveCount() - before.aliveCount());
            value.addProperty("aliveActiveTicks", after.aliveActiveTicks - before.aliveActiveTicks); value.addProperty("minimumHealth", after.minimumHealth - before.minimumHealth);
            for (String need : new String[]{"health", "hunger", "thirst", "fatigue"}) value.addProperty("final" + need, after.need(need) - before.need(need));
            value.addProperty("scope", "Signed raw paired differences only;no threshold,promotion,learning gain or sustainability inference"); return value;
        }
        JsonObject row(String phase) {
            var value = new JsonObject(); value.addProperty("protocol", PROTOCOL); value.addProperty("phase", phase); value.addProperty("trialTickCalls", calls);
            value.addProperty("worldTime", context.getWorld().getTime()); value.addProperty("firstPumpWorldTick", firstWorldTick); value.addProperty("lastPumpWorldTick", lastWorldTick);
            value.addProperty("elapsedPumpWorldTicks", calls == 0 ? 0 : lastWorldTick - firstWorldTick);
            value.addProperty("elapsedWallSeconds", (System.nanoTime() - started) / 1_000_000_000.0);
            value.addProperty("lastCheckedOutputBytes", observedOutputBytes); value.addProperty("maximumCheckedOutputBytes", maximumObservedOutputBytes); return value;
        }
        void write(JsonObject value) throws IOException {
            long begin = System.nanoTime();
            try {
                byte[] line = (value + "\n").getBytes(StandardCharsets.UTF_8);
                if (bytes + line.length > MAX_TRACE_BYTES) throw new IOException("Trace reached88MiB;reserved8MiB retained for bounded other evidence");
                Files.write(trace, line, bytes == 0 ? new StandardOpenOption[]{StandardOpenOption.CREATE_NEW} : new StandardOpenOption[]{StandardOpenOption.APPEND}); bytes += line.length;
            } finally { traceWriteNanos += System.nanoTime() - begin; }
        }
        void checkOutput() throws IOException {
            long begin = System.nanoTime();
            try (var paths = Files.walk(directory, 2)) {
                var retained = paths.limit(65).toList();
                if (retained.size() > 64) throw new IOException("Unexpected diagnostic file count;stop rather than expand retention scan");
                long total = 0;
                for (Path path : retained) {
                    if (Files.isSymbolicLink(path)) throw new IOException("Unexpected symlink in isolated output");
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) total = Math.addExact(total, Files.size(path));
                }
                observedOutputBytes = total; maximumObservedOutputBytes = Math.max(maximumObservedOutputBytes, total);
                if (total > MAX_OUTPUT_BYTES || total - bytes > 8L * 1024 * 1024)
                    throw new IOException("Diagnostic total/reserved output bound exceeded;partial evidence retained without expansion");
            } finally { evidenceCheckNanos += System.nanoTime() - begin; }
        }
        void fail(Throwable failure) {
            try { var value = row("failed"); value.addProperty("type", failure.getClass().getName());
                String message = String.valueOf(failure.getMessage()); value.addProperty("message", message.substring(0, Math.min(1024, message.length())));
                value.addProperty("improvementClaim", false); value.addProperty("promotionAllowed", false); value.addProperty("outcome", "DIAGNOSTIC_FAILED_PARTIAL_EVIDENCE_RETAINED");
                writeNew(directory.resolve("failure.json"), value);
            } catch (Exception error) { failure.addSuppressed(error); }
            try { close(); } catch (Exception error) { failure.addSuppressed(error); }
        }
        @Override public void close() throws IOException {
            if (closed) return; IOException failure = null;
            for (Arm arm : arms) if (arm != null) try { arm.colony.close(); }
            catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            if (failure != null) throw failure; closed = true;
        }
    }

    private static final class Arm {
        final Trial pair;
        final String name, id, originalBytes;
        final AgentPolicy model;
        final BlockPos barrel;
        final Map<String, Integer> selected = new HashMap<>(), accepted = new HashMap<>(), completed = new HashMap<>();
        LiveSettlement colony;
        long pumpCalls, scoringCalls, capturedScoringCalls, rejected, lastResolvedSequence, failedOutcomes, movesOutsideTarget, sameCellMoves;
        long initialActiveTick;
        long miningUnavailable, consecutiveMiningUnavailable, maximumConsecutiveMiningUnavailable;
        long observedAvailableMining, observedUnavailableMining, observedUnknownMining, observedMiningCandidateCount, filteredCandidateCount;
        long physicsNanos, observationNanos, scoringNanos, submissionNanos, validationNanos, candidateAuditNanos;
        String lastMiningRefusalTarget = "";
        final Map<String, Long> rejectionReasons = new HashMap<>(), miningRefusalsByRelativeTarget = new HashMap<>();
        final Map<String, Integer> acceptedHarvestBlocks = new HashMap<>(), completedHarvestBlocks = new HashMap<>(), harvestTerminalResults = new HashMap<>();
        final Map<Long, String> pendingHarvestBlocks = new HashMap<>();
        long meals, usefulMeals, nonMealEdibleConsumption, aliveActiveTicks, deathActiveTick = -1;
        double totalRelief, usefulRelief, wastedPotential, subthresholdRelief, minimumHealth = 100;
        final Map<String, Long> mealItems = new HashMap<>(), previousConsumed = new HashMap<>();
        boolean everDied;

        Arm(Trial pair, String name, AgentPolicy model, BlockPos localBarrel, JsonObject matchedSociety) throws IOException {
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
                pair.context.assertTrue(aliveCount() == 1, "Initial trial founder must be alive");
                for (String food : AgentFood.items()) previousConsumed.put(food, amount("consumed", food));
            } catch (IOException | RuntimeException | Error failure) {
                try { colony.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } throw failure;
            }
        }
        void pump() throws IOException {
            double hungerBeforeTick = need("hunger");
            long activeBefore = colony.agentTick();
            long physicsStart = System.nanoTime();
            colony.tick(); pumpCalls++; physicsNanos += System.nanoTime() - physicsStart;
            long validationStart = System.nanoTime(), validationIoStart = pair.traceWriteNanos;
            pair.context.assertTrue(colony.agentTick() == activeBefore + 1, "Native arm skipped an active tick: " + name);
            verifyPhysicalReadiness();
            minimumHealth = Math.min(minimumHealth, need("health"));
            if (aliveCount() == 1) aliveActiveTicks++;
            checkBalance(); recordOutcomes(hungerBeforeTick);
            validationNanos += Math.max(0, System.nanoTime() - validationStart - (pair.traceWriteNanos - validationIoStart));
            if (!colony.agentIdle(id) || pair.calls % DECISION_INTERVAL != 0) return;
            var body = colony.residents().stream().filter(entity -> id.equals(entity.residentId())).findFirst().orElseThrow();
            var targets = AgentSensorV3.targets(LiveAgentView.position(body.getBlockPos()));
            long observationStart = System.nanoTime();
            var view = model.version() == 5 ? colony.observeAgentV5(id, targets) : colony.observeAgent(id, targets);
            observationNanos += System.nanoTime() - observationStart;
            pair.context.assertTrue(view.localPeople().isEmpty(), "Finite comparison arm observed another person; isolation violated: " + name);
            var capture = new SelectionDiagnostic.Capture();
            long scoringStart = System.nanoTime();
            CandidatePolicy.Decision decision = model instanceof CandidatePolicyV5 fifth ? fifth.decide(view, capture)
                    : ((CandidatePolicyV4) model).decide(view, capture);
            scoringNanos += System.nanoTime() - scoringStart; scoringCalls++;
            // Same-thread scoring has returned; there is no outstanding worker or second scoring pass.
            var diagnostic = capture.snapshot();
            pair.context.assertTrue(diagnostic.complete() && diagnostic.selected() != null
                            && diagnostic.candidates().size() == decision.candidateCount() && model.sha256().equals(decision.modelHash())
                            && view.blocks().size() <= 64 && decision.candidateCount() <= 128,
                    "Actual scoring diagnostic is incomplete or violated model/observation/candidate bounds");
            capturedScoringCalls++;
            var availabilityAudit = auditAvailability(view, diagnostic);
            long submissionStart = System.nanoTime();
            var submission = colony.submitAgent(id, decision.intent());
            submissionNanos += System.nanoTime() - submissionStart;
            selected.merge(decision.intent().kind().name(), 1, Integer::sum);
            if (submission.accepted()) {
                accepted.merge(decision.intent().kind().name(), 1, Integer::sum);
                if (decision.intent().kind() == WorldAgentProtocol.Kind.HARVEST) {
                    String blockId = view.blocks().stream().filter(c -> c.position().equals(decision.intent().target())).findFirst().orElseThrow().blockId();
                    acceptedHarvestBlocks.merge(blockId, 1, Integer::sum); pendingHarvestBlocks.put(decision.intent().sequence(), blockId);
                }
            } else { rejected++; rejectionReasons.merge(submission.reason(), 1L, Long::sum); }
            if (!submission.accepted() && submission.reason().equals("MINING_UNAVAILABLE")) {
                miningUnavailable++; var target = decision.intent().target();
                pair.context.assertTrue(target != null, "Native mining refusal has no target");
                String key = (target.x() - barrel.getX()) + "," + (target.y() - barrel.getY()) + "," + (target.z() - barrel.getZ());
                miningRefusalsByRelativeTarget.merge(key, 1L, Long::sum);
                consecutiveMiningUnavailable = key.equals(lastMiningRefusalTarget) ? consecutiveMiningUnavailable + 1 : 1;
                maximumConsecutiveMiningUnavailable = Math.max(maximumConsecutiveMiningUnavailable, consecutiveMiningUnavailable);
                lastMiningRefusalTarget = key;
            } else { consecutiveMiningUnavailable = 0; lastMiningRefusalTarget = ""; }
            var value = pair.row("actual-scoring-and-submission"); value.addProperty("arm", name); value.addProperty("scoringCall", scoringCalls);
            var observation = JSON.toJsonTree(view).getAsJsonObject(); observation.remove("token");
            var chosen = JSON.toJsonTree(decision).getAsJsonObject(); chosen.getAsJsonObject("intent").remove("token");
            value.add("issuedObservationWithoutAuthority", observation); value.add("actualScoringDiagnostic", JSON.toJsonTree(diagnostic));
            value.add("decisionWithoutAuthority", chosen); value.add("submission", JSON.toJsonTree(submission));
            value.add("observedAvailabilityAudit", availabilityAudit);
            var pose = new JsonObject(); pose.addProperty("x", body.getX()); pose.addProperty("y", body.getY()); pose.addProperty("z", body.getZ());
            value.add("actualFractionalNativeBodyPositionAtSubmission", pose);
            value.addProperty("sameTargetConsecutiveMiningRefusals", consecutiveMiningUnavailable); pair.write(value);
        }
        /** Reconstructs only the issued V4 choices; this evaluator neither reads hidden blocks nor scores/chooses again. */
        JsonObject auditAvailability(WorldAgentProtocol.Observation view, SelectionDiagnostic.Snapshot diagnostic) {
            long start = System.nanoTime(); long available = 0, unavailable = 0, unknown = 0;
            int actualCandidateCount = diagnostic.candidates().size();
            var cells = new HashMap<WorldAgentProtocol.Position, WorldAgentProtocol.SeenBlock>();
            for (var block : view.blocks()) {
                cells.put(block.position(), block);
                if (!AgentMiningAvailability.target(block)) continue;
                switch (AgentMiningAvailability.status(block)) {
                    case AVAILABLE -> available++;
                    case UNAVAILABLE -> unavailable++;
                    case UNKNOWN -> unknown++;
                }
            }
            var original = CandidatePolicyV4.candidates(view); long miningCandidates = 0, removed = 0;
            for (var action : original) if (action.kind() == WorldAgentProtocol.Kind.HARVEST
                    && AgentMiningAvailability.target(cells.get(action.target()))) {
                miningCandidates++;
                if (model.version() == 5 && AgentMiningAvailability.status(cells.get(action.target())) == AgentMiningAvailability.Status.UNAVAILABLE) removed++;
            }
            pair.context.assertTrue(model.version() != 5 || available + unavailable <= AgentMiningAvailability.MAX_PROBES,
                    "V5 issued too many known native mining facts");
            pair.context.assertTrue(actualCandidateCount == original.size() - removed, "Actual V5 candidates differ beyond declared observed-unavailable filter");
            var expectedActions = original.stream().filter(action -> model.version() != 5 || action.kind() != WorldAgentProtocol.Kind.HARVEST
                            || AgentMiningAvailability.status(cells.get(action.target())) != AgentMiningAvailability.Status.UNAVAILABLE)
                    .map(action -> new AgentExperience.Action(action.kind(), action.target(), action.resourceId(), action.count())).toList();
            pair.context.assertTrue(expectedActions.equals(diagnostic.candidates().stream().map(SelectionDiagnostic.Candidate::action).toList()),
                    "Actual scored candidate identities/order differ beyond the declared filter");
            observedAvailableMining += available; observedUnavailableMining += unavailable; observedUnknownMining += unknown;
            observedMiningCandidateCount += miningCandidates; filteredCandidateCount += removed;
            var result = new JsonObject(); result.addProperty("v5Sensor", model.version() == 5);
            result.addProperty("availableVisibleMiningTargets", available); result.addProperty("unavailableVisibleMiningTargets", unavailable);
            result.addProperty("unknownVisibleMiningTargetsIncludingMissingMarker", unknown);
            result.addProperty("v4CandidatesFromSameIssuedView", original.size()); result.addProperty("miningCandidatesFromSameIssuedView", miningCandidates);
            result.addProperty("explicitUnavailableCandidatesFiltered", removed); result.addProperty("actualScoredCandidateCount", actualCandidateCount);
            candidateAuditNanos += System.nanoTime() - start; return result;
        }
        void recordOutcomes(double hungerBeforeTick) throws IOException {
            var state = colony.snapshot(); var resident = person();
            var memory = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), id,
                    state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
            var mealEpisodes = new java.util.ArrayList<AgentExperience.Episode>();
            for (var episode : memory.episodes()) if (episode.sequence() > lastResolvedSequence && !episode.result().equals("ACCEPTED")) {
                lastResolvedSequence = episode.sequence();
                if (episode.action().kind() == WorldAgentProtocol.Kind.HARVEST) {
                    String blockId = pendingHarvestBlocks.remove(episode.sequence());
                    pair.context.assertTrue(blockId != null, "Terminal harvest lacks its actual accepted block identity");
                    harvestTerminalResults.merge(episode.result(), 1, Integer::sum);
                    if (episode.result().equals("COMPLETED")) completedHarvestBlocks.merge(blockId, 1, Integer::sum);
                }
                if (episode.result().equals("COMPLETED")) {
                    completed.merge(episode.action().kind().name(), 1, Integer::sum);
                    if (episode.action().kind() == WorldAgentProtocol.Kind.EAT
                            || episode.action().kind() == WorldAgentProtocol.Kind.EAT_CARRIED) mealEpisodes.add(episode);
                    if (episode.action().kind() == dev.genesis.core.agent.WorldAgentProtocol.Kind.MOVE) {
                        if (episode.after() == null || !episode.action().target().equals(episode.after().position())) movesOutsideTarget++;
                        if (episode.after() != null && episode.before().body().position().equals(episode.after().position())) sameCellMoves++;
                    }
                } else failedOutcomes++;
                var value = pair.row("actual-terminal-outcome"); value.addProperty("arm", name); value.add("episode", JSON.toJsonTree(episode));
                value.addProperty("actualNativeDecisionDetail", resident.get("lastDecision").getAsString()); pair.write(value);
            }
            accountFood(mealEpisodes, hungerBeforeTick);
        }
        void accountFood(java.util.List<AgentExperience.Episode> mealEpisodes, double hungerBeforeTick) throws IOException {
            var delta = new HashMap<String, Long>();
            long units = 0;
            for (String food : AgentFood.items()) {
                long now = amount("consumed", food), change = now - previousConsumed.getOrDefault(food, 0L);
                pair.context.assertTrue(change >= 0, "Consumed food ledger regressed: " + name);
                previousConsumed.put(food, now);
                if (change > 0) { delta.put(food, change); units += change; }
            }
            pair.context.assertTrue(mealEpisodes.size() <= 1, "Multiple terminal meals appeared in one active tick");
            if (mealEpisodes.isEmpty()) { nonMealEdibleConsumption += units; return; }
            pair.context.assertTrue(units == 1 && delta.size() == 1, "Completed meal must consume exactly one real edible item in the same active tick");
            String food = delta.keySet().iterator().next();
            var episode = mealEpisodes.getFirst();
            if (episode.action().kind() == WorldAgentProtocol.Kind.EAT_CARRIED) {
                pair.context.assertTrue(food.equals(episode.action().resourceId()) && episode.after() != null
                                && episode.accepted().cargo().getOrDefault(food, 0) - episode.after().cargo().getOrDefault(food, 0) == 1,
                        "Own meal did not remove its exact accepted own cargo item");
            }
            double potential = AgentFood.hungerReduction(food);
            double noMealHunger = Math.min(100, hungerBeforeTick + colony.needsConfig().hungerPerTick());
            double actualRelief = noMealHunger - need("hunger");
            double expectedRelief = Math.min(potential, noMealHunger);
            pair.context.assertTrue(actualRelief >= -EFFECT_EPSILON && actualRelief <= potential + EFFECT_EPSILON
                            && Math.abs(actualRelief - expectedRelief) <= EFFECT_EPSILON,
                    "Completed food did not apply its exact native hunger effect: " + name);
            actualRelief = Math.max(0, Math.min(potential, actualRelief));
            boolean useful = actualRelief >= USEFUL_MEAL_RELIEF;
            meals++; mealItems.merge(food, 1L, Long::sum); totalRelief += actualRelief;
            wastedPotential += potential - actualRelief;
            if (useful) { usefulMeals++; usefulRelief += actualRelief; } else subthresholdRelief += actualRelief;
            var value = pair.row("actual-completed-meal-effect"); value.addProperty("arm", name);
            value.addProperty("sequence", episode.sequence()); value.addProperty("kind", episode.action().kind().name());
            value.addProperty("food", food); value.addProperty("actualConsumedUnits", 1);
            value.addProperty("hungerBeforeActiveTick", hungerBeforeTick); value.addProperty("hungerAfterActiveTick", need("hunger"));
            value.addProperty("nativeHungerIncrement", colony.needsConfig().hungerPerTick());
            value.addProperty("potentialRelief", potential); value.addProperty("attributableRelief", actualRelief);
            value.addProperty("wastedPotential", potential - actualRelief); value.addProperty("useful", useful);
            value.addProperty("usefulThreshold", USEFUL_MEAL_RELIEF); pair.write(value);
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
        int aliveCount() { return need("health") > 0 && colony.agentResidentIds().contains(id) ? 1 : 0; }
        double need(String name) { return person().get(name).getAsDouble(); }
        long amount(String ledger, String item) { var values = colony.snapshot().getAsJsonObject(ledger); return values.has(item) ? values.get(item).getAsLong() : 0; }
        JsonObject summary(boolean full) {
            var state = colony.snapshot(); var value = new JsonObject(); value.addProperty("arm", name);
            value.addProperty("physicalPumpCalls", pumpCalls); value.addProperty("actualScoringCalls", scoringCalls); value.addProperty("capturedScoringCalls", capturedScoringCalls);
            value.addProperty("modelIdentity", LiveLocalAgentRuntime.identity(model)); value.addProperty("sensorContract", model.sensorContract());
            value.addProperty("initialActiveTick", initialActiveTick);
            value.addProperty("elapsedActiveTicks", colony.agentTick() - initialActiveTick);
            value.addProperty("miningUnavailableRejections", miningUnavailable); value.add("allNativeRejectionReasons", JSON.toJsonTree(rejectionReasons));
            value.add("miningUnavailableByRelativeTarget", JSON.toJsonTree(miningRefusalsByRelativeTarget));
            value.addProperty("repeatedMiningRefusalsBeyondFirstPerTarget", miningRefusalsByRelativeTarget.values().stream().mapToLong(n -> Math.max(0, n - 1)).sum());
            value.addProperty("maximumConsecutiveMiningRefusalsSameTarget", maximumConsecutiveMiningUnavailable);
            value.add("acceptedHarvestBlockIds", JSON.toJsonTree(acceptedHarvestBlocks)); value.add("completedHarvestBlockIds", JSON.toJsonTree(completedHarvestBlocks));
            value.add("harvestTerminalResults", JSON.toJsonTree(harvestTerminalResults)); value.addProperty("acceptedHarvestStillPending", pendingHarvestBlocks.size());
            value.addProperty("observedAvailableMiningTargetOccurrences", observedAvailableMining); value.addProperty("observedUnavailableMiningTargetOccurrences", observedUnavailableMining);
            value.addProperty("observedUnknownMiningTargetOccurrences", observedUnknownMining); value.addProperty("observedMiningCandidateOccurrences", observedMiningCandidateCount);
            value.addProperty("filteredCandidateOccurrences", filteredCandidateCount);
            var timing = new JsonObject(); timing.addProperty("colonyTickAndItsJournalingNanos", physicsNanos); timing.addProperty("observationNanos", observationNanos);
            timing.addProperty("actualScoringNanos", scoringNanos); timing.addProperty("submissionAndItsJournalingNanos", submissionNanos);
            timing.addProperty("validationExcludingTraceWritesNanos", validationNanos); timing.addProperty("candidateAuditNanos", candidateAuditNanos);
            value.add("cumulativeMeasuredPhaseTiming", timing);
            value.addProperty("rejected", rejected); value.addProperty("failedTerminalOutcomes", failedOutcomes); value.addProperty("completedMovesOutsideTarget", movesOutsideTarget);
            value.addProperty("completedMovesWithinSameCell", sameCellMoves); value.addProperty("lastRecordedTerminalSequence", lastResolvedSequence);
            value.add("selected", JSON.toJsonTree(selected)); value.add("accepted", JSON.toJsonTree(accepted)); value.add("completed", JSON.toJsonTree(completed));
            value.addProperty("actualCompletedMeals", meals); value.addProperty("usefulCompletedMeals", usefulMeals);
            value.addProperty("totalAttributableHungerRelief", totalRelief); value.addProperty("totalUsefulHungerRelief", usefulRelief);
            value.addProperty("wastedPotentialHungerRelief", wastedPotential); value.addProperty("subthresholdMealRelief", subthresholdRelief);
            value.addProperty("nonMealEdibleConsumption", nonMealEdibleConsumption); value.add("actualMealItems", JSON.toJsonTree(mealItems));
            value.addProperty("aliveCount", aliveCount()); value.addProperty("aliveActiveTicks", aliveActiveTicks);
            value.addProperty("minimumHealth", minimumHealth); value.addProperty("deathActiveTick", deathActiveTick);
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
            pair.context.assertTrue(colony.agentDispatchAvailable() && world.isChunkLoaded(barrel) && world.shouldTickEntity(barrel),
                    "Native arm stockpile/chunks are not active: " + name);
            if (aliveCount() == 1) {
                var position = body == null ? barrel : body.getBlockPos();
                pair.context.assertTrue(Math.abs(position.getX() - barrel.getX()) <= 7
                                && Math.abs(position.getZ() - barrel.getZ()) <= 7
                                && position.getY() >= barrel.getY() - 1 && position.getY() <= barrel.getY() + 2,
                        "Native founder escaped the declared finite arena: " + name);
                pair.context.assertTrue(!everDied && bodies.size() == 1 && body != null && body.isAlive() && !body.isRemoved()
                                && !body.physicallyDead() && world.isChunkLoaded(body.getBlockPos()) && world.shouldTickEntity(body.getBlockPos()),
                        "Living native body missing, non-ticking or resurrected: " + name);
            } else {
                if (!everDied) deathActiveTick = colony.agentTick() - initialActiveTick;
                everDied = true;
                pair.context.assertTrue(need("health") <= 0 && !colony.agentResidentIds().contains(id)
                                && (body == null || !body.isAlive() || body.isRemoved() || body.physicallyDead()),
                        "Dead native founder retained an active body or agent dispatch: " + name);
            }
        }
        void verify() {
            checkBalance(); var state = colony.snapshot();
            verifyPhysicalReadiness();
            pair.context.assertTrue(colony.agentTick() - initialActiveTick == ARM_TICKS,
                    "Native arm did not advance 2400 active settlement ticks: " + name);
            pair.context.assertTrue((scoringCalls > 0 || everDied) && scoringCalls == capturedScoringCalls && scoringCalls <= ARM_TICKS / DECISION_INTERVAL,
                    "Actual selection capture missing or exceeded explicit decision budget: " + name);
            pair.context.assertTrue((!accepted.isEmpty() || everDied) && originalBytes.equals(model.encode())
                            && LiveLocalAgentRuntime.identity(model).equals(state.get("controllerId").getAsString())
                            && !colony.personalLearningEnabled() && colony.personalLearningState(id).isEmpty(),
                    "Frozen native arm had no accepted model action or its declared model/controller changed: " + name);
            pair.context.assertTrue(selected.values().stream().mapToLong(Integer::longValue).sum() == scoringCalls
                            && accepted.values().stream().mapToLong(Integer::longValue).sum() + rejected == scoringCalls
                            && rejectionReasons.values().stream().mapToLong(Long::longValue).sum() == rejected
                            && miningUnavailable == rejectionReasons.getOrDefault("MINING_UNAVAILABLE", 0L),
                    "Submission/rejection accounting differs from actual captured scoring calls: " + name);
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
