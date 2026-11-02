package dev.genesis.ai;

import dev.genesis.core.agent.*;
import dev.genesis.core.production.ToolCatalog;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Reused-cohort update-mask ablation only; no fresh qualification, test opening or promotion. */
public final class PhysicalAgentSuffixAblationV4 {
    static final long TRAIN_SEED = 7_100_001, DEVELOPMENT_SEED = 7_900_001;
    static final String WORLD_REVISION = "survival-v4-native-long-per-tick-food1-finite-growth-v1";
    static final String SENSOR_SHA256 = "3d5dffd228c0369a5435d6fe693aaad0ef3abb1938034e7e081fdf0484481ffc";
    static final String PRIOR_SHA256 = "57a1559bb1f42102341328498af2e853f79e171800c1bfe4fbc95acb6a1d1902";
    static final String BASELINE_SHA256 = "078cad98d16783cdd2e7714143e1a936045326c152a47cbf3daab10f43cb4c18";
    static final String PROTOCOL_SHA256 = "9c709adf95d31b6d2d5a4c37779bc52e203678a109470793b662c7051fb8122a";
    static final String ORIGINAL_SHA256 = "3e6add894a82cff6d42935986199eb142ae0b0215e10bf8983a111d8ed3788a5";
    static final String ZERO_SHOT_SHA256 = "60822a46b001bb936efaaa6f9c569c0ad01f7a79cb7d2f4dce2c00170ae9a451";
    static final long MAX_ACTIONS = 18_720, MAX_OUTPUT_BYTES = 96L * 1024 * 1024;
    private PhysicalAgentSuffixAblationV4() { }

