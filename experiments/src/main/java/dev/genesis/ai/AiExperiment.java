package dev.genesis.ai;

import dev.genesis.core.Simulation;
import dev.genesis.core.WorldState;
import dev.genesis.core.WorldState.BuildingType;
import dev.genesis.core.WorldState.Task;
import dev.genesis.core.ai.DecisionPolicy;
import dev.genesis.persistence.StateStore;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** A reproducible imitation experiment, not a replacement for the physical colony controller. */
public final class AiExperiment {
    private static final int POPULATION = 10;
    private static final String HELP = """
            Genesis CPU imitation experiment: one small policy shared by ten residents.
            Usage: aiExperiment [--ticks INT] [--eval-ticks INT] [--epochs INT]
                                [--learning-rate DOUBLE] [--max-samples INT]
                                [--train-seeds CSV] [--holdout-seeds CSV] [--out DIRECTORY]
            Defaults: ticks=1200, eval-ticks=1200, epochs=30, learning-rate=0.03,
                      max-samples=12000 per split, train-seeds=1,2,3,4,5,6,7,8,
                      holdout-seeds=101,102,103,104, out=runs/ai/local-imitation.
            Training ticks: 1..10000; evaluation ticks: 1..20000, at most 80000 across seeds.
            Samples: 100..50000; epochs: 1..100; samples*epochs <= 1000000.
            Seeds must be unique and train/holdout sets must be disjoint.
            The rules still handle urgent needs, carrying and task execution.
            No GPU, cloud account, network service, download or game world is used.
            """;

    private AiExperiment() { }

