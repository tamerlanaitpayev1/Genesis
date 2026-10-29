package dev.genesis.ai;

import dev.genesis.core.agent.*;
import dev.genesis.core.production.ToolCatalog;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Separate, bounded warm-start experiment. The first from-zero trainer and its evidence stay unchanged. */
public final class PhysicalAgentResidualTrainingV3 {
    static final long TRAIN_SEED = 3_100_001, VALIDATION_SEED = 3_900_001, TEST_SEED = 4_100_001;
    static final List<String> STATE_FEATURE_NAMES = List.of("bias", "hunger", "thirst", "fatigue", "injury", "cargo", "food", "wood",
            "pick_present", "pick_remaining", "observed_ripe_food", "observed_water", "observed_usable_barrels", "unvisited_moves", "known_cells", "mean_visit_frequency");
    private PhysicalAgentResidualTrainingV3() { }

    record Config(int rounds, int trainSeeds, int validationSeeds, int testSeeds, int steps, int timeoutSeconds) {
        Config {
            if (rounds < 1 || rounds > 3 || trainSeeds < 1 || trainSeeds > 6 || validationSeeds < 1 || validationSeeds > 2
                    || testSeeds < 1 || testSeeds > 4 || steps < 16 || steps > 96 || timeoutSeconds < 1 || timeoutSeconds > 180)
                throw new IllegalArgumentException("Residual experiment configuration exceeds predeclared bounds");
            if ((long) (rounds * trainSeeds + 3 * (validationSeeds + testSeeds)) * 3 * steps > PhysicalAgentTrainingV3.MAX_TOTAL_STEPS)
                throw new IllegalArgumentException("Collection plus all three evaluation arms exceeds total action bound");
        }
        static Config defaults() { return new Config(3, 6, 2, 4, 96, 180); }
    }
    private record Choices(List<Intent> intents, List<double[]> features, int greedy) { }