    record Config(int rounds, int trainSeeds, int developmentSeeds, int ticks, int timeoutSeconds) {
        Config {
            if (rounds != 3 || trainSeeds != 6 || developmentSeeds != 2 || ticks != 2400 || timeoutSeconds < 1 || timeoutSeconds > 180)
                throw new IllegalArgumentException("Configuration differs from predeclared reused-cohort suffix ablation");
        }
        static Config defaults() { return new Config(3, 6, 2, 2400, 180); }
        int decisionsPerEpisode() { return ticks / 10; }
    }
    record Choices(List<Intent> intents, List<double[]> features, int greedy, Map<String, Integer> masked) { }
    static final class Budget {
        private final long deadline;
        long steps, updates, bytes;
        Budget(int seconds) { if (seconds < 1 || seconds > 180) throw new IllegalArgumentException("Invalid runtime budget"); deadline = System.nanoTime() + seconds * 1_000_000_000L; }
        void check() { if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) throw new IllegalStateException("Bounded suffix ablation interrupted or timed out"); }
        void step() { check(); if (++steps > MAX_ACTIONS) throw new IllegalStateException("Suffix ablation action budget exceeded"); }
        void update() { check(); if (++updates > 12_960 || updates > steps) throw new IllegalStateException("Suffix ablation update budget exceeded"); }
        void output(String value) {
            check(); long size = value.getBytes(StandardCharsets.UTF_8).length;
            if (size > MAX_OUTPUT_BYTES - 4096 - bytes) throw new IllegalStateException("Suffix ablation evidence budget exceeded; preserve partial output");
            bytes += size; // 4KiB is reserved for a bounded failure record, never a success claim.
        }
    }

    public static void main(String[] args) throws IOException { run(args, System.out); }
    public static int run(String[] args, PrintStream output) throws IOException {
        if (args.length == 1 && args[0].equals("--help")) {
            output.println("suffix-ablation-v4 --out PROJECT_PATH --warm-v3 PROJECT_PATH --expected-prior-hash SHA256 --original-candidate PROJECT_PATH --expected-original-hash SHA256 --world-revision " + WORLD_REVISION
                    + " --expected-sensor-hash SHA256 --expected-world-hash SHA256 --expected-policy-hash SHA256 [--timeout-seconds 180 --v2 PROJECT_PATH]; reused cohorts only; no fresh seeds or promotion"); return 0;
        }
        var flags = options(args);
        var config = new Config(3, 6, 2, 2400, Integer.parseInt(flags.getOrDefault("--timeout-seconds", "180")));
        requireEnvironment(flags);
        Path project = Path.of("").toAbsolutePath().normalize();
        Path destination = local(project, required(flags, "--out"));
        Path priorPath = local(project, required(flags, "--warm-v3"));
        Path baselinePath = local(project, flags.getOrDefault("--v2", "minecraft-mod/src/main/resources/data/genesis/agent/local-policy-v2.txt"));
        Path originalPath = local(project, flags.getOrDefault("--original-candidate", "runs/validation/survival-v4-supply-20261030/first/candidate-model.txt"));
        if (!ORIGINAL_SHA256.equals(flags.get("--expected-original-hash"))) throw new IllegalArgumentException("Explicit pinned failed original candidate required");
        String originalText = readModel(originalPath); CandidatePolicyV4 original = CandidatePolicyV4.decode(originalText);
        if (!ORIGINAL_SHA256.equals(original.sha256()) || !ORIGINAL_SHA256.equals(sha(originalText))) throw new IOException("Original candidate differs from preserved first trial");
        if (Files.exists(destination)) throw new IOException("Output exists; preserve previous evidence");
        if (!PRIOR_SHA256.equals(flags.get("--expected-prior-hash"))) throw new IllegalArgumentException("Explicit pinned V3 prior required");
        String priorText = readModel(priorPath), baselineText = readModel(baselinePath);
        CandidatePolicyV3 prior = CandidatePolicyV3.decode(priorText); CandidatePolicyV2 baseline = CandidatePolicyV2.decode(baselineText);
        if (!prior.sha256().equals(PRIOR_SHA256) || !sha(priorText).equals(PRIOR_SHA256) || !baseline.sha256().equals(BASELINE_SHA256))
            throw new IOException("Prior or baseline differs from predeclared artifact");
        Files.createDirectories(destination.getParent()); Files.createDirectory(destination);
        var budget = new Budget(config.timeoutSeconds()); var learner = new ResidualSuffixAblationV4(prior); var zeroShot = learner.model();
        if (!ZERO_SHOT_SHA256.equals(zeroShot.sha256())) throw new IOException("Zero-shot initialization differs from frozen control");
        try {
            var report = new LinkedHashMap<String, Object>();
            try (var transitions = Files.newBufferedWriter(destination.resolve("transitions.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                 var episodes = Files.newBufferedWriter(destination.resolve("episodes.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
                write(destination.resolve("provenance.json"), provenance(config, baseline, prior, zeroShot, original, flags), budget);
                text(destination.resolve("zero-shot-v4-model.txt"), zeroShot.encode(), budget);
                text(destination.resolve("original-full-residual-model.txt"), original.encode(), budget);
                for (int round = 0; round < config.rounds(); round++) {
                    for (int seed = 0; seed < config.trainSeeds(); seed++) for (int family = 0; family < SyntheticSurvivalWorldV4.FAMILIES.size(); family++) {
                        budget.check(); var world = new SyntheticSurvivalWorldV4(TRAIN_SEED + seed, family); var food = new SupplyLearningGateV4.FoodCounter();
                        String initialHash = fingerprint(world.metrics()); int initialEdible = initialEdibleItems(world.metrics());
                        var random = new Random((TRAIN_SEED + seed) * 73 + family * 101L + round * 1009L);
                        for (int step = 0; world.alive() && world.tick() < config.ticks(); step++) {
                            if (step >= config.decisionsPerEpisode()) throw new IllegalStateException("Fixture violated minimum decision cadence");
                            budget.step(); CandidatePolicyV4 model = learner.model(); Observation before = world.observe(false); var choices = choices(model, before);
                            boolean exploring = random.nextDouble() < ResidualSuffixAblationV4.EPSILON;
                            int chosen = exploring ? random.nextInt(choices.intents().size()) : choices.greedy();
                            Intent action = choices.intents().get(chosen); double[] features = choices.features().get(chosen);
                            double[] mean = ResidualSuffixAblationV4.expectedFeatures(choices.features(), choices.greedy()), state = stateFeatures(before);
                            double reward = world.executeUntil(before, action, "synthetic-suffix-ablation-v4", config.ticks());
                            food.observe(world.lastOutcome(), world.lastResourceDeltas(), world.lastFoodRelief());
                            Observation after = world.alive() ? world.observe(false) : null; double[] nextState = after == null ? null : stateFeatures(after);
                            boolean pending = world.lastOutcome().after() == null;
                            ResidualSuffixAblationV4.Update update = null;
                            if (!pending) { budget.update(); update = learner.update(state, features, mean, reward, nextState, !world.alive()); }
                            var row = transition(world, before, action, model, features, reward, "training", step); food.annotate(row);
                            row.put("round", round); row.put("collection", exploring ? "epsilon-uniform" : "warm-suffix-greedy");
                            annotateChoices(row, choices, chosen); row.put("selectedProbability", ResidualSuffixAblationV4.probability(choices.intents().size(), choices.greedy(), chosen));
                            row.put("expectedFeatures", vector(mean)); row.put("stateFeatures", state); row.put("nextStateFeatures", nextState);
                            row.put("updateApplied", !pending); row.put("td", update == null ? null : updateJson(update)); row.put("terminalForBootstrap", !world.alive());
                            row.put("residualModelHashAfter", learner.model().sha256()); row.put("frozenPrefixHash", learner.frozenPrefixSha256()); append(transitions, row, budget);
                        }
                        var episode = episode(world, food, config, initialHash, initialEdible); episode.put("split", "training"); episode.put("round", round);
                        append(episodes, episode, budget); transitions.flush(); episodes.flush();
                    }
                    text(destination.resolve("candidate-round-" + round + ".txt"), learner.model().encode(), budget);
                    write(destination.resolve("learning-state-round-" + round + ".json"), Map.of("residual", learner.residual(), "valueWeights", learner.valueWeights(), "updates", learner.updates(), "frozenPrefixHash", learner.frozenPrefixSha256()), budget);
                    output.println("Suffix ablation round " + (round + 1) + "; actual outcome updates=" + learner.updates() + "; reused cohorts only, no generalization claim.");
                }
                var candidate = learner.model();
                if (!learner.frozenPrefixSha256().equals(ResidualSuffixAblationV4.prefixSha256(candidate.weights()))) throw new IllegalStateException("Fixed prior prefix changed");
                text(destination.resolve("candidate-model.txt"), candidate.encode(), budget);
                if (!CandidatePolicyV4.decode(Files.readString(destination.resolve("candidate-model.txt"))).sha256().equals(candidate.sha256())) throw new IOException("Canonical candidate reload differs");
                var old = evaluate(baseline, true, "v2", "development", DEVELOPMENT_SEED, config.developmentSeeds(), config, budget, transitions, episodes);
                var zero = evaluate(zeroShot, false, "zero-shot-v4", "development", DEVELOPMENT_SEED, config.developmentSeeds(), config, budget, transitions, episodes);
                var full = evaluate(original, false, "original-full-residual-v4", "development", DEVELOPMENT_SEED, config.developmentSeeds(), config, budget, transitions, episodes);
                var suffix = evaluate(candidate, false, "suffix-only-v4", "development", DEVELOPMENT_SEED, config.developmentSeeds(), config, budget, transitions, episodes);
                report.put("development", Map.of("baselineEpisodes", old, "zeroShotEpisodes", zero, "originalFullResidualEpisodes", full, "suffixEpisodes", suffix,
                        "historicalGateReferenceOriginal", SupplyLearningGateV4.evaluate(old, zero, full),
                        "historicalGateReferenceSuffix", SupplyLearningGateV4.evaluate(old, zero, suffix)));
                report.put("scope", "Reused-cohort causal update-mask ablation only; historical gates are reference values and never authorize qualification or promotion.");
                report.put("method", ResidualSuffixAblationV4.METHOD); report.put("baselineHash", baseline.sha256()); report.put("priorHash", prior.sha256());
                report.put("zeroShotHash", zeroShot.sha256()); report.put("originalCandidateHash", original.sha256()); report.put("candidateHash", candidate.sha256());
                report.put("totalActions", budget.steps); report.put("sampleUpdates", budget.updates); report.put("worldEpisodes", 78);
                report.put("residualL1", ResidualSuffixAblationV4.l1(learner.residual())); report.put("valueL1", ResidualSuffixAblationV4.l1(learner.valueWeights()));
                report.put("frozenPrefixHash", learner.frozenPrefixSha256()); report.put("candidatePrefixHash", ResidualSuffixAblationV4.prefixSha256(candidate.weights()));
                report.put("trainableIndices", List.of(256, 319)); report.put("normalizerFeatureCount", 320);
                report.put("eligibleForNativeEvaluation", false); report.put("promotionPerformed", false); report.put("freshGeneralizationClaim", false);
                report.put("freshWorldsInstantiated", 0); report.put("reservedTestWorldsInstantiated", 0); report.put("perTickTelemetryCaptured", false);
                report.put("worldRevision", WORLD_REVISION); report.put("horizonTicks", config.ticks()); report.put("outputBytesBeforeFinalReports", budget.bytes);
            }
            // Final completion is published only after both evidence writers close successfully.
            write(destination.resolve("metrics.json"), report, budget);
            write(destination.resolve("promotion.json"), Map.of("eligibleForNativeEvaluation", false, "promotionPerformed", false,
                    "candidateHash", report.get("candidateHash"), "decision", "Reused-cohort ablation only; no fresh qualification or installation"), budget);
            write(destination.resolve("verification.json"), Map.of("completed", true, "totalActions", budget.steps, "sampleUpdates", budget.updates,
                    "worldEpisodes", 78, "freshWorldsInstantiated", 0, "reservedTestWorldsInstantiated", 0, "promotionPerformed", false), budget);
            output.println("Suffix ablation complete on reused cohorts; fresh worlds=0, promotion=false"); return 0;
        } catch (IOException | RuntimeException failure) {
            String message = String.valueOf(failure.getMessage()); if (message.length() > 512) message = message.substring(0, 512);
            try { Files.writeString(destination.resolve("failure.json"), json(Map.of("type", failure.getClass().getName(), "message", message, "totalActions", budget.steps,
                    "sampleUpdates", budget.updates, "freshWorldsInstantiated", 0, "promotionPerformed", false)), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
            catch (IOException secondary) { failure.addSuppressed(secondary); }
            throw new IOException("Suffix ablation stopped; partial evidence retained at " + destination, failure);
        }
    }

    static Choices choices(AgentPolicy model, Observation view) {
        List<Intent> all = model.version() == 2 ? CandidatePolicyV2.candidates(view) : CandidatePolicyV4.candidates(view);
        var intents = new ArrayList<Intent>(); var features = new ArrayList<double[]>(); var masked = new TreeMap<String, Integer>();
        int greedy = 0; double best = Double.NEGATIVE_INFINITY;
        for (var action : all) {
            if (!SyntheticSurvivalWorldV4.supportedIntent(action)) { masked.merge(action.kind() + ":" + action.resourceId(), 1, Integer::sum); continue; }
            double[] values = model.version() == 2 ? CandidatePolicyV2.features(view, action) : CandidatePolicyV4.features(view, action);
            double score = model.version() == 2 ? ((CandidatePolicyV2) model).score(values) : ((CandidatePolicyV4) model).score(values);
            if (score > best) { best = score; greedy = intents.size(); } intents.add(action); features.add(values);
        }
        if (intents.isEmpty()) throw new IllegalStateException("Declared world mask removed all choices");
        return new Choices(List.copyOf(intents), List.copyOf(features), greedy, Map.copyOf(masked));
    }
    static double[] stateFeatures(Observation view) {
        double[] result = PhysicalAgentSupplyTrainingV3.stateFeatures(view);
        long food = 0; for (String item : AgentFood.items()) food += view.cargo().getOrDefault(item, 0);
        result[6] = Math.min(1, food / 16.0); return result;
    }
    private static List<Map<String, Object>> evaluate(AgentPolicy model, boolean oldSensor, String arm, String split, long firstSeed, int seeds,
            Config config, Budget budget, BufferedWriter transitions, BufferedWriter episodes) throws IOException {
        var results = new ArrayList<Map<String, Object>>();
        for (int seed = 0; seed < seeds; seed++) for (int family = 0; family < SyntheticSurvivalWorldV4.FAMILIES.size(); family++) {
            budget.check(); var world = new SyntheticSurvivalWorldV4(firstSeed + seed, family); var food = new SupplyLearningGateV4.FoodCounter();
            String initialHash = fingerprint(world.metrics()); int initialEdible = initialEdibleItems(world.metrics());
            for (int step = 0; world.alive() && world.tick() < config.ticks(); step++) {
                if (step >= config.decisionsPerEpisode()) throw new IllegalStateException("Fixture violated minimum decision cadence");
                budget.step(); var before = world.observe(oldSensor); var choices = choices(model, before); int chosen = choices.greedy(); var action = choices.intents().get(chosen);
                double reward = world.executeUntil(before, action, "local-v" + model.version() + ":" + model.sha256(), config.ticks());
                food.observe(world.lastOutcome(), world.lastResourceDeltas(), world.lastFoodRelief());
                var row = transition(world, before, action, model, choices.features().get(chosen), reward, split, step); food.annotate(row); annotateChoices(row, choices, chosen);
                row.put("arm", arm); row.put("selectedProbability", 1.0); row.put("updateApplied", false); append(transitions, row, budget);
            }
            var episode = episode(world, food, config, initialHash, initialEdible); episode.put("split", split); episode.put("arm", arm); episode.put("modelHash", model.sha256());
            results.add(Map.copyOf(episode)); append(episodes, episode, budget); transitions.flush(); episodes.flush();
        }
        return List.copyOf(results);
    }
    private static Map<String, Object> episode(SyntheticSurvivalWorldV4 world, SupplyLearningGateV4.FoodCounter food, Config config, String initialHash, int initialEdible) {
        if (world.alive() && world.tick() != config.ticks()) throw new IllegalStateException("Living episode ended before matched horizon");
        var row = new LinkedHashMap<>(world.metrics()); food.annotate(row); row.put("initialStateHash", initialHash); row.put("initialEdibleItems", initialEdible); row.put("horizonTicks", config.ticks()); return row;
    }
    @SuppressWarnings("unchecked") private static int initialEdibleItems(Map<String, Object> metrics) {
        var items = (Map<String, Integer>) metrics.get("initialItems"); int result = 0; for (String food : AgentFood.items()) result += items.getOrDefault(food, 0);
        if (result != 0) throw new IllegalStateException("Declared empty initial food inventory differs"); return result;
    }
    private static Map<String, Object> transition(SyntheticSurvivalWorldV4 world, Observation issued, Intent action, AgentPolicy model,
            double[] features, double reward, String split, int step) {
        var episode = world.lastOutcome(); if (episode.sequence() != action.sequence()) throw new IllegalStateException("Missing actual action outcome");
        boolean pending = episode.after() == null;
        if (pending && (!world.cutoffReached() || !episode.result().equals("ACCEPTED"))) throw new IllegalStateException("Unfinished action without declared cutoff");
        var row = new LinkedHashMap<String, Object>(); row.put("split", split); row.put("seed", world.seed); row.put("family", SyntheticSurvivalWorldV4.FAMILIES.get(world.family));
        row.put("step", step); row.put("sequence", action.sequence()); row.put("controllerId", episode.controllerId()); row.put("modelVersion", model.version()); row.put("modelHash", model.sha256());
        row.put("issuedObservationHash", fingerprint(issued)); row.put("action", canonical(action)); row.put("before", canonical(episode.before().body()));
        row.put("accepted", episode.accepted().equals(episode.before().body()) ? Map.of("sameBodyAs", "before") : canonical(episode.accepted())); row.put("after", canonical(episode.after()));
        row.put("result", episode.result()); row.put("reason", world.lastReason()); row.put("deathReason", world.lastDeathReason()); row.put("features", vector(features)); row.put("reward", reward);
        row.put("resourceDeltas", world.lastResourceDeltas()); row.put("foodEffectRelief", world.lastFoodRelief()); row.put("foodEffectItem", world.lastFoodItem());
        row.put("tickAfterIncludingCadence", world.tick()); row.put("elapsedActiveTicks", world.tick() - issued.tick()); row.put("horizonReached", world.cutoffReached()); row.put("pendingAtCutoff", pending);
        // This body includes post-effect decision cadence and remains distinct from an episode's effect/completion body.
        var metrics = world.metrics(); row.put("needsAtDecisionBoundary", List.of(metrics.get("hunger"), metrics.get("thirst"), metrics.get("fatigue"), metrics.get("health")));
        return row;
    }
    private static void annotateChoices(Map<String, Object> row, Choices choices, int chosen) {
        row.put("candidateCount", choices.intents().size()); row.put("selectedIndex", chosen); row.put("greedyIndex", choices.greedy()); row.put("maskedCandidatesByKindAndItem", choices.masked());
    }
    private static Object updateJson(ResidualSuffixAblationV4.Update update) { return canonical(update); }
    private static Map<String, Object> provenance(Config config, CandidatePolicyV2 base, CandidatePolicyV3 prior, CandidatePolicyV4 zeroShot, CandidatePolicyV4 original, Map<String, String> flags) throws IOException {
        var result = new LinkedHashMap<String, Object>(); result.put("format", "genesis-reused-cohort-suffix-ablation-v4-transition-v1"); result.put("protocolRevision", 1); result.put("protocolSha256", PROTOCOL_SHA256);
        result.put("method", ResidualSuffixAblationV4.METHOD); result.put("config", canonical(config)); result.put("baselineHash", base.sha256()); result.put("priorHash", prior.sha256()); result.put("zeroShotHash", zeroShot.sha256()); result.put("originalCandidateHash", original.sha256());
        result.put("modelSemantics", zeroShot.semantics()); result.put("sensor", AgentSensorV3.CONTRACT); result.put("features", CandidatePolicyV4.FEATURES); result.put("catalogHash", CandidatePolicyV4.CATALOG_SHA256);
        result.put("stateFeatures", PhysicalAgentSupplyTrainingV3.STATE_FEATURE_NAMES); result.put("criticFoodFeature", "All AgentFood supported own-cargo items, capped at16");
        result.put("trainSeedStart", TRAIN_SEED); result.put("developmentSeedStart", DEVELOPMENT_SEED); result.put("freshWorldsInstantiated", 0); result.put("reservedTestWorldsInstantiated", 0); result.put("worldRevision", WORLD_REVISION);
        result.put("explicitArguments", flags); result.put("foodDefinition", AgentFood.definition()); result.put("usefulMealThreshold", SupplyLearningGateV4.USEFUL_MEAL_RELIEF); result.put("needsTolerance", SupplyLearningGateV4.NEEDS_TOLERANCE);
        result.put("learning", Map.of("epsilon", ResidualSuffixAblationV4.EPSILON, "gamma", ResidualSuffixAblationV4.GAMMA, "actorRate", ResidualSuffixAblationV4.ACTOR_RATE,
                "valueRate", ResidualSuffixAblationV4.VALUE_RATE, "residualL1", ResidualSuffixAblationV4.MAX_RESIDUAL_L1, "criticL1", ResidualSuffixAblationV4.MAX_VALUE_L1, "errorClip", ResidualSuffixAblationV4.ERROR_CLIP));
        result.put("limits", Map.of("maximumActions", MAX_ACTIONS, "outputBytes", MAX_OUTPUT_BYTES, "heapMiB", 256, "activeProcessors", 2, "outerTimeoutSeconds", 240));
        result.put("traceEncoding", "Exact compact vectors; issued observation recursively canonicalized with sorted map keys and record component names then SHA256 hashed. Records include all own memory/sensor fields. Reconstruct observations from frozen bytecode, seed, controller/action sequence; independently compare every digest. Round residual and critic arrays retained. No invented observations or completion at cutoff.");
        result.put("mask", "Pure fixture vocabulary: TILL/PLACE/CRAFT and unavailable item/equipment vocabularies omitted before selection; no hidden-stock mask and no fabricated negative samples. Counts retained each decision.");
        result.put("comparison", "Four fixed development arms: V2 old sensor, zero-shot V4, preserved original full-residual V4, suffix-only V4; equal2400active ticks on already seen seeds; final round only; no fresh worlds or promotion.");
        result.put("gate", "Historical V4 strict useful-count/useful-relief gate is reference-only on reused development data. No fresh eligibility or promotion is possible in this ablation.");
        result.put("trainableIndices", List.of(256, 319)); result.put("normalizerFeatureCount", 320);
        result.put("frozenPrefixHash", ResidualSuffixAblationV4.prefixSha256(zeroShot.weights())); result.put("prefixHashEncoding", "java-double-hex-lines256-v1");
        result.put("perTickTelemetryCaptured", false); result.put("freshGeneralizationClaim", false);
        result.put("limitations", "Finite approximate synthetic navigation and native-long needs; no new holdout, renewed agriculture, actual native navigation, general intelligence or long survival evidence. Per-tick burden must be reconstructed separately, never inferred from endpoints as a direct measurement.");
        var hashes = new TreeMap<String, String>(); var seen = new HashSet<Class<?>>();
        for (Class<?> type : List.of(PhysicalAgentSuffixAblationV4.class, ResidualSuffixAblationV4.class, SupplyLearningGateV4.class, SyntheticSurvivalWorldV4.class,
                PhysicalAgentSupplyTrainingV3.class, PhysicalAgentTrainingV3.class, CandidatePolicyV4.class, CandidatePolicyV3.class, CandidatePolicyV2.class, CandidatePolicy.class,
                AgentSensorV3.class, AgentMovementV3.class, AgentSpatialMemory.class, AgentExperience.class, AgentEquipment.class, AgentFood.class, AgentContainerAccess.class,
                AgentPolicy.class, AgentPerception.class, WorldAgentProtocol.class, ToolCatalog.class)) addClassHashes(type, hashes, seen);
        result.put("selectedClassBytecodeSha256", hashes); result.put("javaVersion", System.getProperty("java.version")); return result;
    }
    private static void addClassHashes(Class<?> type, Map<String, String> result, Set<Class<?>> seen) throws IOException {
        if (!seen.add(type)) return; result.put(type.getName(), classHash(type)); for (Class<?> nested : type.getDeclaredClasses()) addClassHashes(nested, result, seen);
    }
    static void requireEnvironment(Map<String, String> flags) throws IOException {
        if (!WORLD_REVISION.equals(flags.get("--world-revision")) || !WORLD_REVISION.equals(SyntheticSurvivalWorldV4.WORLD_REVISION)) throw new IllegalArgumentException("Explicit reviewed V4 world revision required");
        requireHash(flags, "--expected-sensor-hash", AgentSensorV3.class);
        if (!SENSOR_SHA256.equalsIgnoreCase(flags.get("--expected-sensor-hash"))) throw new IllegalArgumentException("R2 geometry differs from frozen sensor");
        requireHash(flags, "--expected-world-hash", SyntheticSurvivalWorldV4.class); requireHash(flags, "--expected-policy-hash", CandidatePolicyV4.class);
        if (CandidatePolicyV4.FEATURES.size() != 320) throw new IllegalStateException("V4 vocabulary size changed");
    }
    private static void requireHash(Map<String, String> flags, String flag, Class<?> type) throws IOException {
        String hash = flags.get(flag); if (hash == null || !hash.matches("[0-9a-fA-F]{64}") || !hash.equalsIgnoreCase(classHash(type))) throw new IllegalArgumentException("Reviewed bytecode differs: " + flag);
    }
    static String classHash(Class<?> type) throws IOException {
        try (var stream = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            if (stream == null) throw new IOException("Missing provenance class"); byte[] bytes = stream.readNBytes(1_048_577); if (bytes.length > 1_048_576) throw new IOException("Oversized provenance class"); return sha(bytes);
        }
    }
    static Object canonical(Object value) {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean || value instanceof double[]) return value;
        if (value instanceof Enum<?> item) return item.name();
        if (value instanceof Map<?, ?> map) { var result = new TreeMap<String, Object>(); map.forEach((key, item) -> result.put(String.valueOf(key), canonical(item))); return result; }
        if (value instanceof Iterable<?> list) { var result = new ArrayList<Object>(); list.forEach(item -> result.add(canonical(item))); return result; }
        if (value.getClass().isRecord()) {
            var result = new TreeMap<String, Object>();
            for (var component : value.getClass().getRecordComponents()) try { result.put(component.getName(), canonical(component.getAccessor().invoke(value))); }
            catch (ReflectiveOperationException error) { throw new IllegalArgumentException("Unable to canonicalize record", error); }
            return result;
        }
        throw new IllegalArgumentException("Unsupported canonical observation member: " + value.getClass().getName());
    }
    static String fingerprint(Object value) { return sha(json(canonical(value))); }
    static String sha(String value) { return sha(value.getBytes(StandardCharsets.UTF_8)); }
    private static String sha(byte[] value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); } }
    static Object vector(double[] values) { return PhysicalAgentSupplyTrainingV3.vector(values); }
    private static String json(Object value) { return PhysicalAgentTrainingV3.json(value); }
    private static String readModel(Path file) throws IOException { if (Files.size(file) > AgentPolicy.MAX_MODEL_BYTES) throw new IOException("Oversized model"); return Files.readString(file, StandardCharsets.UTF_8); }
    private static String required(Map<String, String> flags, String key) { if (!flags.containsKey(key) || flags.get(key).isBlank()) throw new IllegalArgumentException("Required: " + key); return flags.get(key); }
    private static Map<String, String> options(String[] args) {
        if (args.length % 2 != 0) throw new IllegalArgumentException("Options require value pairs"); var result = new HashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) if (!Set.of("--out", "--v2", "--warm-v3", "--expected-prior-hash", "--world-revision", "--expected-sensor-hash", "--expected-world-hash", "--expected-policy-hash", "--timeout-seconds", "--original-candidate", "--expected-original-hash").contains(args[i])
                || result.putIfAbsent(args[i], args[i + 1]) != null) throw new IllegalArgumentException("Unknown or duplicate suffix-ablation option: " + args[i]); return result;
    }
    private static Path local(Path project, String path) throws IOException {
        Path result = project.resolve(path).toAbsolutePath().normalize(); if (!result.startsWith(project)) throw new IOException("Experiment paths must stay in project");
        Path existing = result; while (!Files.exists(existing) && existing.getParent() != null) existing = existing.getParent();
        if (!existing.toRealPath().startsWith(project.toRealPath())) throw new IOException("Experiment path resolves outside project"); return result;
    }
    private static void append(BufferedWriter writer, Object row, Budget budget) throws IOException { String data = json(row) + "\n"; budget.output(data); writer.write(data); }
    private static void write(Path path, Object row, Budget budget) throws IOException { text(path, json(row) + "\n", budget); }
    private static void text(Path path, String data, Budget budget) throws IOException { budget.output(data); Files.writeString(path, data, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
}
