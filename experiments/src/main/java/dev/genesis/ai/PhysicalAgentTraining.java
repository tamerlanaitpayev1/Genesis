package dev.genesis.ai;

import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.CandidatePolicy;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/**
 * CPU-only synthetic pretraining for the physical protocol, completely separate from the
 * old global-state LinearPolicy. The explicit offline utility below is a designer prior,
 * not evidence of discovery, independent goals, human cognition or Minecraft survival.
 * Only fitted weights and feature extraction are used by the Minecraft controller.
 */
public final class PhysicalAgentTraining {
    public static final int SCENARIOS_PER_SEED = 24, MAX_UPDATES = 1_000_000;
    private static final String OWNER = "synthetic-resident";
    private static final long TRAIN_SEED = 130_001, HOLDOUT_SEED = 730_001;
    private PhysicalAgentTraining() { }

    public record Config(int epochs, int trainSeeds, int holdoutSeeds, int timeoutSeconds) {
        public Config {
            if (epochs < 1 || epochs > 64 || trainSeeds < 1 || trainSeeds > 64 || holdoutSeeds < 1 || holdoutSeeds > 32
                    || timeoutSeconds < 1 || timeoutSeconds > 300) throw new IllegalArgumentException("Training bounds exceeded");
        }
        public static Config defaults() { return new Config(24, 32, 8, 180); }
    }

    public record Row(long seed, int scenario, Intent candidate, double[] features, double utility) {
        public Row {
            if (candidate == null || features == null || features.length != CandidatePolicy.FEATURES.size()
                    || !Double.isFinite(utility) || Math.abs(utility) > 16 || scenario < 0 || scenario >= SCENARIOS_PER_SEED)
                throw new IllegalArgumentException("Invalid bounded training row");
            features = features.clone();
            for (double feature : features) if (!Double.isFinite(feature) || Math.abs(feature) > 1)
                throw new IllegalArgumentException("Invalid bounded training feature");
        }
        @Override public double[] features() { return features.clone(); }
    }
    public record Example(long seed, int scenario, Observation observation, List<Row> rows) {
        public Example {
            if (observation == null || rows == null || rows.isEmpty() || rows.size() > CandidatePolicy.MAX_CANDIDATES)
                throw new IllegalArgumentException("Invalid bounded training example");
            rows = List.copyOf(rows);
        }
    }
    public record Metrics(int observations, int candidates, int supportedBestKinds, double meanSquaredError,
                          double agreement, double macroRecall, double constantWaitAgreement,
                          double meanUtilityRegret, double withoutMemoryUtilityRegret, int memoryObservations,
                          double bestConstantKindAgreement, int fullMemoryObservations,
                          int satiationPairs, int satiationPairsPreferredCorrectly) { }
    public record Result(CandidatePolicy model, Metrics training, Metrics heldout, int sampleUpdates) { }

    public static void main(String[] args) throws Exception {
        Config defaults = Config.defaults();
        var options = options(args);
        Config config = new Config(number(options, "--epochs", defaults.epochs()), number(options, "--train-seeds", defaults.trainSeeds()),
                number(options, "--holdout-seeds", defaults.holdoutSeeds()), number(options, "--timeout-seconds", defaults.timeoutSeconds()));
        if (!options.containsKey("--out")) throw new IllegalArgumentException("Supply a NEW output directory with --out, inside project/runs");
        Path output = newOutputDirectory(Path.of(options.get("--out")));
        long deadline = System.nanoTime() + config.timeoutSeconds() * 1_000_000_000L;
        try {
            List<Example> training = curriculum(TRAIN_SEED, config.trainSeeds(), deadline);
            List<Example> heldout = curriculum(HOLDOUT_SEED, config.holdoutSeeds(), deadline);
            Result result = train(training, heldout, config, deadline);
            writeDataset(output.resolve("synthetic-curriculum.csv"), training, heldout, deadline);
            writeNew(output.resolve("model.txt"), result.model().encode());
            // Verify the exact saved bytes, not just the in-memory model.
            CandidatePolicy reloaded = CandidatePolicy.decode(Files.readString(output.resolve("model.txt"), StandardCharsets.UTF_8));
            if (!reloaded.sha256().equals(result.model().sha256())) throw new IllegalStateException("Saved model hash differs");
            writeNew(output.resolve("metrics.json"), metricsJson(result));
            writeNew(output.resolve("manifest.json"), manifest(config, result));
            writeNew(output.resolve("README.md"), description(result));
            System.out.println("Synthetic physical-policy pretraining completed: " + output);
            System.out.println("Model SHA-256: " + reloaded.sha256());
            System.out.println("Heldout candidate agreement: " + result.heldout().agreement()
                    + "; macro recall: " + result.heldout().macroRecall() + "; best constant-kind baseline: " + result.heldout().bestConstantKindAgreement());
        } catch (Exception failure) {
            writeNew(output.resolve("failure.txt"), failure.getClass().getName() + ": " + failure.getMessage() + "\n");
            throw failure;
        }
    }