    public static void main(String[] args) throws IOException { run(args, System.out); }
    public static int run(String[] args, PrintStream output) throws IOException {
        if (args.length == 1 && args[0].equals("--help")) {
            output.println("train-physical-v3-residual --out PROJECT_PATH [--rounds 3 --train-seeds 6 --validation-seeds 2 --test-seeds 4 --steps 96 --timeout-seconds 180 --v2 PROJECT_MODEL_PATH]"); return 0;
        }
        var flags = options(args); var defaults = Config.defaults();
        var config = new Config(number(flags, "--rounds", defaults.rounds()), number(flags, "--train-seeds", defaults.trainSeeds()),
                number(flags, "--validation-seeds", defaults.validationSeeds()), number(flags, "--test-seeds", defaults.testSeeds()),
                number(flags, "--steps", defaults.steps()), number(flags, "--timeout-seconds", defaults.timeoutSeconds()));
        Path project = Path.of("").toAbsolutePath().normalize();
        Path destination = local(project, flags.getOrDefault("--out", "runs/ai-v3-residual-" + System.currentTimeMillis()));
        Path basePath = local(project, flags.getOrDefault("--v2", "minecraft-mod/src/main/resources/data/genesis/agent/local-policy-v2.txt"));
        if (Files.exists(destination)) throw new IOException("Output exists; preserve previous experiment");
        if (Files.size(basePath) > AgentPolicy.MAX_MODEL_BYTES) throw new IOException("Oversized baseline");
        CandidatePolicyV2 baseline = CandidatePolicyV2.decode(Files.readString(basePath, StandardCharsets.UTF_8));
        if (!baseline.sha256().equals(PhysicalAgentTrainingV3.BASELINE_SHA)) throw new IOException("Expected pinned packaged V2 artifact");
        Files.createDirectories(destination.getParent()); Files.createDirectory(destination);
        var budget = new PhysicalAgentTrainingV3.Budget(config.timeoutSeconds());
        var learner = new ResidualExpectedSarsaV3(baseline); CandidatePolicyV3 zeroShot = learner.model();
        try (var transitions = Files.newBufferedWriter(destination.resolve("transitions.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
             var episodes = Files.newBufferedWriter(destination.resolve("episodes.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            write(destination.resolve("provenance.json"), provenance(config, baseline, zeroShot), budget);
            text(destination.resolve("zero-shot-v3-model.txt"), zeroShot.encode(), budget);
            for (int round = 0; round < config.rounds(); round++) {
                for (int seed = 0; seed < config.trainSeeds(); seed++) for (int family = 0; family < SyntheticResidualWorld.FAMILIES.size(); family++) {
                    budget.check(); var world = new SyntheticResidualWorld(TRAIN_SEED + seed, family);
                    var random = new Random((TRAIN_SEED + seed) * 73 + family * 101L + round * 1009L);
                    for (int step = 0; step < config.steps() && world.alive(); step++) {
                        budget.step(); CandidatePolicyV3 model = learner.model(); Observation before = world.observe(false);
                        var choices = choices(model, before); boolean exploring = random.nextDouble() < ResidualExpectedSarsaV3.EPSILON;
                        int chosen = exploring ? random.nextInt(choices.intents().size()) : choices.greedy();
                        Intent action = choices.intents().get(chosen); double[] features = choices.features().get(chosen);
                        double[] mean = ResidualExpectedSarsaV3.expectedFeatures(choices.features(), choices.greedy()), state = stateFeatures(before);
                        var counters = world.metrics();
                        double reward = world.execute(before, action, "synthetic-residual-v3");
                        Observation after = world.alive() ? world.observe(false) : null;
                        double[] nextState = after == null ? null : stateFeatures(after);
                        budget.update(); var update = learner.update(state, features, mean, reward, nextState, !world.alive());
                        var row = transition(world, before, action, model, features, reward, counters, "training", step);
                        row.put("round", round); row.put("collection", exploring ? "epsilon-uniform" : "warm-residual-greedy");
                        row.put("candidateCount", choices.intents().size()); row.put("selectedIndex", chosen); row.put("greedyIndex", choices.greedy());
                        row.put("selectedProbability", ResidualExpectedSarsaV3.probability(choices.intents().size(), choices.greedy(), chosen));
                        row.put("expectedFeatures", vector(mean)); row.put("stateFeatures", state); row.put("nextStateFeatures", nextState);
                        row.put("td", updateJson(update)); row.put("residualModelHashAfter", learner.model().sha256());
                        row.put("budgetTruncationAfter", step + 1 == config.steps() && world.alive()); append(transitions, row, budget);
                    }
                    var episode = new LinkedHashMap<>(world.metrics()); episode.put("split", "training"); episode.put("round", round);
                    append(episodes, episode, budget); transitions.flush(); episodes.flush();
                }
                text(destination.resolve("candidate-round-" + round + ".txt"), learner.model().encode(), budget);
                write(destination.resolve("learning-state-round-" + round + ".json"), Map.of("residual", learner.residual(), "valueWeights", learner.valueWeights(), "updates", learner.updates()), budget);
                output.println("Residual V3 round " + (round + 1) + "; own transitions=" + learner.updates() + "; no native improvement claim.");
            }
            CandidatePolicyV3 candidate = learner.model(); text(destination.resolve("candidate-model.txt"), candidate.encode(), budget);
            if (!CandidatePolicyV3.decode(Files.readString(destination.resolve("candidate-model.txt"))).sha256().equals(candidate.sha256()))
                throw new IOException("Saved residual candidate failed canonical reload");
            var report = new LinkedHashMap<String, Object>();
            for (String split : List.of("validation", "test")) {
                long seed = split.equals("validation") ? VALIDATION_SEED : TEST_SEED;
                int count = split.equals("validation") ? config.validationSeeds() : config.testSeeds();
                var old = evaluate(baseline, true, "v2", split, seed, count, config, budget, transitions, episodes);
                var zero = evaluate(zeroShot, false, "zero-shot-v3", split, seed, count, config, budget, transitions, episodes);
                var trained = evaluate(candidate, false, "learned-v3", split, seed, count, config, budget, transitions, episodes);
                var oldTotals = PhysicalAgentTrainingV3.totals(old);
                var zeroTotals = PhysicalAgentTrainingV3.totals(zero);
                var newTotals = PhysicalAgentTrainingV3.totals(trained);
                report.put(split, Map.of("baseline", oldTotals, "zeroShot", zeroTotals, "candidate", newTotals,
                        "baselineEpisodes", old, "zeroShotEpisodes", zero, "candidateEpisodes", trained,
                        "gateAgainstV2", PhysicalAgentTrainingV3.eligible(oldTotals, newTotals),
                        "sameGateAgainstZeroShot", PhysicalAgentTrainingV3.eligible(zeroTotals, newTotals),
                        "zeroShotGateAgainstV2", PhysicalAgentTrainingV3.eligible(oldTotals, zeroTotals)));
            }
            @SuppressWarnings("unchecked") var test = (Map<String, Object>) report.get("test");
            boolean eligible = Boolean.TRUE.equals(test.get("gateAgainstV2")), learningGain = Boolean.TRUE.equals(test.get("sameGateAgainstZeroShot"));
            report.put("scope", "Synthetic action-budget comparison only; explicit full-cube, flat-world and simplified physiology/timing assumptions remain.");
            report.put("method", ResidualExpectedSarsaV3.METHOD); report.put("baselineHash", baseline.sha256()); report.put("zeroShotHash", zeroShot.sha256());
            report.put("candidateHash", candidate.sha256()); report.put("totalStepsIncludingAllEvaluation", budget.steps); report.put("sampleUpdates", budget.updates);
            report.put("residualL1", ResidualExpectedSarsaV3.l1(learner.residual())); report.put("valueL1", ResidualExpectedSarsaV3.l1(learner.valueWeights()));
            report.put("eligibleForNativeEvaluation", eligible); report.put("learningGainOverZeroShot", learningGain); report.put("promotionPerformed", false);
            report.put("comparisonBudget", "Equal maximum actions; elapsed ticks differ. Per-arm summed ticks, minimum final health and maximum final needs are reported. No fixed-time or long-term survival claim.");
            write(destination.resolve("metrics.json"), report, budget);
            write(destination.resolve("promotion.json"), Map.of("eligibleForNativeEvaluation", eligible, "learningGainOverZeroShot", learningGain,
                    "candidateHash", candidate.sha256(), "promotionPerformed", false, "decision", eligible
                            ? "Synthetic gate passed; independent native evaluation required; inspect zero-shot comparison before attributing any learning gain"
                            : "NO_IMPROVEMENT_OR_REGRESSION; preserve candidate, do not package"), budget);
            output.println("Residual V3 candidate " + candidate.sha256() + "; synthetic gate=" + eligible + "; learning gain over zero-shot=" + learningGain);
            return 0;
        } catch (IOException | RuntimeException failure) {
            try { Files.writeString(destination.resolve("failure.json"), PhysicalAgentTrainingV3.json(Map.of("type", failure.getClass().getName(),
                    "message", String.valueOf(failure.getMessage()), "totalSteps", budget.steps, "sampleUpdates", budget.updates, "promotionPerformed", false)), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
            catch (IOException secondary) { failure.addSuppressed(secondary); }
            throw new IOException("Residual experiment stopped; partial evidence preserved at " + destination, failure);
        }
    }

    private static Choices choices(CandidatePolicyV3 model, Observation view) {
        var intents = CandidatePolicyV3.candidates(view); var features = new ArrayList<double[]>(); int greedy = 0; double best = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < intents.size(); i++) { double[] values = CandidatePolicyV3.features(view, intents.get(i)); features.add(values); double score = model.score(values); if (score > best) { best = score; greedy = i; } }
        return new Choices(intents, List.copyOf(features), greedy);
    }
    static double[] stateFeatures(Observation view) {
        double[] values = new double[16]; values[0] = 1; values[1] = view.needs().hunger() / 100; values[2] = view.needs().thirst() / 100;
        values[3] = view.needs().fatigue() / 100; values[4] = 1 - view.needs().health() / 100;
        values[5] = unit(view.cargo().values().stream().mapToLong(Integer::longValue).sum() / 64.0);
        values[6] = unit((view.cargo().getOrDefault("minecraft:sweet_berries", 0) + view.cargo().getOrDefault("minecraft:bread", 0)) / 16.0);
        values[7] = unit((view.cargo().getOrDefault("minecraft:oak_log", 0) + view.cargo().getOrDefault("minecraft:oak_planks", 0)) / 16.0);
        for (var tool : view.equipment().remainingUses().entrySet()) if (ToolCatalog.require(tool.getKey()).kind() == ToolCatalog.Kind.PICKAXE) {
            values[8] = 1; values[9] = tool.getValue() / (double) ToolCatalog.maxUses(tool.getKey());
        }
        for (var block : view.blocks()) {
            if (block.blockId().equals("minecraft:sweet_berry_bush") && "3".equals(block.properties().get("age"))
                    || block.blockId().equals("minecraft:wheat") && "7".equals(block.properties().get("age"))) values[10] += 1.0 / 8;
            if (block.blockId().equals("minecraft:water")) values[11] += 1.0 / 8;
            if (block.blockId().equals("minecraft:barrel") && !AgentContainerAccess.unavailable(block)) values[12] += 1.0 / 8;
        }
        var visited = new HashSet<Position>(); double visits = 0;
        for (var cell : view.spatialMemory().cells()) { visited.add(cell.position()); visits += cell.visitCount(); }
        values[13] = AgentMovementV3.destinations(view).stream().filter(p -> !visited.contains(p)).count() / 24.0;
        values[14] = visited.size() / 64.0; values[15] = visited.isEmpty() ? 0 : visits / (visited.size() * 255.0);
        for (int i = 0; i < values.length; i++) values[i] = unit(values[i]); return values;
    }
    private static double unit(double value) { return Math.max(0, Math.min(1, value)); }

    private static List<Map<String, Object>> evaluate(AgentPolicy model, boolean oldSensor, String arm, String split, long seedStart, int seeds,
            Config config, PhysicalAgentTrainingV3.Budget budget, BufferedWriter transitions, BufferedWriter episodes) throws IOException {
        var results = new ArrayList<Map<String, Object>>();
        for (int seed = 0; seed < seeds; seed++) for (int family = 0; family < SyntheticResidualWorld.FAMILIES.size(); family++) {
            budget.check(); var world = new SyntheticResidualWorld(seedStart + seed, family);
            for (int step = 0; step < config.steps() && world.alive(); step++) {
                budget.step(); var before = world.observe(oldSensor); var decision = model.decide(before); var counters = world.metrics();
                double[] features = model.version() == 2 ? CandidatePolicyV2.features(before, decision.intent()) : CandidatePolicyV3.features(before, decision.intent());
                double reward = world.execute(before, decision.intent(), "local-v" + model.version() + ":" + model.sha256());
                var row = transition(world, before, decision.intent(), model, features, reward, counters, split, step);
                row.put("arm", arm); row.put("candidateCount", decision.candidateCount()); row.put("selectedScore", decision.score());
                row.put("budgetTruncationAfter", step + 1 == config.steps() && world.alive()); append(transitions, row, budget);
            }
            var episode = new LinkedHashMap<>(world.metrics()); episode.put("split", split); episode.put("arm", arm); episode.put("modelHash", model.sha256());
            results.add(Map.copyOf(episode)); append(episodes, episode, budget); transitions.flush(); episodes.flush();
        }
        return List.copyOf(results);
    }
    private static Map<String, Object> transition(SyntheticResidualWorld world, Observation issued, Intent action, AgentPolicy model,
            double[] features, double reward, Map<String, Object> counters, String split, int step) {
        var episode = world.lastOutcome(); if (episode.after() == null || episode.sequence() != action.sequence()) throw new IllegalStateException("Missing actual terminal outcome");
        var row = new LinkedHashMap<String, Object>(); row.put("split", split); row.put("seed", world.seed); row.put("family", SyntheticResidualWorld.FAMILIES.get(world.family));
        row.put("step", step); row.put("sequence", action.sequence()); row.put("residentId", issued.residentId()); row.put("modelVersion", model.version()); row.put("modelHash", model.sha256());
        row.put("action", action(action)); row.put("before", body(episode.before().body()));
        row.put("accepted", episode.accepted().equals(episode.before().body()) ? Map.of("sameBodyAs", "before") : body(episode.accepted())); row.put("after", body(episode.after()));
        row.put("result", episode.result()); row.put("reason", world.lastReason()); row.put("deathReason", world.lastDeathReason()); row.put("features", vector(features)); row.put("reward", reward);
        row.put("issuedCellCount", issued.blocks().size()); row.put("countersBefore", counters(counters)); row.put("countersAfter", counters(world.metrics()));
        return row;
    }
    private static Map<String, Object> counters(Map<String, Object> metrics) {
        var result = new LinkedHashMap<String, Object>();
        for (String key : List.of("harvested", "firstDelivered", "eaten", "drinks", "cancelled", "produced", "consumed", "store", "tools")) result.put(key, metrics.get(key)); return result;
    }
    private static Map<String, Object> body(AgentExperience.Body body) {
        return Map.of("tick", body.tick(), "position", List.of(body.position().x(), body.position().y(), body.position().z()),
                "needs", List.of(body.needs().hunger(), body.needs().thirst(), body.needs().fatigue(), body.needs().health()), "cargo", body.cargo(),
                "equipmentKnown", body.equipment().known(), "equipment", body.equipment().remainingUses());
    }
    private static Map<String, Object> action(Intent action) {
        var value = new LinkedHashMap<String, Object>(); value.put("kind", action.kind().name()); value.put("item", action.resourceId()); value.put("count", action.count());
        value.put("target", action.target() == null ? null : List.of(action.target().x(), action.target().y(), action.target().z())); return value;
    }
    private static Map<String, Object> updateJson(ResidualExpectedSarsaV3.Update u) {
        return Map.of("stateValue", u.stateValue(), "centredAdvantage", u.centredAdvantage(), "nextValue", u.nextValue(), "target", u.target(),
                "rawError", u.rawError(), "appliedError", u.appliedError(), "residualL1", u.residualL1(), "valueL1", u.valueL1(), "updates", u.updates());
    }
    private static Map<String, Object> provenance(Config config, CandidatePolicyV2 base, CandidatePolicyV3 zeroShot) throws IOException {
        var result = new LinkedHashMap<String, Object>(); result.put("format", "genesis-synthetic-residual-v3-transition-v1"); result.put("method", ResidualExpectedSarsaV3.METHOD);
        result.put("baselineHash", base.sha256()); result.put("zeroShotHash", zeroShot.sha256()); result.put("modelSemantics", zeroShot.semantics());
        result.put("sensor", AgentSensorV3.CONTRACT); result.put("features", CandidatePolicyV3.FEATURES); result.put("catalogHash", CandidatePolicyV3.CATALOG_SHA256);
        result.put("stateFeatures", STATE_FEATURE_NAMES); result.put("trainSeedStart", TRAIN_SEED); result.put("validationSeedStart", VALIDATION_SEED); result.put("testSeedStart", TEST_SEED);
        result.put("config", Map.of("rounds", config.rounds(), "trainSeeds", config.trainSeeds(), "validationSeeds", config.validationSeeds(), "testSeeds", config.testSeeds(), "steps", config.steps(), "timeoutSeconds", config.timeoutSeconds()));
        result.put("learning", Map.of("epsilon", ResidualExpectedSarsaV3.EPSILON, "gamma", ResidualExpectedSarsaV3.GAMMA, "residualRate", ResidualExpectedSarsaV3.ACTOR_RATE,
                "valueRate", ResidualExpectedSarsaV3.VALUE_RATE, "residualL1", ResidualExpectedSarsaV3.MAX_RESIDUAL_L1, "valueL1", ResidualExpectedSarsaV3.MAX_VALUE_L1, "errorClip", ResidualExpectedSarsaV3.ERROR_CLIP));
        result.put("limits", Map.of("totalActionsIncludingEvaluation", 12000, "outputBytes", 48L * 1024 * 1024, "taskHeapMiB", 256, "activeProcessors", 2));
        result.put("traceEncoding", "Feature vectors use the smaller exact representation: dense array or {size, nonzero:[[index,value],...]}; omitted entries are positive zero. Negative zero is retained. Accepted {sameBodyAs:before} is emitted only after full Body equality. Critic starts at zero and is reconstructible from state features/TD updates; exact round checkpoints retained. No recursive episode history or invented observations.");
        result.put("assumptions", "Identical copied numerical synthetic world/reward to the failed first learner: centred full-cube LOS, finite flat maps, simplified need/action timing and600-tick berry regrowth; no native-equivalence claim.");
        result.put("privacy", "Policies consume only shared requested/visible cells and own body/episode/spatial memory. Executor map and true container quantities are not policy inputs.");
        result.put("credit", "Q=own state value + centred residual advantage; expected next Q is own next state value. Frozen V2 scores are policy priors only, never TD targets. Last action-budget step bootstraps if alive.");
        result.put("comparison", "V2 uses frozen old sensor; zero-shot and learned V3 share new sensor/masks. Gate unchanged against V2; additional same gate against zero-shot. Validation seeds were already inspected; new test seeds declared before this run.");
        result.put("comparisonBudget", "Equal maximum action count, not equal time; record ticks and final worst needs/health. Short-run survival is weak, flat trajectories do not demonstrate learned stairs.");
        result.put("promotion", "Always false here; failed candidates retained. Synthetic success requires independent native evaluation, not automatic packaging.");
        var hashes = new TreeMap<String, String>();
        for (Class<?> type : List.of(PhysicalAgentResidualTrainingV3.class, Config.class, Choices.class, ResidualExpectedSarsaV3.class, SyntheticResidualWorld.class,
                PhysicalAgentTrainingV3.class, CandidatePolicyV3.class, CandidatePolicyV2.class, CandidatePolicy.class,
                AgentSensorV3.class, AgentMovementV3.class, AgentSpatialMemory.class, AgentExperience.class, AgentEquipment.class, ToolCatalog.class)) hashes.put(type.getName(), classHash(type));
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
    static Object vector(double[] values) {
        var nonzero = new ArrayList<List<Number>>();
        for (int i = 0; i < values.length; i++) if (Double.doubleToRawLongBits(values[i]) != 0) nonzero.add(List.of(i, values[i]));
        var sparse = Map.of("size", values.length, "nonzero", nonzero);
        return PhysicalAgentTrainingV3.json(sparse).length() < PhysicalAgentTrainingV3.json(values).length() ? sparse : values;
    }
    private static Map<String, String> options(String[] args) {
        if (args.length % 2 != 0) throw new IllegalArgumentException("Options require value pairs"); var result = new HashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) if (!Set.of("--out", "--v2", "--rounds", "--train-seeds", "--validation-seeds", "--test-seeds", "--steps", "--timeout-seconds").contains(args[i])
                || result.putIfAbsent(args[i], args[i + 1]) != null) throw new IllegalArgumentException("Unknown or duplicate residual option: " + args[i]); return result;
    }
    private static int number(Map<String, String> flags, String name, int fallback) { return flags.containsKey(name) ? Integer.parseInt(flags.get(name)) : fallback; }
    private static Path local(Path project, String path) throws IOException {
        Path result = project.resolve(path).toAbsolutePath().normalize(); if (!result.startsWith(project)) throw new IOException("Residual paths must stay in project");
        Path existing = result; while (!Files.exists(existing) && existing.getParent() != null) existing = existing.getParent();
        if (!existing.toRealPath().startsWith(project.toRealPath())) throw new IOException("Residual path resolves outside project"); return result;
    }
    private static void append(BufferedWriter out, Object data, PhysicalAgentTrainingV3.Budget budget) throws IOException { String encoded = PhysicalAgentTrainingV3.json(data) + "\n"; budget.output(encoded); out.write(encoded); }
    private static void write(Path file, Object data, PhysicalAgentTrainingV3.Budget budget) throws IOException { text(file, PhysicalAgentTrainingV3.json(data) + "\n", budget); }
    private static void text(Path file, String data, PhysicalAgentTrainingV3.Budget budget) throws IOException { budget.output(data); Files.writeString(file, data, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
}