    public static void main(String[] args) {
        int exitCode = run(args, System.out, System.err);
        if (exitCode != 0) System.exit(exitCode);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length == 1 && args[0].equals("--help")) { out.print(HELP); return 0; }
            Options options = Options.parse(args);
            Path directory = options.output().toAbsolutePath().normalize();
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("manifest.properties"), "status=running\n", StandardCharsets.UTF_8);
            out.println("Collecting bounded teacher data on disjoint training and holdout seeds...");
            Dataset training = collect(options.trainSeeds(), options.ticks(), options.maxSamples());
            Dataset holdout = collect(options.holdoutSeeds(), options.ticks(), options.maxSamples());
            writeSamples(directory.resolve("train.csv"), training.samples());
            writeSamples(directory.resolve("holdout.csv"), holdout.samples());
            out.printf(Locale.ROOT, "Training from %d samples; holdout=%d; epochs=%d (one CPU thread).%n",
                    training.samples().size(), holdout.samples().size(), options.epochs());
            LinearPolicy policy = LinearPolicy.train(training.samples(), options.epochs(), options.learningRate());
            Path modelPath = directory.resolve("model.txt");
            policy.save(modelPath);
            LinearPolicy loadedPolicy = LinearPolicy.load(modelPath);
            if (!policy.sha256().equals(loadedPolicy.sha256())) throw new IllegalArgumentException("Model roundtrip mismatch");
            LinearPolicy.Assessment trainingAssessment = policy.assess(training.samples());
            LinearPolicy.Assessment holdoutAssessment = loadedPolicy.assess(holdout.samples());
            writeAgreement(directory.resolve("agreement.csv"), training, holdout, loadedPolicy);
            try (BufferedWriter writer = Files.newBufferedWriter(directory.resolve("metrics.csv"), StandardCharsets.UTF_8)) {
                writer.write("seed,policy,ticks,population,alive,mean_health_all,mean_health_alive,"
                        + "mean_hunger_all,mean_thirst_all,mean_fatigue_all,max_hunger_alive,max_thirst_alive,max_fatigue_alive,"
                        + "shelter_capacity,farms,first_farm_tick,full_housing_tick,"
                        + "stock_wood,stock_food,stock_water,food_produced,food_consumed,water_consumed,"
                        + "discretionary_decisions,policy_fallbacks,teacher_matches,conservation_verified,resume_equivalent");
                for (Task task : DecisionPolicy.ACTIONS) writer.write(",teacher_" + task + ",selected_" + task);
                writer.newLine();
                for (long seed : options.holdoutSeeds()) {
                    for (String name : List.of("rules", "learned")) {
                        DecisionPolicy controller = name.equals("rules") ? null : loadedPolicy;
                        Evaluation evaluation = evaluate(seed, options.evaluationTicks(), controller,
                                directory.resolve(name + "-" + seed + "-checkpoint.json"));
                        writeEvaluation(writer, seed, name, evaluation);
                        WorldState state = evaluation.state();
                        out.printf(Locale.ROOT, "%s seed=%d alive=%d/%d health=%.2f shelter=%d farms=%d "
                                        + "fallbacks=%d conservation=PASS resume=PASS%n", name, seed, alive(state), POPULATION,
                                meanHealth(state, false), state.settlement().housingCapacity(), farms(state), evaluation.trace().fallbacks);
                    }
                }
            }
            String manifest = manifest(options, training, holdout, loadedPolicy, trainingAssessment, holdoutAssessment);
            Files.writeString(directory.resolve("manifest.properties"), manifest, StandardCharsets.UTF_8);
            out.printf(Locale.ROOT, "Teacher agreement: train=%.4f holdout=%.4f. This is not a survival or improvement score.%n",
                    trainingAssessment.agreement(), holdoutAssessment.agreement());
            out.printf(Locale.ROOT, "Holdout label-only REST baseline=%.4f; macro recall=%.4f across %d supported teacher actions.%n",
                    holdoutAssessment.restLabelBaselineAgreement(), holdoutAssessment.macroRecall(), holdoutAssessment.supportedTeacherClasses());
            out.println("Model SHA-256: " + loadedPolicy.sha256());
            out.println("Artifacts: " + directory);
            out.println("Evaluation retains the core safety rules; no Minecraft controller was changed.");
            return 0;
        } catch (IllegalArgumentException | IOException exception) {
            err.println("Genesis AI: " + exception.getMessage());
            err.println("Use --help for bounded experiment options.");
            return 2;
        }
    }

    private static Dataset collect(List<Long> seeds, int ticks, int maximumSamples) {
        List<LinearPolicy.Sample> result = new ArrayList<>();
        List<SeedCount> counts = new ArrayList<>();
        for (int i = 0; i < seeds.size(); i++) {
            long seed = seeds.get(i);
            int capacity = maximumSamples / seeds.size() + (i < maximumSamples % seeds.size() ? 1 : 0);
            Reservoir reservoir = new Reservoir(seed, capacity);
            Simulation simulation = Simulation.create(seed, POPULATION, null, reservoir);
            simulation.advance(ticks);
            // Restore exercises the complete resource ledger and snapshot validation.
            Simulation.restore(simulation.state());
            result.addAll(reservoir.samples);
            counts.add(new SeedCount(seed, reservoir.seen, reservoir.samples.size()));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Teacher produced no discretionary decisions");
        return new Dataset(List.copyOf(result), List.copyOf(counts));
    }

    private static Evaluation evaluate(long seed, int ticks, DecisionPolicy policy, Path checkpoint) throws IOException {
        Trace trace = new Trace();
        Simulation continuous = Simulation.create(seed, POPULATION, policy, trace);
        continuous.advance(ticks);
        WorldState expected = continuous.state();
        Simulation.restore(expected, policy, null); // Includes conservation checks, not just a reported flag.
        int split = ticks / 2;
        Simulation resumed = Simulation.create(seed, POPULATION, policy, null);
        resumed.advance(split);
        StateStore.save(checkpoint, resumed.state());
        resumed = Simulation.restore(StateStore.load(checkpoint), policy, null);
        resumed.advance(ticks - split);
        if (!expected.equals(resumed.state())) throw new IllegalArgumentException("Save/resume divergence for seed " + seed);
        return new Evaluation(expected, trace);
    }

    private static void writeSamples(Path path, List<LinearPolicy.Sample> samples) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            writer.write("seed,tick,resident,teacher,valid_actions," + String.join(",", DecisionPolicy.FEATURES));
            writer.newLine();
            for (LinearPolicy.Sample sample : samples) {
                var observation = sample.observation();
                String mask = String.join("|", DecisionPolicy.ACTIONS.stream().filter(observation.validActions()::contains)
                        .map(Enum::name).toList());
                writer.write(sample.seed() + "," + observation.tick() + "," + csv(observation.residentId()) + ","
                        + sample.teacher() + "," + mask);
                for (double feature : observation.features()) writer.write("," + Double.toString(feature));
                writer.newLine();
            }
        }
    }

    private static void writeAgreement(Path path, Dataset train, Dataset holdout, LinearPolicy policy) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            writer.write("split,teacher,predicted,count"); writer.newLine();
            for (String split : List.of("train", "holdout")) {
                List<LinearPolicy.Sample> samples = split.equals("train") ? train.samples() : holdout.samples();
                long[][] confusion = new long[DecisionPolicy.ACTIONS.size()][DecisionPolicy.ACTIONS.size()];
                for (LinearPolicy.Sample sample : samples) {
                    confusion[DecisionPolicy.ACTIONS.indexOf(sample.teacher())]
                            [DecisionPolicy.ACTIONS.indexOf(policy.choose(sample.observation()))]++;
                }
                for (int t = 0; t < confusion.length; t++) for (int p = 0; p < confusion.length; p++) {
                    writer.write(split + "," + DecisionPolicy.ACTIONS.get(t) + "," + DecisionPolicy.ACTIONS.get(p) + "," + confusion[t][p]);
                    writer.newLine();
                }
            }
        }
    }

    private static void writeEvaluation(BufferedWriter writer, long seed, String policy, Evaluation evaluation) throws IOException {
        WorldState state = evaluation.state();
        var stock = state.settlement().stock();
        var ledger = state.ledger();
        Trace trace = evaluation.trace();
        writer.write(String.format(Locale.ROOT, "%d,%s,%d,%d,%d,%.8f,%.8f,%.8f,%.8f,%.8f,%.8f,%.8f,%.8f,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,true,true",
                seed, policy, state.tick(), state.agents().size(), alive(state), meanHealth(state, false), meanHealth(state, true),
                meanNeed(state, WorldState.AgentState::hunger), meanNeed(state, WorldState.AgentState::thirst), meanNeed(state, WorldState.AgentState::fatigue),
                maximumAliveNeed(state, WorldState.AgentState::hunger), maximumAliveNeed(state, WorldState.AgentState::thirst), maximumAliveNeed(state, WorldState.AgentState::fatigue),
                state.settlement().housingCapacity(), farms(state), firstFarmTick(state), fullHousingTick(state), stock.wood(), stock.food(), stock.water(),
                ledger.foodProduced(), ledger.foodConsumed(), ledger.waterConsumed(), trace.decisions, trace.fallbacks, trace.matches));
        for (int i = 0; i < DecisionPolicy.ACTIONS.size(); i++) writer.write("," + trace.teacher[i] + "," + trace.selected[i]);
        writer.newLine();
    }

    private static String manifest(Options options, Dataset training, Dataset holdout, LinearPolicy model,
                                   LinearPolicy.Assessment trainingAssessment, LinearPolicy.Assessment holdoutAssessment) {
        StringBuilder text = new StringBuilder("status=complete\nexperiment=cpu-linear-imitation\nexperiment_version=1\n");
        text.append("population=").append(POPULATION).append("\ntraining_ticks=").append(options.ticks())
                .append("\nevaluation_ticks=").append(options.evaluationTicks()).append("\nepochs=").append(options.epochs())
                .append("\nlearning_rate=").append(options.learningRate()).append("\nmax_samples_per_split=").append(options.maxSamples())
                .append("\noptimizer_shuffle_seed=42\noptimizer=masked-softmax-sgd\nclass_weight=inverse-sqrt-frequency-capped-4\n")
                .append("model_sha256=").append(model.sha256()).append("\nmodel_version=").append(LinearPolicy.MODEL_VERSION)
                .append("\nobservation_schema=").append(DecisionPolicy.SCHEMA_VERSION)
                .append("\nfeatures=").append(String.join(",", DecisionPolicy.FEATURES))
                .append("\nactions=").append(String.join(",", DecisionPolicy.ACTIONS.stream().map(Enum::name).toList()))
                .append("\nsafety_layer=core-emergency-needs-carrying-and-task-execution\n")
                .append("policy_scope=discretionary-headless-task-selection-only\n")
                .append("decision_counters=discretionary-only-emergency-and-carrying-interventions-not-counted\n")
                .append("needs_guard_interventions=not_counted\n")
                .append("milestone_not_reached=-1\n")
                .append("rest_baseline_scope=label-only-not-rollout\n");
        for (String split : List.of("train", "holdout")) {
            Dataset dataset = split.equals("train") ? training : holdout;
            LinearPolicy.Assessment assessment = split.equals("train") ? trainingAssessment : holdoutAssessment;
            text.append(split).append("_teacher_agreement=").append(assessment.agreement()).append('\n');
            text.append(split).append("_rest_baseline_agreement=").append(assessment.restLabelBaselineAgreement()).append('\n');
            text.append(split).append("_macro_recall=").append(assessment.macroRecall()).append('\n');
            text.append(split).append("_supported_teacher_classes=").append(assessment.supportedTeacherClasses()).append('\n');
            text.append(split).append("_seeds=").append(String.join(",", dataset.counts().stream().map(count -> Long.toString(count.seed())).toList())).append('\n');
            text.append(split).append("_samples=").append(dataset.samples().size()).append('\n');
            for (SeedCount count : dataset.counts()) {
                text.append(split).append("_seed_").append(count.seed()).append("_seen=").append(count.seen()).append('\n');
                text.append(split).append("_seed_").append(count.seed()).append("_kept=").append(count.kept()).append('\n');
            }
            for (Task action : DecisionPolicy.ACTIONS) {
                long count = dataset.samples().stream().filter(sample -> sample.teacher() == action).count();
                text.append(split).append("_teacher_").append(action).append('=').append(count).append('\n');
            }
        }
        return text.toString();
    }

    private static long alive(WorldState state) { return state.agents().stream().filter(agent -> agent.health() > 0).count(); }
    private static long farms(WorldState state) { return state.settlement().buildings().stream().filter(b -> b.type() == BuildingType.FARM).count(); }
    private static long firstFarmTick(WorldState state) {
        return state.settlement().buildings().stream().filter(b -> b.type() == BuildingType.FARM)
                .mapToLong(WorldState.BuildingState::completedAtTick).min().orElse(-1);
    }
    private static long fullHousingTick(WorldState state) {
        int capacity = 0;
        for (var building : state.settlement().buildings().stream()
                .sorted(java.util.Comparator.comparingLong(WorldState.BuildingState::completedAtTick)).toList()) {
            capacity += building.type().capacity();
            if (capacity >= state.agents().size()) return building.completedAtTick();
        }
        return -1;
    }
    private static double meanHealth(WorldState state, boolean onlyAlive) {
        return state.agents().stream().filter(agent -> !onlyAlive || agent.health() > 0).mapToDouble(WorldState.AgentState::health).average().orElse(0);
    }
    private static double meanNeed(WorldState state, java.util.function.ToDoubleFunction<WorldState.AgentState> need) {
        return state.agents().stream().mapToDouble(need).average().orElse(0);
    }
    private static double maximumAliveNeed(WorldState state, java.util.function.ToDoubleFunction<WorldState.AgentState> need) {
        return state.agents().stream().filter(agent -> agent.health() > 0).mapToDouble(need).max().orElse(0);
    }
    private static String csv(String value) { return '"' + value.replace("\"", "\"\"") + '"'; }

    private record Dataset(List<LinearPolicy.Sample> samples, List<SeedCount> counts) { }
    private record SeedCount(long seed, long seen, int kept) { }
    private record Evaluation(WorldState state, Trace trace) { }

    private static final class Reservoir implements DecisionPolicy.Observer {
        final long seed;
        final int capacity;
        final Random random;
        final List<LinearPolicy.Sample> samples = new ArrayList<>();
        long seen;
        Reservoir(long seed, int capacity) { this.seed = seed; this.capacity = capacity; random = new Random(seed ^ 0x71ab9c3dL); }
        @Override public void observe(DecisionPolicy.Decision decision) {
            seen++;
            if (samples.size() < capacity) samples.add(new LinearPolicy.Sample(seed, decision.observation(), decision.teacher()));
            else {
                long index = random.nextLong(seen);
                if (index < capacity) samples.set((int) index, new LinearPolicy.Sample(seed, decision.observation(), decision.teacher()));
            }
        }
    }

    private static final class Trace implements DecisionPolicy.Observer {
        long decisions, fallbacks, matches;
        final long[] teacher = new long[DecisionPolicy.ACTIONS.size()];
        final long[] selected = new long[DecisionPolicy.ACTIONS.size()];
        @Override public void observe(DecisionPolicy.Decision decision) {
            decisions++;
            if (decision.fallback()) fallbacks++;
            if (decision.teacher() == decision.selected()) matches++;
            teacher[DecisionPolicy.ACTIONS.indexOf(decision.teacher())]++;
            selected[DecisionPolicy.ACTIONS.indexOf(decision.selected())]++;
        }
    }

    record Options(int ticks, int evaluationTicks, int epochs, double learningRate, int maxSamples,
                   List<Long> trainSeeds, List<Long> holdoutSeeds, Path output) {
        static Options parse(String[] args) {
            Set<String> allowed = Set.of("--ticks", "--eval-ticks", "--epochs", "--learning-rate", "--max-samples", "--train-seeds", "--holdout-seeds", "--out");
            Map<String, String> values = new HashMap<>();
            for (int i = 0; i < args.length; i++) {
                String option = args[i];
                String value;
                int equals = option.indexOf('=');
                if (equals >= 0) { value = option.substring(equals + 1); option = option.substring(0, equals); }
                else {
                    if (!allowed.contains(option) || i + 1 >= args.length || args[i + 1].startsWith("--")) {
                        throw new IllegalArgumentException("Unknown option or missing value: " + option);
                    }
                    value = args[++i];
                }
                if (!allowed.contains(option) || value.isBlank() || values.putIfAbsent(option, value) != null) {
                    throw new IllegalArgumentException("Unknown, duplicate or empty option: " + option);
                }
            }
            try {
                int ticks = Integer.parseInt(values.getOrDefault("--ticks", "1200"));
                int evaluationTicks = Integer.parseInt(values.getOrDefault("--eval-ticks", "1200"));
                int epochs = Integer.parseInt(values.getOrDefault("--epochs", "30"));
                int maximum = Integer.parseInt(values.getOrDefault("--max-samples", "12000"));
                double rate = Double.parseDouble(values.getOrDefault("--learning-rate", "0.03"));
                List<Long> train = seeds(values.getOrDefault("--train-seeds", "1,2,3,4,5,6,7,8"), 32);
                List<Long> holdout = seeds(values.getOrDefault("--holdout-seeds", "101,102,103,104"), 16);
                if (train.stream().anyMatch(holdout::contains)) throw new IllegalArgumentException("Training and holdout seeds overlap");
                if (ticks < 1 || ticks > 10_000 || evaluationTicks < 1 || evaluationTicks > 20_000
                        || (long) evaluationTicks * holdout.size() > 80_000 || epochs < 1 || epochs > 100
                        || maximum < 100 || maximum > 50_000 || (long) maximum * epochs > 1_000_000
                        || !Double.isFinite(rate) || rate <= 0 || rate > 1) {
                    throw new IllegalArgumentException("Options exceed bounded sample/tick/epoch/rate limits");
                }
                return new Options(ticks, evaluationTicks, epochs, rate, maximum, train, holdout,
                        Path.of(values.getOrDefault("--out", "runs/ai/local-imitation")));
            } catch (NumberFormatException exception) { throw new IllegalArgumentException("Invalid numeric option", exception); }
        }
        private static List<Long> seeds(String text, int maximum) {
            if (text.length() > 1024) throw new IllegalArgumentException("Seed list too long");
            String[] entries = text.split(",", -1);
            if (entries.length < 1 || entries.length > maximum) throw new IllegalArgumentException("Too many seeds");
            List<Long> seeds = Arrays.stream(entries).map(String::trim).map(Long::parseLong).toList();
            if (new HashSet<>(seeds).size() != seeds.size()) throw new IllegalArgumentException("Duplicate seeds");
            return seeds;
        }
    }
}