    public static Result train(List<Example> training, List<Example> heldout, Config config, long deadline) {
        if (training == null || heldout == null || training.isEmpty() || heldout.isEmpty()
                || training.size() > 64 * SCENARIOS_PER_SEED || heldout.size() > 32 * SCENARIOS_PER_SEED)
            throw new IllegalArgumentException("Both bounded splits are required");
        var rows = new ArrayList<Row>();
        for (Example example : training) {
            check(deadline);
            if ((long) (rows.size() + example.rows().size()) * config.epochs() > MAX_UPDATES)
                throw new IllegalArgumentException("Requested training exceeds 1,000,000 sample updates");
            rows.addAll(example.rows());
        }
        long updates = (long) rows.size() * config.epochs();
        if (rows.isEmpty() || updates > MAX_UPDATES) throw new IllegalArgumentException("Requested training exceeds 1,000,000 sample updates");
        var trainingSeeds = new java.util.HashSet<Long>();
        for (Example example : training) trainingSeeds.add(example.seed());
        for (Example example : heldout) if (trainingSeeds.contains(example.seed())) throw new IllegalArgumentException("Training and heldout seeds overlap");
        double[] weights = new double[CandidatePolicy.FEATURES.size()];
        Random shuffle = new Random(902_731);
        int iterations = 0;
        for (int epoch = 0; epoch < config.epochs(); epoch++) {
            check(deadline); Collections.shuffle(rows, shuffle);
            double rate = 0.16 / (1 + epoch * 0.035);
            for (Row row : rows) {
                if ((iterations++ & 127) == 0) check(deadline);
                double predicted = 0, norm = 1;
                for (int j = 0; j < weights.length; j++) { predicted += weights[j] * row.features[j]; norm += row.features[j] * row.features[j]; }
                double error = Math.max(-8, Math.min(8, predicted - row.utility()));
                for (int j = 0; j < weights.length; j++) weights[j] -= rate * (error * row.features[j] / norm + 0.00001 * weights[j]);
            }
        }
        CandidatePolicy model = CandidatePolicy.fromWeights(weights);
        return new Result(model, evaluate(model, training, deadline), evaluate(model, heldout, deadline), iterations);
    }

    public static List<Example> curriculum(long firstSeed, int seedCount, long deadline) {
        if (seedCount < 1 || seedCount > 64) throw new IllegalArgumentException("Seed count outside bounded curriculum");
        var result = new ArrayList<Example>();
        for (int seedIndex = 0; seedIndex < seedCount; seedIndex++) {
            long seed = Math.addExact(firstSeed, seedIndex);
            for (int scenario = 0; scenario < SCENARIOS_PER_SEED; scenario++) {
                check(deadline);
                // The final four pairs hold history/geometry/cargo fixed and change only
                // the current relevant deficit. This includes the full eight-episode bound.
                int scene = scenario >= 16 ? scenario - scenario % 2 : scenario;
                Observation view = scenario(new Random(seed * 37 + scene), scenario);
                var rows = new ArrayList<Row>();
                for (Intent candidate : CandidatePolicy.candidates(view)) {
                    double[] features = CandidatePolicy.features(view, candidate);
                    rows.add(new Row(seed, scenario, candidate, features, syntheticUtility(view, candidate)));
                }
                result.add(new Example(seed, scenario, view, rows));
            }
        }
        return List.copyOf(result);
    }

