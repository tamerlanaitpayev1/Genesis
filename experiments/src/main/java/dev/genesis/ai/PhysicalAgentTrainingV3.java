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
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Bounded CPU Monte Carlo return regression from explicit synthetic trajectories; not native training evidence. */
public final class PhysicalAgentTrainingV3 {
    public static final String BASELINE_SHA = "078cad98d16783cdd2e7714143e1a936045326c152a47cbf3daab10f43cb4c18";
    public static final int MAX_TRANSITIONS = 8192, MAX_TOTAL_STEPS = 12000, MAX_UPDATES = 200000;
    private static final long TRAIN_SEED = 3_100_001, HOLDOUT_SEED = 3_900_001, MAX_OUTPUT_BYTES = 48L * 1024 * 1024;
    private static final double DISCOUNT = .97;
    private PhysicalAgentTrainingV3() { }

    public record Config(int epochs, int rounds, int trainSeeds, int holdoutSeeds, int steps, int timeoutSeconds) {
        public Config {
            if (epochs < 1 || epochs > 12 || rounds < 1 || rounds > 3 || trainSeeds < 1 || trainSeeds > 8 || holdoutSeeds < 1 || holdoutSeeds > 4
                    || steps < 16 || steps > 96 || timeoutSeconds < 1 || timeoutSeconds > 180)
                throw new IllegalArgumentException("V3 bounded configuration exceeded");
            long rows = (long) rounds * trainSeeds * SyntheticExplorationWorld.FAMILIES.size() * steps;
            long totalSteps = rows + 2L * holdoutSeeds * SyntheticExplorationWorld.FAMILIES.size() * steps;
            long updates = (long) epochs * trainSeeds * SyntheticExplorationWorld.FAMILIES.size() * steps * rounds * (rounds + 1) / 2;
            if (rows > MAX_TRANSITIONS || totalSteps > MAX_TOTAL_STEPS || updates > MAX_UPDATES)
                throw new IllegalArgumentException("V3 collection/evaluation/update budget exceeded before execution");
        }
        public static Config defaults() { return new Config(8, 3, 8, 4, 96, 180); }
    }
    static final class Budget {
        final long deadline; int steps, updates; long bytes;
        Budget(int seconds) { deadline = System.nanoTime() + seconds * 1_000_000_000L; }
        void check() {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("V3 training interrupted");
            if (System.nanoTime() >= deadline) throw new IllegalStateException("V3 training deadline reached; no automatic retry");
        }
        void step() { check(); if (++steps > MAX_TOTAL_STEPS) throw new IllegalStateException("V3 total step budget exceeded"); }
        void update() { if ((updates & 127) == 0) check(); if (++updates > MAX_UPDATES) throw new IllegalStateException("V3 update budget exceeded"); }
        void output(String text) { bytes += text.getBytes(StandardCharsets.UTF_8).length; if (bytes > MAX_OUTPUT_BYTES) throw new IllegalStateException("V3 output budget exceeded"); }
    }
    private record Row(long seed, int family, int round, int step, String behavior, Intent action, double[] features, double reward, double targetReturn) {
        Row withReturn(double value) { return new Row(seed, family, round, step, behavior, action, features, reward, value); }
    }

