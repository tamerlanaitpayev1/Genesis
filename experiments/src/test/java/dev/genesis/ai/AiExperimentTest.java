package dev.genesis.ai;

import dev.genesis.core.WorldState.Task;
import dev.genesis.core.ai.DecisionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class AiExperimentTest {
    @TempDir Path directory;

    @Test
    void learnsAFeatureRatherThanOnlyTheMajorityAndNeverChoosesAMaskedAction() {
        List<LinearPolicy.Sample> samples = examples();
        LinearPolicy policy = LinearPolicy.train(samples, 40, 0.1);
        assertEquals(1, policy.agreement(samples));
        LinearPolicy.Assessment assessment = policy.assess(samples);
        assertEquals(0.5, assessment.restLabelBaselineAgreement());
        assertEquals(1, assessment.macroRecall());
        assertEquals(2, assessment.supportedTeacherClasses()); // Absent schema classes are excluded.
        assertEquals(Task.REST, policy.choose(observation(0.1, Set.of(Task.REST, Task.GATHER_WOOD))));
        assertEquals(Task.GATHER_WOOD, policy.choose(observation(0.9, Set.of(Task.REST, Task.GATHER_WOOD))));
        assertEquals(Task.REST, policy.choose(observation(0.9, Set.of(Task.REST))));
        assertEquals(policy.encode(), LinearPolicy.train(samples, 40, 0.1).encode());
    }

    @Test
    void modelRoundTripIsExactAndRejectsWrongSchemasCorruptionAndUnboundedWeights() throws Exception {
        LinearPolicy policy = LinearPolicy.train(examples(), 4, 0.1);
        Path path = directory.resolve("policy.txt");
        policy.save(path);
        LinearPolicy loaded = LinearPolicy.load(path);
        assertEquals(policy.encode(), loaded.encode());
        assertEquals(policy.sha256(), loaded.sha256());
        assertEquals(64, loaded.sha256().length());
        assertEquals(policy.choose(observation(0.8, Set.of(Task.REST, Task.GATHER_WOOD))),
                loaded.choose(observation(0.8, Set.of(Task.REST, Task.GATHER_WOOD))));
        for (String invalid : List.of("", "GENESIS_LINEAR_POLICY 1\n",
                policy.encode().replace("GENESIS_LINEAR_POLICY 1", "GENESIS_LINEAR_POLICY 2"),
                policy.encode().replace("features=hunger", "features=unknown"),
                policy.encode().replace("actions=GATHER_WOOD", "actions=DEPOSIT"),
                replaceFirstWeight(policy.encode(), "NaN"), replaceFirstWeight(policy.encode(), "Infinity"),
                replaceFirstWeight(policy.encode(), "1.7976931348623157E308"),
                replaceFirstWeight(policy.encode(), "not-a-number"), policy.encode() + "extra\n")) {
            assertThrows(IllegalArgumentException.class, () -> LinearPolicy.decode(invalid));
        }
        Files.writeString(path, "x".repeat(262_145));
        assertThrows(IllegalArgumentException.class, () -> LinearPolicy.load(path));
        assertThrows(IllegalArgumentException.class, () -> LinearPolicy.train(examples(), 0, 0.1));
        assertThrows(IllegalArgumentException.class, () -> LinearPolicy.train(examples(), 4, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new LinearPolicy.Sample(1,
                observation(0.5, Set.of(Task.REST)), Task.GATHER_WOOD));
    }

    @Test
    void optionsPreventDataLeakageAndUnboundedOrAmbiguousRuns() {
        for (String[] args : List.of(new String[]{"--train-seeds", "1,2", "--holdout-seeds", "2,3"},
                new String[]{"--train-seeds", "1,1"}, new String[]{"--train-seeds", "1,"},
                new String[]{"--epochs", "101"}, new String[]{"--eval-ticks", "20001"},
                new String[]{"--max-samples", "50000", "--epochs", "100"},
                new String[]{"--learning-rate", "NaN"}, new String[]{"--learning-rate", "Infinity"},
                new String[]{"--epochs", "1", "--epochs", "2"}, new String[]{"--out="},
                new String[]{"--wat=3"}, new String[]{"--ticks"})) {
            assertThrows(IllegalArgumentException.class, () -> AiExperiment.Options.parse(args), String.join(" ", args));
        }
        AiExperiment.Options options = AiExperiment.Options.parse(new String[]{"--eval-ticks=10000"});
        assertEquals(10000, options.evaluationTicks());
        assertTrue(Collections.disjoint(options.trainSeeds(), options.holdoutSeeds()));
    }

    @Test
    void completeRunsAreReproducibleBoundedDisjointAndVerifyRealPersistence() throws Exception {
        Path first = directory.resolve("first");
        Path second = directory.resolve("second");
        for (Path path : List.of(first, second)) {
            ByteArrayOutputStream error = new ByteArrayOutputStream();
            int code = AiExperiment.run(new String[]{"--ticks", "300", "--eval-ticks", "400", "--epochs", "3",
                            "--max-samples", "200", "--train-seeds", "1,2", "--holdout-seeds", "101", "--out", path.toString()},
                    new PrintStream(new ByteArrayOutputStream()), new PrintStream(error, true, StandardCharsets.UTF_8));
            assertEquals(0, code, error.toString(StandardCharsets.UTF_8));
        }
        for (String name : List.of("model.txt", "manifest.properties", "train.csv", "holdout.csv", "agreement.csv", "metrics.csv")) {
            assertArrayEquals(Files.readAllBytes(first.resolve(name)), Files.readAllBytes(second.resolve(name)), name);
        }
        List<String> train = Files.readAllLines(first.resolve("train.csv"));
        List<String> holdout = Files.readAllLines(first.resolve("holdout.csv"));
        assertTrue(train.size() <= 201);
        assertTrue(holdout.size() <= 201);
        Set<String> trainSeeds = train.stream().skip(1).map(row -> row.split(",")[0]).collect(Collectors.toSet());
        Set<String> holdoutSeeds = holdout.stream().skip(1).map(row -> row.split(",")[0]).collect(Collectors.toSet());
        assertEquals(Set.of("1", "2"), trainSeeds);
        assertEquals(Set.of("101"), holdoutSeeds);
        for (String seed : trainSeeds) assertTrue(train.stream().skip(1).filter(row -> row.startsWith(seed + ",")).count() <= 100);
        String manifest = Files.readString(first.resolve("manifest.properties"));
        assertTrue(manifest.startsWith("status=complete\n"));
        assertTrue(manifest.contains("policy_scope=discretionary-headless-task-selection-only"));
        assertTrue(manifest.contains("model_sha256=" + LinearPolicy.load(first.resolve("model.txt")).sha256()));
        for (String split : List.of("train", "holdout")) {
            for (String metric : List.of("teacher_agreement", "rest_baseline_agreement", "macro_recall")) {
                String prefix = split + "_" + metric + "=";
                double value = Double.parseDouble(manifest.lines().filter(line -> line.startsWith(prefix))
                        .findFirst().orElseThrow().substring(prefix.length()));
                assertTrue(Double.isFinite(value) && value >= 0 && value <= 1, prefix);
            }
        }
        List<String> metrics = Files.readAllLines(first.resolve("metrics.csv"));
        assertEquals(3, metrics.size());
        assertTrue(metrics.getFirst().contains("first_farm_tick,full_housing_tick"));
        for (String row : metrics.subList(1, metrics.size())) assertTrue(row.contains(",true,true,"));
        assertTrue(Files.size(first.resolve("rules-101-checkpoint.json")) > 0);
        assertTrue(Files.size(first.resolve("learned-101-checkpoint.json")) > 0);
    }

    private static List<LinearPolicy.Sample> examples() {
        List<LinearPolicy.Sample> samples = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            samples.add(new LinearPolicy.Sample(1, observation(0.1, Set.of(Task.REST, Task.GATHER_WOOD)), Task.REST));
            samples.add(new LinearPolicy.Sample(1, observation(0.9, Set.of(Task.REST, Task.GATHER_WOOD)), Task.GATHER_WOOD));
        }
        return List.copyOf(samples);
    }

    private static DecisionPolicy.Observation observation(double first, Set<Task> mask) {
        List<Double> features = new ArrayList<>(Collections.nCopies(DecisionPolicy.FEATURES.size(), 0.0));
        features.set(0, first);
        return new DecisionPolicy.Observation(1, "resident-1", features, mask);
    }

    private static String replaceFirstWeight(String model, String value) {
        List<String> lines = new ArrayList<>(model.lines().toList());
        String row = lines.get(4);
        lines.set(4, value + row.substring(row.indexOf(',')));
        return String.join("\n", lines) + "\n";
    }
}