    /** Procedural fixture observations, never presented as observations collected from Minecraft. */
    private static Observation scenario(Random random, int scenario) {
        int scene = scenario >= 16 ? scenario - scenario % 2 : scenario;
        int shiftX = random.nextInt(101) - 50, shiftZ = random.nextInt(101) - 50;
        Position home = new Position(shiftX, 64, shiftZ);
        Needs needs = new Needs(random.nextDouble() * 100, random.nextDouble() * 100,
                random.nextDouble() * 100, 25 + random.nextDouble() * 75);
        var blocks = new ArrayList<SeenBlock>();
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            blocks.add(new SeenBlock(new Position(shiftX + x, 63, shiftZ + z), "minecraft:dirt"));
            blocks.add(new SeenBlock(new Position(shiftX + x, 64, shiftZ + z), "minecraft:air"));
            blocks.add(new SeenBlock(new Position(shiftX + x, 65, shiftZ + z), "minecraft:air"));
        }
        if (scene % 6 != 0 || scenario >= 16) blocks.add(new SeenBlock(new Position(shiftX + 4, 64, shiftZ), "minecraft:barrel"));
        if (scene % 5 != 0) blocks.add(new SeenBlock(new Position(shiftX + 3, 64, shiftZ - 1), "minecraft:oak_log"));
        if (scene % 4 != 0) blocks.add(new SeenBlock(new Position(shiftX + 3, 64, shiftZ + 2), "minecraft:sweet_berry_bush", Map.of("age", "3")));
        if (scene % 3 != 0 || scenario >= 16) blocks.add(new SeenBlock(new Position(shiftX + 1, 63, shiftZ + 4), "minecraft:water", Map.of("level", "0")));
        if (scene % 3 == 0) blocks.add(new SeenBlock(new Position(shiftX - 3, 64, shiftZ), "minecraft:crafting_table"));
        if (scene % 4 == 0) blocks.add(new SeenBlock(new Position(shiftX - 3, 64, shiftZ + 3), "minecraft:wheat", Map.of("age", "7")));
        blocks.add(new SeenBlock(new Position(shiftX - 2, 64, shiftZ + 3), "minecraft:short_grass"));
        blocks.add(new SeenBlock(new Position(shiftX - 2, 65, shiftZ - 2), "minecraft:oak_leaves"));
        Map<String, Integer> cargo = switch (scene % 6) {
            case 0 -> Map.of();
            case 1 -> Map.of("minecraft:sweet_berries", 1 + random.nextInt(12));
            case 2 -> Map.of("minecraft:oak_log", 1 + random.nextInt(10));
            case 3 -> Map.of("minecraft:oak_planks", 4 + random.nextInt(10), "minecraft:stick", 2);
            case 4 -> Map.of("minecraft:wheat", 3 + random.nextInt(10));
            default -> Map.of("minecraft:oak_log", 48, "minecraft:sweet_berries", 12);
        };
        if (scenario >= 16) cargo = Map.of();
        Observation first = new Observation("synthetic-issued-1", OWNER, 10, 1, home, needs, cargo, blocks, "IDLE");
        if (scenario < 16 && scenario % 2 == 0) return first;
        List<Intent> choices = CandidatePolicy.candidates(first);
        Kind rememberedKind = scenario < 16 ? null : switch ((scene - 16) / 2) {
            case 1 -> Kind.DRINK;
            case 2 -> Kind.REST;
            default -> Kind.EAT;
        };
        Intent earlier = rememberedKind == null ? choices.get(random.nextInt(choices.size()))
                : choices.stream().filter(choice -> choice.kind() == rememberedKind).findFirst().orElseThrow();
        int episodeCount = scenario >= 16 ? AgentExperience.MAX_EPISODES : 1 + scenario / 2;
        var memory = AgentExperience.empty(OWNER);
        Needs historyNeeds = scenario >= 16 ? new Needs(95, 95, 95, 100) : needs;
        boolean cancelled = scenario < 16 && scenario % 4 == 1;
        for (int episode = 0; episode < episodeCount; episode++) {
            long tick = 10L + episode * 3, sequence = episode + 1;
            Observation historical = new Observation("synthetic-history-" + sequence, OWNER, tick, sequence, home,
                    historyNeeds, cargo, blocks, "IDLE", new Feedback("AGENT", sequence - 1, "NONE", "synthetic"), memory);
            Intent action = new Intent(historical.token(), sequence, earlier.kind(), earlier.target(), earlier.resourceId(), earlier.count());
            var accepted = new AgentExperience.Body(tick + 1, home, historyNeeds, cargo);
            memory = AgentExperience.begin(memory, historical, action, "synthetic-outcome", accepted);
            Needs afterNeeds = cancelled ? historyNeeds : hypotheticalNeeds(historyNeeds, action.kind());
            Position afterPosition = !cancelled && action.kind() == Kind.MOVE ? action.target() : home;
            var after = new AgentExperience.Body(tick + 2, afterPosition, afterNeeds, cargo);
            memory = AgentExperience.finish(memory, sequence, after, cancelled ? "CANCELLED" : "COMPLETED");
            historyNeeds = afterNeeds;
        }
        if (scenario >= 16) {
            double deficit = scenario % 2 == 0 ? 95 : 0;
            needs = new Needs(rememberedKind == Kind.EAT ? deficit : 0, rememberedKind == Kind.DRINK ? deficit : 0,
                    rememberedKind == Kind.REST ? deficit : 0, 100);
        }
        return new Observation("synthetic-current", OWNER, 100, episodeCount + 1, home, needs, cargo, blocks, "IDLE",
                new Feedback("AGENT", episodeCount, cancelled ? "CANCELLED" : "COMPLETED", "synthetic fixture outcome"), memory);
    }

    private static Needs hypotheticalNeeds(Needs before, Kind kind) {
        return new Needs(Math.max(0, before.hunger() - (kind == Kind.EAT ? 24 : 0)),
                Math.max(0, before.thirst() - (kind == Kind.DRINK ? 30 : 0)),
                Math.max(0, before.fatigue() - (kind == Kind.REST ? 24 : 0)), before.health());
    }

    /**
     * Declared offline assumptions: diminishing reduction of squared needs, carrying cost,
     * a small useful-material prior, a bounded novelty prior and costs of failed/repeated work.
     * Eating assumes a useful stocked barrel in this synthetic curriculum; real stock/ownership
     * is unknown to the model and must be checked by the world. This limitation is in the manifest.
     */
    public static double syntheticUtility(Observation view, Intent action) {
        Needs before = view.needs(), after = hypotheticalNeeds(before, action.kind());
        double utility = 4 * (square(before.hunger() / 100) - square(after.hunger() / 100))
                + 5 * (square(before.thirst() / 100) - square(after.thirst() / 100))
                + 3 * (square(before.fatigue() / 100) - square(after.fatigue() / 100));
        double[] f = CandidatePolicy.features(view, action);
        double fullness = Math.min(1, view.cargo().values().stream().mapToLong(Integer::longValue).sum() / 64.0);
        utility -= action.kind() == Kind.WAIT ? 0.03 : 0.12;
        utility -= feature(f, "distance") * 0.12;
        switch (action.kind()) {
            case HARVEST -> utility += (0.14 + 0.42 * feature(f, "target.food") + 0.15 * feature(f, "target.log")) * (1 - fullness)
                    - 0.22 * feature(f, "target.leaves") - 0.15 * feature(f, "target.grass");
            case DEPOSIT -> utility += 0.12 + 0.65 * fullness + 0.50 * Math.min(1,
                    view.cargo().getOrDefault("minecraft:sweet_berries", 0) / 12.0);
            case MOVE -> utility += 0.18; // Explicit exploratory prior; no hidden destination is supplied.
            case CRAFT -> utility += 0.28 + 0.12 * feature(f, "resource.food") - 0.18 * feature(f, "recipe.input_cost");
            case PLACE -> utility += 0.16 - 0.25 * fullness; // Material spending is not rewarded without limit.
            case WITHDRAW -> utility -= 0.10 + 0.20 * fullness;
            case CANCEL -> utility -= 0.25;
            default -> { }
        }
        utility -= 7 * feature(f, "memory.exact.cancelled") + 0.3 * feature(f, "memory.exact.attempts")
                + 4 * feature(f, "memory.move.visited");
        utility += 2 * (feature(f, "memory.exact.hunger_gain") + feature(f, "memory.exact.thirst_gain")
                + feature(f, "memory.exact.fatigue_gain") + feature(f, "memory.exact.health_gain"));
        return utility;
    }

    public static Metrics evaluate(CandidatePolicy model, List<Example> examples, long deadline) {
        double squared = 0, regret = 0, ablationRegret = 0;
        int candidates = 0, agreed = 0, waitAgreed = 0, memoryCount = 0;
        int fullMemory = 0, pairs = 0, correctPairs = 0;
        int[] totals = new int[Kind.values().length], correct = new int[Kind.values().length];
        int[] constantCorrect = new int[Kind.values().length];
        var pairedChoices = new HashMap<String, Kind>();
        for (Example example : examples) {
            check(deadline);
            int actual = 0, selected = 0, withoutMemory = 0;
            double selectedScore = Double.NEGATIVE_INFINITY, ablatedScore = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < example.rows().size(); i++) {
                Row row = example.rows().get(i);
                if (row.utility() > example.rows().get(actual).utility()) actual = i;
                double score = model.score(row.features);
                squared += square(score - row.utility()); candidates++;
                if (score > selectedScore) { selected = i; selectedScore = score; }
                double[] ablated = row.features();
                for (int j = 0; j < ablated.length; j++) if (CandidatePolicy.FEATURES.get(j).startsWith("memory.")) ablated[j] = 0;
                double noMemoryScore = model.score(ablated);
                if (noMemoryScore > ablatedScore) { withoutMemory = i; ablatedScore = noMemoryScore; }
            }
            Row best = example.rows().get(actual);
            int kind = best.candidate().kind().ordinal(); totals[kind]++;
            if (selected == actual) { agreed++; correct[kind]++; }
            if (best.candidate().kind() == Kind.WAIT) waitAgreed++;
            regret += best.utility() - example.rows().get(selected).utility();
            ablationRegret += best.utility() - example.rows().get(withoutMemory).utility();
            if (!example.observation().memory().episodes().isEmpty()) memoryCount++;
            if (example.observation().memory().episodes().size() == AgentExperience.MAX_EPISODES) fullMemory++;
            // Stronger than WAIT: the hindsight best fixed kind, choosing its first candidate
            // or WAIT when absent. This is a generous descriptive baseline, not a fitted model.
            for (Kind constant : Kind.values()) {
                int fixed = 0;
                for (int row = 0; row < example.rows().size(); row++) if (example.rows().get(row).candidate().kind() == constant) { fixed = row; break; }
                if (fixed == actual) constantCorrect[constant.ordinal()]++;
            }
            if (example.scenario() >= 16) {
                Kind selectedKind = example.rows().get(selected).candidate().kind();
                if (example.scenario() % 2 == 0) pairedChoices.put(example.seed() + ":" + example.scenario(), selectedKind);
                else {
                    Kind hungryChoice = pairedChoices.get(example.seed() + ":" + (example.scenario() - 1));
                    if (hungryChoice != null && !example.observation().memory().episodes().isEmpty()) {
                        pairs++;
                        Kind remembered = example.observation().memory().episodes().getLast().action().kind();
                        if (hungryChoice == remembered && selectedKind != remembered) correctPairs++;
                    }
                }
            }
        }
        int supported = 0; double recall = 0;
        for (int kind = 0; kind < totals.length; kind++) if (totals[kind] > 0) { supported++; recall += (double) correct[kind] / totals[kind]; }
        int constantBest = 0; for (int count : constantCorrect) constantBest = Math.max(constantBest, count);
        return new Metrics(examples.size(), candidates, supported, squared / Math.max(1, candidates),
                (double) agreed / examples.size(), supported == 0 ? 0 : recall / supported,
                (double) waitAgreed / examples.size(), regret / examples.size(), ablationRegret / examples.size(), memoryCount,
                (double) constantBest / examples.size(), fullMemory, pairs, correctPairs);
    }

    private static void writeDataset(Path path, List<Example> training, List<Example> heldout, long deadline) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            writer.write("source,split,seed,scenario,kind,target_x,target_y,target_z,resource,count,synthetic_utility,");
            writer.write(String.join(",", CandidatePolicy.FEATURES)); writer.newLine();
            for (var split : List.of(Map.entry("train", training), Map.entry("heldout", heldout))) for (Example example : split.getValue()) {
                check(deadline);
                for (Row row : example.rows()) {
                    Position p = row.candidate().target();
                    writer.write("synthetic," + split.getKey() + "," + row.seed() + "," + row.scenario() + "," + row.candidate().kind() + ","
                            + (p == null ? ",," : p.x() + "," + p.y() + "," + p.z()) + "," + row.candidate().resourceId() + "," + row.candidate().count() + "," + row.utility());
                    for (double feature : row.features) writer.write("," + feature);
                    writer.newLine();
                }
            }
        }
    }

    private static String metricsJson(Result result) {
        return "{\n  \"format\": \"genesis-physical-pretraining-metrics-v1\",\n  \"sample_updates\": " + result.sampleUpdates()
                + ",\n  \"training\": " + oneMetrics(result.training()) + ",\n  \"heldout\": " + oneMetrics(result.heldout()) + "\n}\n";
    }
    private static String oneMetrics(Metrics m) {
        return "{\"observations\":" + m.observations() + ",\"candidates\":" + m.candidates() + ",\"supported_best_kinds\":" + m.supportedBestKinds()
                + ",\"mean_squared_error\":" + m.meanSquaredError() + ",\"exact_candidate_agreement\":" + m.agreement()
                + ",\"macro_recall_by_best_kind\":" + m.macroRecall() + ",\"constant_WAIT_agreement\":" + m.constantWaitAgreement()
                + ",\"best_constant_kind_agreement\":" + m.bestConstantKindAgreement()
                + ",\"mean_synthetic_utility_regret\":" + m.meanUtilityRegret() + ",\"memory_ablated_utility_regret\":" + m.withoutMemoryUtilityRegret()
                + ",\"memory_observations\":" + m.memoryObservations() + ",\"full_memory_observations\":" + m.fullMemoryObservations()
                + ",\"satiation_counterfactual_pairs\":" + m.satiationPairs()
                + ",\"satiation_pairs_preferred_correctly\":" + m.satiationPairsPreferredCorrectly() + "}";
    }
    private static String manifest(Config config, Result result) {
        return "{\n  \"format\": \"genesis-physical-pretraining-v1\",\n  \"model_schema\": \"" + CandidatePolicy.MAGIC
                + "\",\n  \"algorithm_semantics\": \"" + CandidatePolicy.SEMANTICS + "\",\n  \"target_runtime_sensor\": \"" + CandidatePolicy.SENSOR_CONTRACT
                + "\",\n  \"model_sha256\": \"" + result.model().sha256() + "\",\n  \"data_source\": \"procedural synthetic observations and hypothetical transitions, not Minecraft traces\","
                + "\n  \"algorithm\": \"deterministic shuffled normalized gradient descent on candidate utility squared error\","
                + "\n  \"objective\": \"squared need relief, carrying/material costs, small useful-material and exploration priors, personal failed/repeated-action cost\","
                + "\n  \"epochs\": " + config.epochs() + ",\n  \"train_seed_start\": " + TRAIN_SEED + ",\n  \"train_seed_count\": " + config.trainSeeds()
                + ",\n  \"heldout_seed_start\": " + HOLDOUT_SEED + ",\n  \"heldout_seed_count\": " + config.holdoutSeeds()
                + ",\n  \"scenarios_per_seed\": " + SCENARIOS_PER_SEED + ",\n  \"timeout_seconds\": " + config.timeoutSeconds()
                + ",\n  \"curriculum_contract\": \"local-synthetic-v2-history1to8-paired-current-deficit\""
                + ",\n  \"maximum_sample_updates\": " + MAX_UPDATES + ",\n  \"feature_count\": " + CandidatePolicy.FEATURES.size()
                + ",\n  \"runtime_fallback\": false,\n  \"known_limitations\": [\"synthetic stocked-barrel assumption; ownership and contents are unobserved\","
                + "\"fixed initial recipe and affordance vocabulary\",\"no online weight updates or unbounded long-horizon planning\","
                + "\"classification/regression evidence does not establish Minecraft survival, self-generated goals or human-like cognition\","
                + "\"memory ablation removes observed history features; its effect must be read from measured metrics\"]\n}\n";
    }
    private static String description(Result result) {
        return "# Physical agent synthetic pretraining\n\nThis artifact is a fitted CPU model for local WorldAgentProtocol observations and own memory."
                + " It does not use the old global-state LinearPolicy weights. Runtime action preferences come from its weights; there is no rule fallback.\n\n"
                + "The training data is explicitly synthetic. Hypothetical need relief and designer-specified exploration/material costs supply the targets."
                + " The initial vocabulary of recipes and block affordances is supplied knowledge. Barrel food/access is assumed by the curriculum and must be verified by the world."
                + " No Minecraft gameplay, survival, reinforcement learning or emergent human goals are established by these metrics.\n\n"
                + "Heldout exact candidate agreement: " + result.heldout().agreement() + "; macro recall over represented best-action kinds: " + result.heldout().macroRecall()
                + "; constant WAIT agreement: " + result.heldout().constantWaitAgreement()
                + "; hindsight best constant-kind agreement: " + result.heldout().bestConstantKindAgreement() + ".\n\n"
                + "Counterfactual pairs hold eight remembered episodes and the visible scene fixed, changing only current satiation. Correct hungry/satiated preference changes: "
                + result.heldout().satiationPairsPreferredCorrectly() + " / " + result.heldout().satiationPairs() + ".\n\n"
                + "Mean synthetic utility regret with memory: " + result.heldout().meanUtilityRegret()
                + "; without memory features: " + result.heldout().withoutMemoryUtilityRegret() + ". Lower is better; a worse ablation is evidence only within this synthetic curriculum.\n\n"
                + "Next validation must use actual physical action completion, limited sensing, empty/foreign barrels, navigation, save/reopen and death cancellation."
                + " These rows are not suitable as proof of those outcomes.\n";
    }

    static Path newOutputDirectory(Path requested) throws IOException {
        Path root = Path.of("").toAbsolutePath().normalize().toRealPath();
        Path runs = root.resolve("runs"), output = requested.toAbsolutePath().normalize();
        if (!output.startsWith(runs) || output.equals(runs)) throw new IllegalArgumentException("Output must be a new directory inside project/runs");
        // Validate each existing ancestor before creating anything, including Windows junctions.
        Path ancestor = output.getParent();
        while (!Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) ancestor = ancestor.getParent();
        if (!ancestor.toRealPath().startsWith(root) || (Files.exists(runs) && !runs.toRealPath().startsWith(root)))
            throw new IllegalArgumentException("Output parent resolves outside project");
        Files.createDirectories(output.getParent());
        if (!output.getParent().toRealPath().startsWith(runs.toRealPath())) throw new IllegalArgumentException("Output parent resolves outside project/runs");
        return Files.createDirectory(output);
    }
    private static Map<String, String> options(String[] args) {
        if (args.length % 2 != 0) throw new IllegalArgumentException("Each option requires a value");
        var result = new HashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) {
            if (!List.of("--out", "--epochs", "--train-seeds", "--holdout-seeds", "--timeout-seconds").contains(args[i])
                    || result.putIfAbsent(args[i], args[i + 1]) != null) throw new IllegalArgumentException("Unknown or repeated training option");
        }
        return result;
    }
    private static int number(Map<String, String> options, String key, int fallback) { return options.containsKey(key) ? Integer.parseInt(options.get(key)) : fallback; }
    private static void writeNew(Path path, String text) throws IOException { Files.writeString(path, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
    private static double feature(double[] values, String name) { return values[CandidatePolicy.FEATURES.indexOf(name)]; }
    private static double square(double number) { return number * number; }
    private static void check(long deadline) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("Physical training interrupted");
        if (System.nanoTime() - deadline >= 0) throw new IllegalStateException("Physical training wall-clock limit exceeded");
    }
}
