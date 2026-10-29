package dev.genesis.ai;

import dev.genesis.core.agent.*;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Diagnostic comparison on previously inspected worlds. No training, fresh test evidence or model promotion. */
public final class PhysicalAgentGeometryProbeV3 {
    static final List<Long> SEEDS = List.of(3_900_001L, 3_900_002L, 3_900_003L, 3_900_004L,
            4_100_001L, 4_100_002L, 4_100_003L, 4_100_004L);
    static final int ACTIONS_PER_EPISODE = 96, MAX_TOTAL_ACTIONS = 4_608;
    static final Set<String> WORLD_REVISIONS = Set.of("old-diagnostic", "corrected-grass", "corrected-steps");
    static final List<String> CANDIDATE_COLUMNS = List.of("kind", "targetOffsetFromBefore", "itemOrNull", "count", "baseEqualsTotalScore", "observedBlockIndexOrNull");
    private PhysicalAgentGeometryProbeV3() { }

    public static void main(String[] args) throws IOException { run(args, System.out); }
    public static int run(String[] args, PrintStream output) throws IOException {
        if (args.length == 1 && args[0].equals("--help")) {
            output.println("probe-physical-v3-geometry --out PROJECT_PATH --world-revision old-diagnostic|corrected-grass|corrected-steps --expected-sensor-contract CONTRACT [or --expected-sensor-hash BYTECODE_SHA256] [--timeout-seconds 180 --v2 PROJECT_MODEL_PATH]; seen seeds only, 4608 actions maximum, no training or promotion"); return 0;
        }
        var flags = options(args); int seconds = Integer.parseInt(flags.getOrDefault("--timeout-seconds", "180"));
        if (seconds < 1 || seconds > 180) throw new IllegalArgumentException("Geometry probe deadline must be 1..180 seconds");
        String worldRevision = flags.get("--world-revision");
        if (!WORLD_REVISIONS.contains(worldRevision == null ? "" : worldRevision)) throw new IllegalArgumentException("Choose an explicit supported --world-revision");
        requireExpectedSensor(flags);
        Path project = Path.of("").toAbsolutePath().normalize();
        Path destination = local(project, flags.getOrDefault("--out", "runs/geometry-probe-" + System.currentTimeMillis()));
        Path source = local(project, flags.getOrDefault("--v2", "minecraft-mod/src/main/resources/data/genesis/agent/local-policy-v2.txt"));
        if (Files.exists(destination)) throw new IOException("Output exists; preserve previous evidence");
        if (Files.size(source) > AgentPolicy.MAX_MODEL_BYTES) throw new IOException("Oversized baseline");
        CandidatePolicyV2 baseline = CandidatePolicyV2.decode(Files.readString(source, StandardCharsets.UTF_8));
        if (!baseline.sha256().equals(PhysicalAgentTrainingV3.BASELINE_SHA)) throw new IOException("Expected pinned packaged V2 artifact");
        CandidatePolicyV3 zeroShot = warm(baseline);
        Files.createDirectories(destination.getParent()); Files.createDirectory(destination);
        var budget = new PhysicalAgentTrainingV3.Budget(seconds);
        try {
            var report = new LinkedHashMap<String, Object>();
            try (var transitions = Files.newBufferedWriter(destination.resolve("transitions.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
             var episodes = Files.newBufferedWriter(destination.resolve("episodes.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
                write(destination.resolve("provenance.json"), provenance(baseline, zeroShot, seconds, worldRevision, flags), budget);
                text(destination.resolve("baseline-v2-model.txt"), baseline.encode(), budget);
                text(destination.resolve("zero-shot-v3-model.txt"), zeroShot.encode(), budget);
                var baselineRows = evaluate(baseline, "v2", worldRevision, budget, transitions, episodes, output);
                var zeroRows = evaluate(zeroShot, "zero-shot-v3", worldRevision, budget, transitions, episodes, output);
                report.put("scope", "Synthetic geometry/candidate diagnostic on previously inspected seeds only; no untouched test or native evidence");
                report.put("baseline", PhysicalAgentTrainingV3.totals(baselineRows)); report.put("zeroShot", PhysicalAgentTrainingV3.totals(zeroRows));
                report.put("worldRevision", worldRevision);
                report.put("baselineEpisodes", baselineRows); report.put("zeroShotEpisodes", zeroRows);
                report.put("seenSeedGroups", List.of(group(baselineRows, zeroRows, 3_900_001L, 3_900_004L), group(baselineRows, zeroRows, 4_100_001L, 4_100_004L)));
                report.put("unchangedGateArithmeticOnSeenSeeds", PhysicalAgentTrainingV3.eligible(PhysicalAgentTrainingV3.totals(baselineRows), PhysicalAgentTrainingV3.totals(zeroRows)));
                report.put("eligibleForNativeEvaluation", false); report.put("promotionPerformed", false); report.put("trainingUpdates", 0);
                report.put("baselineHash", baseline.sha256()); report.put("zeroShotHash", zeroShot.sha256()); report.put("totalActions", budget.steps);
                report.put("comparisonBudget", "Same maximum action count, not equal time. Actual ticks and needs are reported; short-run survival and limited synthetic terrain are weak evidence.");
                report.put("replayLimit", "Actual considered scores and selected observed block are retained; full issued view, every candidate feature vector and native asynchronous execution are not. No complete candidate replay claim.");
            }
            // Successful closure of BOTH streams precedes any completed marker or final summary.
            write(destination.resolve("metrics.json"), report, budget);
            write(destination.resolve("verification.json"), Map.of("completed", true, "baselineEpisodes", ((List<?>) report.get("baselineEpisodes")).size(), "zeroShotEpisodes", ((List<?>) report.get("zeroShotEpisodes")).size(),
                    "totalActions", budget.steps, "trainingUpdates", 0, "eligibleForNativeEvaluation", false, "promotionPerformed", false), budget);
            output.println("Geometry probe completed: " + budget.steps + " synthetic actions on seen seeds; no training or promotion.");
            return 0;
        } catch (IOException | RuntimeException failure) {
            try { Files.writeString(destination.resolve("failure.json"), PhysicalAgentTrainingV3.json(Map.of("type", failure.getClass().getName(),
                    "message", String.valueOf(failure.getMessage()), "totalActions", budget.steps, "trainingUpdates", 0, "promotionPerformed", false)), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
            catch (IOException secondary) { failure.addSuppressed(secondary); }
            throw new IOException("Geometry probe stopped; partial evidence preserved at " + destination, failure);
        }
    }

    static CandidatePolicyV3 warm(CandidatePolicyV2 source) { return CandidatePolicyV3.fromWeights(Arrays.copyOf(source.weights(), 256)); }

    @FunctionalInterface private interface Execute { double run(Observation before, Intent action, String controller); }
    /** Typed adapters leave both historical world classes and their numerical rules untouched. */
    record ProbeWorld(Function<Boolean, Observation> observer, Execute executor, BooleanSupplier living, Runnable balance,
                      Supplier<Map<String, Object>> metricsRead, Supplier<AgentExperience.Episode> outcomeRead,
                      Supplier<String> reasonRead, Supplier<String> deathRead, Supplier<Map<String, Object>> beforeRead,
                      Supplier<Map<String, Object>> afterRead, Supplier<Map<String, Map<String, Integer>>> deltasRead) {
        Observation observe(boolean oldSensor) { return observer.apply(oldSensor); }
        double execute(Observation before, Intent action, String controller) { return executor.run(before, action, controller); }
        boolean alive() { return living.getAsBoolean(); }
        void assertBalance() { balance.run(); }
        Map<String, Object> metrics() { return metricsRead.get(); }
        AgentExperience.Episode lastOutcome() { return outcomeRead.get(); }
        String lastReason() { return reasonRead.get(); }
        String lastDeathReason() { return deathRead.get(); }
        Map<String, Object> lastBeforeMetrics() { return beforeRead.get(); }
        Map<String, Object> lastAfterMetrics() { return afterRead.get(); }
        Map<String, Map<String, Integer>> lastResourceDeltas() { return deltasRead.get(); }
    }
    static ProbeWorld world(String revision, long seed, int family) {
        if (revision.equals("old-diagnostic")) {
            var world = new SyntheticResidualWorld(seed, family);
            return new ProbeWorld(world::observe, world::execute, world::alive, world::assertBalance, world::metrics, world::lastOutcome,
                    world::lastReason, world::lastDeathReason, world::lastBeforeMetrics, world::lastAfterMetrics, world::lastResourceDeltas);
        }
        if (revision.equals("corrected-grass")) {
            var world = new SyntheticGrassWorld(seed, family);
            return new ProbeWorld(world::observe, world::execute, world::alive, world::assertBalance, world::metrics, world::lastOutcome,
                    world::lastReason, world::lastDeathReason, world::lastBeforeMetrics, world::lastAfterMetrics, world::lastResourceDeltas);
        }
        if (revision.equals("corrected-steps")) {
            var world = new SyntheticStepWorld(seed, family);
            return new ProbeWorld(world::observe, world::execute, world::alive, world::assertBalance, world::metrics, world::lastOutcome,
                    world::lastReason, world::lastDeathReason, world::lastBeforeMetrics, world::lastAfterMetrics, world::lastResourceDeltas);
        }
        throw new IllegalArgumentException("Unknown explicit world revision");
    }

    static String worldDescription(String revision) {
        return switch (revision) {
            case "old-diagnostic" -> "Historical flat-only diagnostic world with unsupported grass harvest; unchanged.";
            case "corrected-grass" -> "Historical grass/finite-seed-loot correction, still flat-only routes; unchanged.";
            case "corrected-steps" -> "Separate grass-corrected world with bounded vertical routes and observed solid-support/body clearance; simplified synthetic pathfinding, not native equivalence.";
            default -> throw new IllegalArgumentException("Unknown explicit world revision");
        };
    }

    /** Explicit expectation protects each run without silently selecting a geometry for the caller. Hash means class bytecode. */
    static void requireExpectedSensor(Map<String, String> flags) throws IOException {
        String contract = flags.get("--expected-sensor-contract"), hash = flags.get("--expected-sensor-hash");
        if (contract == null && hash == null) throw new IllegalArgumentException("Provide expected sensor contract or bytecode hash before running worlds");
        if (contract != null && !contract.equals(AgentSensorV3.CONTRACT)) throw new IllegalArgumentException("Actual sensor contract differs from expected contract");
        if (hash != null && (!hash.matches("(?i)[0-9a-f]{64}") || !hash.equalsIgnoreCase(classHash(AgentSensorV3.class)))) throw new IllegalArgumentException("Actual sensor bytecode differs from expected hash");
        var cells = AgentSensorV3.targets(new Position(0, 64, 0));
        if (cells.size() != 64 || new HashSet<>(cells).size() != 64 || !SyntheticResidualWorld.FAMILIES.equals(List.of("nine_cell_branch", "dead_ends", "sparse_resources")))
            throw new IllegalStateException("Probe requires a bounded64-cell sensor and the three original synthetic families");
    }

    private static List<Map<String, Object>> evaluate(AgentPolicy model, String arm, String worldRevision, PhysicalAgentTrainingV3.Budget budget,
            BufferedWriter transitions, BufferedWriter episodes, PrintStream output) throws IOException {
        var result = new ArrayList<Map<String, Object>>();
        for (long seed : SEEDS) for (int family = 0; family < SyntheticResidualWorld.FAMILIES.size(); family++) {
            budget.check(); var world = world(worldRevision, seed, family);
            for (int step = 0; step < ACTIONS_PER_EPISODE && world.alive(); step++) {
                if (budget.steps >= MAX_TOTAL_ACTIONS) throw new IllegalStateException("Probe total action bound reached"); budget.step();
                Observation issued = world.observe(model.version() == 2); var capture = new SelectionDiagnostic.Capture();
                var decision = model instanceof CandidatePolicyV2 v2 ? v2.decide(issued, capture) : ((CandidatePolicyV3) model).decide(issued, capture);
                var row = decisionTrace(issued, decision, capture.snapshot());
                double[] features = model.version() == 2 ? CandidatePolicyV2.features(issued, decision.intent()) : CandidatePolicyV3.features(issued, decision.intent());
                double reward = world.execute(issued, decision.intent(), "geometry-probe-v" + model.version());
                var outcome = world.lastOutcome();
                if (outcome == null || outcome.after() == null || outcome.sequence() != decision.intent().sequence()) throw new IllegalStateException("Missing actual terminal outcome");
                row.put("seed", seed); row.put("family", SyntheticResidualWorld.FAMILIES.get(family)); row.put("arm", arm); row.put("step", step); row.put("worldRevision", worldRevision);
                row.put("residentId", issued.residentId()); row.put("sequence", decision.intent().sequence()); row.put("modelHash", model.sha256()); row.put("modelVersion", model.version());
                row.put("before", body(outcome.before().body())); row.put("accepted", outcome.accepted().equals(outcome.before().body()) ? Map.of("sameBodyAs", "before") : body(outcome.accepted()));
                row.put("after", body(outcome.after())); row.put("result", outcome.result()); row.put("reason", world.lastReason()); row.put("deathReason", world.lastDeathReason());
                row.put("reward", reward); row.put("selectedFeatures", PhysicalAgentResidualTrainingV3.vector(features));
                row.put("resourceDeltas", world.lastResourceDeltas()); row.put("countersBefore", counters(world.lastBeforeMetrics())); row.put("countersAfter", counters(world.lastAfterMetrics()));
                row.put("issuedCellCount", issued.blocks().size()); row.put("budgetTruncationAfter", step + 1 == ACTIONS_PER_EPISODE && world.alive());
                append(transitions, row, budget);
            }
            world.assertBalance(); var row = new LinkedHashMap<>(world.metrics()); row.put("arm", arm); row.put("modelHash", model.sha256()); row.put("modelVersion", model.version());
            row.put("split", "previously-inspected-diagnostic"); row.put("worldRevision", worldRevision); result.add(Map.copyOf(row)); append(episodes, row, budget); transitions.flush(); episodes.flush();
            output.println("Geometry probe " + arm + " seed=" + seed + " family=" + SyntheticResidualWorld.FAMILIES.get(family) + "; completed synthetic actions=" + budget.steps);
        }
        return List.copyOf(result);
    }

    /** Passive scores come from the real scoring loop; target facts come only from its issued view. */
    static Map<String, Object> decisionTrace(Observation issued, CandidatePolicy.Decision decision, SelectionDiagnostic.Snapshot captured) {
        if (!issued.token().equals(decision.intent().token()) || issued.nextSequence() != decision.intent().sequence()
                || captured == null || !captured.complete() || !captured.fault().isEmpty() || captured.selected() == null
                || captured.candidates().size() != decision.candidateCount() || captured.selected().sequence() != decision.intent().sequence()
                || captured.selected().declaredCandidateCount() != decision.candidateCount()
                || !captured.selected().modelHash().equals(decision.modelHash()) || captured.selected().receipt() != null)
            throw new IllegalStateException("Incomplete or foreign actual decision capture");
        var known = new HashMap<Position, SeenBlock>(); for (var cell : issued.blocks()) known.put(cell.position(), cell);
        var blockIds = issued.blocks().stream().map(SeenBlock::blockId).distinct().sorted().toList(); var rows = new ArrayList<Object>();
        int best = 0; double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < captured.candidates().size(); i++) {
            var value = captured.candidates().get(i); var action = value.action();
            if (value.index() != i || value.personalAdjustment() != 0 || !Double.isFinite(value.baseScore())
                    || Double.doubleToLongBits(value.baseScore()) != Double.doubleToLongBits(value.totalScore()))
                throw new IllegalStateException("Non-plain or malformed captured policy score");
            SeenBlock target = action.target() == null ? null : known.get(action.target());
            if (action.target() != null && target == null) throw new IllegalStateException("Captured candidate targeted an unobserved block");
            Position p = action.target(), home = issued.position();
            rows.add(Arrays.asList(action.kind().name(), p == null ? null : List.of(p.x() - home.x(), p.y() - home.y(), p.z() - home.z()),
                    action.resourceId().isEmpty() ? null : action.resourceId(), action.count(), value.totalScore(), target == null ? null : blockIds.indexOf(target.blockId())));
            if (value.totalScore() > bestScore) { bestScore = value.totalScore(); best = i; }
        }
        int selected = captured.selected().candidateIndex();
        var selectedAction = new AgentExperience.Action(decision.intent().kind(), decision.intent().target(), decision.intent().resourceId(), decision.intent().count());
        if (selected < 0 || selected >= rows.size() || !captured.selected().action().equals(selectedAction)
                || !captured.candidates().get(selected).action().equals(selectedAction)
                || Double.doubleToLongBits(captured.candidates().get(selected).totalScore()) != Double.doubleToLongBits(decision.score())
                || Double.doubleToLongBits(captured.selected().score()) != Double.doubleToLongBits(decision.score()))
            throw new IllegalStateException("Actual selected decision disagrees with its capture");
        var result = new LinkedHashMap<String, Object>(); result.put("candidateRows", rows); result.put("observedBlockIds", blockIds);
        result.put("selectedIndex", selected); result.put("candidateCount", rows.size()); result.put("selectedScore", decision.score()); result.put("firstMaxConsistent", selected == best);
        SeenBlock target = decision.intent().target() == null ? null : known.get(decision.intent().target());
        result.put("observedSelectedTarget", target == null ? null : Map.of("position", List.of(target.position().x(), target.position().y(), target.position().z()), "blockId", target.blockId(), "properties", target.properties()));
        return result;
    }

    private static Map<String, Object> group(List<Map<String, Object>> old, List<Map<String, Object>> fresh, long first, long last) {
        return Map.of("firstSeenSeed", first, "lastSeenSeed", last,
                "baseline", PhysicalAgentTrainingV3.totals(old.stream().filter(row -> between(row, first, last)).toList()),
                "zeroShot", PhysicalAgentTrainingV3.totals(fresh.stream().filter(row -> between(row, first, last)).toList()));
    }
    private static boolean between(Map<String, Object> row, long first, long last) { long seed = ((Number) row.get("seed")).longValue(); return seed >= first && seed <= last; }
    private static Map<String, Object> counters(Map<String, Object> metrics) {
        var result = new LinkedHashMap<String, Object>();
        for (String key : List.of("harvested", "firstDelivered", "eaten", "drinks", "cancelled", "grassBlocksRemoved", "grassEmptyDrops"))
            if (metrics.containsKey(key)) result.put(key, metrics.get(key));
        return result;
    }
    private static Map<String, Object> body(AgentExperience.Body body) {
        return Map.of("tick", body.tick(), "position", List.of(body.position().x(), body.position().y(), body.position().z()),
                "needs", List.of(body.needs().hunger(), body.needs().thirst(), body.needs().fatigue(), body.needs().health()), "cargo", body.cargo(),
                "equipmentKnown", body.equipment().known(), "equipment", body.equipment().remainingUses());
    }

    private static Map<String, Object> provenance(CandidatePolicyV2 old, CandidatePolicyV3 fresh, int seconds, String worldRevision, Map<String, String> flags) throws IOException {
        var result = new LinkedHashMap<String, Object>(); result.put("format", "genesis-seen-seed-geometry-probe-v1");
        result.put("seeds", SEEDS); result.put("families", SyntheticResidualWorld.FAMILIES); result.put("actionsPerEpisode", ACTIONS_PER_EPISODE);
        result.put("baselineHash", old.sha256()); result.put("zeroShotHash", fresh.sha256()); result.put("baselineSensor", old.sensorContract()); result.put("v3Sensor", fresh.sensorContract());
        result.put("worldRevision", worldRevision); result.put("expectedSensorContract", flags.get("--expected-sensor-contract")); result.put("expectedSensorBytecodeSha256", flags.get("--expected-sensor-hash"));
        result.put("worldDescription", worldDescription(worldRevision));
        result.put("worldImplementationRevision", worldRevision.equals("corrected-steps") ? SyntheticStepWorld.WORLD_REVISION : worldRevision);
        result.put("grassLootContract", switch (worldRevision) {
            case "old-diagnostic" -> "unsupported-short-grass-harvest-historical-fixture";
            case "corrected-grass" -> SyntheticGrassWorld.GRASS_LOOT_CONTRACT;
            case "corrected-steps" -> SyntheticStepWorld.GRASS_LOOT_CONTRACT;
            default -> throw new IllegalArgumentException("Unknown explicit world revision");
        });
        result.put("baselineSemantics", old.semantics()); result.put("v3Semantics", fresh.semantics()); result.put("catalogHash", CandidatePolicyV3.CATALOG_SHA256);
        result.put("baselineFeatures", CandidatePolicyV2.FEATURES); result.put("v3Features", CandidatePolicyV3.FEATURES); result.put("candidateColumns", CANDIDATE_COLUMNS);
        result.put("candidateEncoding", "Actual ordered scoring-loop rows. Target coordinates are relative to before.position. Block indices refer to the row observedBlockIds. Plain base score equals total score and personal adjustment is checked zero for every row; selected target properties come from the issued view only.");
        result.put("featureEncoding", "Selected features recomputed from the same immutable issued view using the same pure feature function. Exact smaller dense array or {size,nonzero:[[index,value],...]}; omitted entries are positive zero. Not all candidate features or full issued view.");
        result.put("bodyEncoding", "needs=[hunger,thirst,fatigue,health]; accepted {sameBodyAs:before} is emitted only after full equality. Resource deltas separate item quantities and toolsRemainingUses.");
        result.put("limits", Map.of("totalActions", MAX_TOTAL_ACTIONS, "internalSeconds", seconds, "taskOuterSeconds", 240, "outputBytes", 48L * 1024 * 1024, "heapMiB", 256, "activeProcessors", 2));
        result.put("initialState", "Each arm receives the same synthetic seed/family, initial needs, one carried wooden pickaxe, empty barrel and identical declared resources. Actual initial body is in each episode's first transition.");
        result.put("learning", "None. First243 coefficients copied exactly from pinned V2, thirteen zeros appended. Both artifacts stay fixed for every episode; no personal adaptation or gradient steps.");
        result.put("limitsOfInference", "Previously inspected synthetic seeds only. V2 retains old view/masks; V3 has the current reviewed geometry and candidate mask. Comparison can include mask effects, not geometry alone. The first two revisions have flat-only routes; corrected-steps has bounded vertical paths, not native navigation/chunks/shapes. Simplified physiology/timing and full-cube LOS differ from Minecraft. Equal actions do not imply equal ticks. No complete replay without full issued view/all features, no native execution evidence.");
        result.put("worldComparison", "old-diagnostic preserves unsupported-grass mismatch. corrected-grass adds finite grass loot but keeps flat-only routes. corrected-steps is a separate vertical-path revision. Compare world revisions under one expected sensor first, then sensor revisions under the same world. Never rewrite old datasets or call simultaneous world/sensor changes pure geometry evidence.");
        result.put("promotionPerformed", false); result.put("eligibleForNativeEvaluation", false); result.put("gate", "Old gate arithmetic reported unchanged for diagnostics only; it cannot authorize promotion from these seen seeds.");
        var hashes = new TreeMap<String, String>();
        for (Class<?> type : List.of(PhysicalAgentGeometryProbeV3.class, ProbeWorld.class, SyntheticResidualWorld.class, SyntheticGrassWorld.class, SyntheticStepWorld.class, PhysicalAgentTrainingV3.class, PhysicalAgentResidualTrainingV3.class,
                CandidatePolicyV2.class, CandidatePolicyV3.class, CandidatePolicy.class, AgentSensorV3.class, AgentMovementV3.class,
                AgentSpatialMemory.class, SelectionDiagnostic.class, SelectionDiagnostic.Capture.class)) hashes.put(type.getName(), classHash(type));
        result.put("selectedClassBytecodeSha256", hashes); result.put("javaVersion", System.getProperty("java.version")); return result;
    }
    private static String classHash(Class<?> type) throws IOException {
        try (var stream = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            if (stream == null) throw new IOException("Missing provenance class"); byte[] bytes = stream.readNBytes(1_048_577);
            if (bytes.length > 1_048_576) throw new IOException("Oversized provenance class");
            try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
            catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
    }
    private static Map<String, String> options(String[] args) {
        if (args.length % 2 != 0) throw new IllegalArgumentException("Options require value pairs"); var result = new HashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) if (!Set.of("--out", "--v2", "--timeout-seconds", "--world-revision", "--expected-sensor-contract", "--expected-sensor-hash").contains(args[i]) || result.putIfAbsent(args[i], args[i + 1]) != null)
            throw new IllegalArgumentException("Unknown or duplicate probe option: " + args[i]); return result;
    }
    private static Path local(Path project, String path) throws IOException {
        Path result = project.resolve(path).toAbsolutePath().normalize(); if (!result.startsWith(project)) throw new IOException("Probe paths must stay in project");
        Path existing = result; while (!Files.exists(existing) && existing.getParent() != null) existing = existing.getParent();
        if (!existing.toRealPath().startsWith(project.toRealPath())) throw new IOException("Probe path resolves outside project"); return result;
    }
    private static void append(BufferedWriter writer, Object value, PhysicalAgentTrainingV3.Budget budget) throws IOException { String encoded = PhysicalAgentTrainingV3.json(value) + "\n"; budget.output(encoded); writer.write(encoded); }
    private static void write(Path path, Object value, PhysicalAgentTrainingV3.Budget budget) throws IOException { text(path, PhysicalAgentTrainingV3.json(value) + "\n", budget); }
    private static void text(Path path, String value, PhysicalAgentTrainingV3.Budget budget) throws IOException { budget.output(value); Files.writeString(path, value, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
}