    public static void main(String[] args) throws IOException { run(args, System.out); }
    public static int run(String[] args, PrintStream out) throws IOException {
        if (args.length == 1 && args[0].equals("--help")) {
            out.println("train-physical-v3 --out PROJECT_PATH [--epochs 8 --rounds 3 --train-seeds 8 --holdout-seeds 4 --steps 96 --timeout-seconds 180 --v2 PROJECT_MODEL_PATH]"); return 0;
        }
        var flags = options(args); Config defaults = Config.defaults();
        var config = new Config(number(flags, "--epochs", defaults.epochs()), number(flags, "--rounds", defaults.rounds()),
                number(flags, "--train-seeds", defaults.trainSeeds()), number(flags, "--holdout-seeds", defaults.holdoutSeeds()),
                number(flags, "--steps", defaults.steps()), number(flags, "--timeout-seconds", defaults.timeoutSeconds()));
        Path project = Path.of("").toAbsolutePath().normalize();
        Path output = projectPath(project, flags.getOrDefault("--out", "runs/ai-v3-" + System.currentTimeMillis()));
        Path baselinePath = projectPath(project, flags.getOrDefault("--v2", "minecraft-mod/src/main/resources/data/genesis/agent/local-policy-v2.txt"));
        if (Files.exists(output)) throw new IOException("V3 output already exists; preserve the previous run");
        if (Files.size(baselinePath) > AgentPolicy.MAX_MODEL_BYTES) throw new IOException("Oversized V2 baseline");
        AgentPolicy baseline = AgentPolicy.decode(Files.readString(baselinePath, StandardCharsets.UTF_8));
        if (baseline.version() != 2 || !baseline.sha256().equals(BASELINE_SHA)) throw new IOException("V3 comparison requires the pinned actual V2 artifact");
        Files.createDirectories(output.getParent()); Files.createDirectory(output);
        Budget budget = new Budget(config.timeoutSeconds());
        try (BufferedWriter dataset = Files.newBufferedWriter(output.resolve("transitions.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
             BufferedWriter episodes = Files.newBufferedWriter(output.resolve("episodes.ndjson"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            write(output.resolve("provenance.json"), provenance(config, baseline), budget);
            var rows = new ArrayList<Row>(); CandidatePolicyV3 candidate = CandidatePolicyV3.fromWeights(new double[256]);
            for (int round = 0; round < config.rounds(); round++) {
                for (int seed = 0; seed < config.trainSeeds(); seed++) for (int family = 0; family < SyntheticExplorationWorld.FAMILIES.size(); family++) {
                    budget.check(); long worldSeed = TRAIN_SEED + seed;
                    var world = new SyntheticExplorationWorld(worldSeed, family);
                    var random = new Random(worldSeed * 73 + family * 101L + round * 1009L);
                    var episode = new ArrayList<Row>();
                    for (int step = 0; step < config.steps() && world.alive(); step++) {
                        budget.step(); Observation view = world.observe(false); List<Intent> legal = CandidatePolicyV3.candidates(view);
                        int source = random.nextInt(4); Intent action; String behavior;
                        if (source < 2) { action = legal.get(random.nextInt(legal.size())); behavior = "uniform-v3-candidates"; }
                        else if (source == 2) {
                            // An explicit collection guide on the same V3 input, NOT the baseline evaluation contract.
                            action = baseline.decide(view).intent(); behavior = "frozen-v2-scoring-on-v3-view";
                            if (!legal.contains(action)) { action = legal.get(random.nextInt(legal.size())); behavior = "uniform-after-guide-mask"; }
                        } else { action = candidate.decide(view).intent(); behavior = "current-v3"; }
                        double[] features = CandidatePolicyV3.features(view, action);
                        double reward = world.execute(view, action, "synthetic-v3-collection");
                        episode.add(new Row(worldSeed, family, round, step, behavior, action, features, reward, 0));
                        if (rows.size() + episode.size() > MAX_TRANSITIONS) throw new IllegalStateException("V3 transition storage bound exceeded");
                    }
                    double discounted = 0;
                    for (int i = episode.size() - 1; i >= 0; i--) {
                        Row row = episode.get(i); discounted = Math.max(-8, Math.min(8, row.reward() + DISCOUNT * discounted)); episode.set(i, row.withReturn(discounted));
                    }
                    for (Row row : episode) { rows.add(row); append(dataset, rowJson(row), budget); }
                    var summary = new LinkedHashMap<>(world.metrics()); summary.put("split", "training"); summary.put("round", round); append(episodes, summary, budget);
                    dataset.flush(); episodes.flush();
                }
                candidate = fit(rows, candidate, config.epochs(), round, budget);
                writeText(output.resolve("candidate-round-" + round + ".txt"), candidate.encode(), budget);
                out.println("V3 synthetic round " + (round + 1) + ": " + rows.size() + " transitions; " + budget.steps + " total steps; no native quality claim.");
            }
            writeText(output.resolve("candidate-model.txt"), candidate.encode(), budget);
            if (!CandidatePolicyV3.decode(Files.readString(output.resolve("candidate-model.txt"))).sha256().equals(candidate.sha256()))
                throw new IOException("V3 saved candidate failed canonical reload");
            List<Map<String, Object>> oldResults = evaluate(baseline, true, config, budget, episodes);
            List<Map<String, Object>> newResults = evaluate(candidate, false, config, budget, episodes);
            episodes.flush();
            Map<String, Object> oldTotals = totals(oldResults), newTotals = totals(newResults);
            boolean eligible = eligible(oldTotals, newTotals);
            var report = new LinkedHashMap<String, Object>(); report.put("scope", "Synthetic heldout rollouts only; no Minecraft acquisition/survival claim");
            report.put("baselineModelHash", baseline.sha256()); report.put("candidateModelHash", candidate.sha256()); report.put("baseline", oldTotals); report.put("candidate", newTotals);
            report.put("baselineEpisodes", oldResults); report.put("candidateEpisodes", newResults); report.put("totalStepsIncludingEvaluation", budget.steps); report.put("sampleUpdates", budget.updates);
            report.put("transitions", rows.size()); report.put("eligibleForNativeEvaluation", eligible); report.put("promotionPerformed", false);
            report.put("gate", "Candidate first-delivery strictly improves; harvesting and eating do not regress; living count and total health do not regress; stopped motion alone cannot pass.");
            report.put("comparisonBudget", "Equal maximum selected actions per episode, NOT equal elapsed time. Per-episode ticks and per-arm tick totals differ with decisions. Initial health and short duration weaken the survival gate; no fixed-time survival or self-sufficiency claim.");
            report.put("limitation", "Different versioned sensors/candidate masks/memory and fitted weights; not an isolated learning ablation. Full-cube centred-body synthetic LOS and timings are approximations.");
            write(output.resolve("metrics.json"), report, budget);
            write(output.resolve("promotion.json"), Map.of("eligibleForNativeEvaluation", eligible, "promotionPerformed", false, "candidateHash", candidate.sha256(),
                    "decision", eligible ? "Requires independent native evaluation before packaging" : "NO_IMPROVEMENT_OR_REGRESSION; preserve candidate, do not package"), budget);
            out.println("V3 candidate " + candidate.sha256() + "; eligible for native evaluation=" + eligible + "; files=" + output);
            return 0;
        } catch (RuntimeException | IOException failure) {
            try { Files.writeString(output.resolve("failure.json"), json(Map.of("type", failure.getClass().getName(), "message", String.valueOf(failure.getMessage()),
                    "totalSteps", budget.steps, "sampleUpdates", budget.updates, "promotionPerformed", false)) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw new IOException("V3 synthetic training stopped; partial evidence retained at " + output + ": " + failure.getMessage(), failure);
        }
    }

    private static CandidatePolicyV3 fit(List<Row> rows, CandidatePolicyV3 previous, int epochs, int round, Budget budget) {
        double[] weights = previous.weights(); var order = new ArrayList<>(rows); var random = new Random(6_302_771L + round);
        for (int epoch = 0; epoch < epochs; epoch++) {
            Collections.shuffle(order, random); double rate = .14 / (1 + (round * epochs + epoch) * .06);
            for (Row row : order) {
                budget.update(); double prediction = 0, norm = 1;
                for (int i = 0; i < weights.length; i++) { prediction += weights[i] * row.features()[i]; norm += row.features()[i] * row.features()[i]; }
                double error = Math.max(-8, Math.min(8, prediction - row.targetReturn()));
                for (int i = 0; i < weights.length; i++) weights[i] -= rate * (error * row.features()[i] / norm + .00001 * weights[i]);
            }
        }
        return CandidatePolicyV3.fromWeights(weights);
    }
    private static List<Map<String, Object>> evaluate(AgentPolicy model, boolean oldSensor, Config config, Budget budget, BufferedWriter output) throws IOException {
        var results = new ArrayList<Map<String, Object>>();
        for (int seed = 0; seed < config.holdoutSeeds(); seed++) for (int family = 0; family < SyntheticExplorationWorld.FAMILIES.size(); family++) {
            var world = new SyntheticExplorationWorld(HOLDOUT_SEED + seed, family);
            for (int step = 0; step < config.steps() && world.alive(); step++) {
                budget.step(); Observation view = world.observe(oldSensor); world.execute(view, model.decide(view).intent(), "local-v" + model.version() + ":" + model.sha256());
            }
            var row = new LinkedHashMap<>(world.metrics()); row.put("split", "heldout"); row.put("modelVersion", model.version()); row.put("modelHash", model.sha256());
            results.add(Map.copyOf(row)); append(output, row, budget); output.flush();
        }
        return List.copyOf(results);
    }
    static Map<String, Object> totals(List<Map<String, Object>> episodes) {
        var result = new LinkedHashMap<String, Object>(); result.put("episodes", episodes.size());
        for (String key : List.of("harvested", "firstDelivered", "eaten", "drinks", "health", "ticks", "completedMoves", "repeatMoveEndpoints", "uniqueMoveEndpointsIncludingStart", "return", "cancelled"))
            result.put(key, episodes.stream().mapToDouble(row -> ((Number) row.get(key)).doubleValue()).sum());
        result.put("minimumFinalHealth", episodes.stream().mapToDouble(row -> value(row, "health")).min().orElseThrow());
        for (String need : List.of("hunger", "thirst", "fatigue"))
            result.put("maximumFinal" + Character.toUpperCase(need.charAt(0)) + need.substring(1), episodes.stream().mapToDouble(row -> value(row, need)).max().orElseThrow());
        result.put("alive", episodes.stream().filter(row -> Boolean.TRUE.equals(row.get("alive"))).count()); return Map.copyOf(result);
    }
    static boolean eligible(Map<String, Object> old, Map<String, Object> fresh) {
        return value(fresh, "firstDelivered") > value(old, "firstDelivered") && value(fresh, "harvested") > 0
                && value(fresh, "harvested") >= value(old, "harvested") && value(fresh, "eaten") >= value(old, "eaten")
                && value(fresh, "alive") >= value(old, "alive") && value(fresh, "health") >= value(old, "health") - 1e-9;
    }
    private static double value(Map<String, Object> map, String key) { return ((Number) map.get(key)).doubleValue(); }
    private static Map<String, Object> rowJson(Row row) {
        var result = new LinkedHashMap<String, Object>(); result.put("seed", row.seed()); result.put("family", SyntheticExplorationWorld.FAMILIES.get(row.family()));
        result.put("round", row.round()); result.put("step", row.step()); result.put("behavior", row.behavior()); result.put("sequence", row.action().sequence());
        result.put("kind", row.action().kind().name()); result.put("target", row.action().target() == null ? null : List.of(row.action().target().x(), row.action().target().y(), row.action().target().z()));
        result.put("item", row.action().resourceId()); result.put("count", row.action().count()); result.put("features", row.features()); result.put("realizedReward", row.reward()); result.put("discountedReturnTarget", row.targetReturn()); return result;
    }
    private static Map<String, Object> provenance(Config config, AgentPolicy baseline) throws IOException {
        var value = new LinkedHashMap<String, Object>(); value.put("format", "genesis-synthetic-physical-v3-monte-carlo-v1");
        value.put("sensor", AgentSensorV3.CONTRACT); value.put("policySemantics", CandidatePolicyV3.SEMANTICS); value.put("catalogHash", CandidatePolicyV3.CATALOG_SHA256);
        value.put("baselineHash", baseline.sha256()); value.put("featureNames", CandidatePolicyV3.FEATURES); value.put("discount", DISCOUNT);
        var code = new TreeMap<String, String>();
        for (Class<?> type : List.of(PhysicalAgentTrainingV3.class, Config.class, Budget.class, Row.class, SyntheticExplorationWorld.class,
                CandidatePolicyV3.class, CandidatePolicyV2.class, AgentSensorV3.class, AgentMovementV3.class, AgentSpatialMemory.class))
            code.put(type.getName(), classHash(type));
        value.put("selectedClassBytecodeSha256", code); value.put("javaVersion", System.getProperty("java.version"));
        value.put("trainSeedStart", TRAIN_SEED); value.put("heldoutSeedStart", HOLDOUT_SEED); value.put("families", SyntheticExplorationWorld.FAMILIES);
        value.put("config", Map.of("epochs", config.epochs(), "rounds", config.rounds(), "trainSeeds", config.trainSeeds(), "holdoutSeeds", config.holdoutSeeds(), "steps", config.steps(), "timeoutSeconds", config.timeoutSeconds()));
        value.put("limits", Map.of("transitions", MAX_TRANSITIONS, "allStepsIncludingEvaluation", MAX_TOTAL_STEPS, "sampleUpdates", MAX_UPDATES, "outputBytes", MAX_OUTPUT_BYTES));
        value.put("initialInputs", "One pristine wooden pickaxe in cargo, empty own barrel, finite coal, one berry bush regrowing600 synthetic ticks after harvest, nearby water; no gifts during rollouts.");
        value.put("reward", "4*delta squared hunger +5*delta squared thirst +3*delta squared fatigue +.08*health delta +.30*new harvested units +.25*first-delivered produced units -.03 -.0005*duration -.08 if cancelled; clipped8; NO position/novelty/idle-opportunity reward.");
        value.put("method", "From-zero linear weights; selected-action discounted-return regression, three bounded behavior rounds; NOT tabular optimal Q, proof of RL convergence, or native training data.");
        value.put("collectionBehavior", "50%uniform V3 candidates;25%actual frozen V2 scorer on same V3 input (masked fallback);25%current V3. The guide is not the heldout V2 evaluation.");
        value.put("visibility", "Exactly shared requested64-cell geometry; analytic centred-eye/full-unit-cube visibility with three target heights and range6. Finite loaded flat synthetic worlds; NOT arbitrary Minecraft shapes, actual nav timing, native chunks or real random ticks.");
        value.put("comparison", "Heldout V2 uses its original near3x3x3 plus cardinal2/3/4 sensor; V3 uses its explicit new sensor. No hidden resource positions enter either policy input.");
        value.put("comparisonBudget", "Action-budget comparison: identical maximum actions, varying elapsed synthetic ticks. Report per-arm tick totals, minimum final health and maximum final needs. Short episodes/initial health make survival weak; this is not a fixed-time survival test.");
        return value;
    }
    private static String classHash(Class<?> type) throws IOException {
        try (var input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            if (input == null) throw new IOException("Missing trainer provenance class: " + type.getName());
            byte[] bytes = input.readNBytes(1_048_577);
            if (bytes.length > 1_048_576) throw new IOException("Oversized trainer provenance class");
            try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
            catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
        }
    }
    private static Map<String, String> options(String[] args) {
        if (args.length % 2 != 0) throw new IllegalArgumentException("V3 options require value pairs"); var result = new HashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) {
            if (!Set.of("--out", "--v2", "--epochs", "--rounds", "--steps", "--train-seeds", "--holdout-seeds", "--timeout-seconds").contains(args[i]) || result.putIfAbsent(args[i], args[i + 1]) != null)
                throw new IllegalArgumentException("Unknown or duplicate V3 option: " + args[i]);
        }
        return result;
    }
    private static int number(Map<String, String> flags, String key, int fallback) { return flags.containsKey(key) ? Integer.parseInt(flags.get(key)) : fallback; }
    private static Path projectPath(Path project, String text) throws IOException {
        Path result = project.resolve(text).toAbsolutePath().normalize(); if (!result.startsWith(project)) throw new IOException("V3 paths must stay inside project");
        Path existing = result; while (!Files.exists(existing) && existing.getParent() != null) existing = existing.getParent();
        if (!existing.toRealPath().startsWith(project.toRealPath())) throw new IOException("V3 path resolves outside project"); return result;
    }
    private static void append(BufferedWriter writer, Object data, Budget budget) throws IOException { String text = json(data) + "\n"; budget.output(text); writer.write(text); }
    private static void write(Path file, Object data, Budget budget) throws IOException { writeText(file, json(data) + "\n", budget); }
    private static void writeText(Path file, String text, Budget budget) throws IOException { budget.output(text); Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
    static String json(Object value) {
        if (value == null) return "null";
        if (value instanceof String text) {
            var escaped = new StringBuilder("\"");
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\\' || c == '"') escaped.append('\\').append(c);
                else if (c < 32) escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                else escaped.append(c);
            }
            return escaped.append('"').toString();
        }
        if (value instanceof Number number) { if (!Double.isFinite(number.doubleValue())) throw new IllegalArgumentException("Nonfinite JSON evidence"); return value.toString(); }
        if (value instanceof Boolean) return value.toString();
        if (value instanceof double[] numbers) { var items = new ArrayList<String>(); for (double n : numbers) { if (!Double.isFinite(n)) throw new IllegalArgumentException("Nonfinite JSON evidence"); items.add(Double.toString(n)); } return "[" + String.join(",", items) + "]"; }
        if (value instanceof Map<?, ?> map) { var items = new TreeMap<String, String>(); map.forEach((k, v) -> items.put(k.toString(), json(v))); return "{" + String.join(",", items.entrySet().stream().map(e -> json(e.getKey()) + ":" + e.getValue()).toList()) + "}"; }
        if (value instanceof Iterable<?> iterable) { var items = new ArrayList<String>(); for (Object item : iterable) items.add(json(item)); return "[" + String.join(",", items) + "]"; }
        throw new IllegalArgumentException("Unsupported JSON evidence value");
    }
}
