package dev.genesis.ai;

import dev.genesis.core.WorldState.Task;
import dev.genesis.core.ai.DecisionPolicy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Random;

/** Small, stateless CPU policy. No reflection, Java serialization, native code or dependencies. */
public final class LinearPolicy implements DecisionPolicy {
    public static final int MODEL_VERSION = 1;
    private static final int MAX_MODEL_BYTES = 262_144;
    private final double[][] weights;

    public record Sample(long seed, Observation observation, Task teacher) {
        public Sample {
            Objects.requireNonNull(observation, "observation");
            Objects.requireNonNull(teacher, "teacher");
            validateObservation(observation);
            if (!ACTIONS.contains(teacher) || !observation.validActions().contains(teacher)) {
                throw new IllegalArgumentException("Teacher must be a valid schema action");
            }
        }
    }

    private LinearPolicy(double[][] weights) {
        if (weights.length != ACTIONS.size()) throw new IllegalArgumentException("Wrong action dimension");
        this.weights = new double[weights.length][];
        for (int i = 0; i < weights.length; i++) {
            if (weights[i].length != FEATURES.size() + 1) throw new IllegalArgumentException("Wrong feature dimension");
            this.weights[i] = weights[i].clone();
            for (double weight : this.weights[i]) {
                if (!Double.isFinite(weight) || Math.abs(weight) > 1_000_000) {
                    throw new IllegalArgumentException("Model weight must be finite with magnitude <= 1000000");
                }
            }
        }
    }

    public static LinearPolicy train(List<Sample> samples, int epochs, double learningRate) {
        Objects.requireNonNull(samples, "samples");
        if (samples.isEmpty() || samples.size() > 50_000 || epochs < 1 || epochs > 100
                || (long) samples.size() * epochs > 1_000_000
                || !Double.isFinite(learningRate) || learningRate <= 0 || learningRate > 1) {
            throw new IllegalArgumentException("Training exceeds bounded sample/epoch/rate limits");
        }
        double[][] weights = new double[ACTIONS.size()][FEATURES.size() + 1];
        int[] counts = new int[ACTIONS.size()];
        for (Sample sample : samples) counts[ACTIONS.indexOf(sample.teacher())]++;
        int[] order = new int[samples.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Random random = new Random(42); // Deliberately independent of world and holdout seeds.
        double[] probabilities = new double[ACTIONS.size()];
        for (int epoch = 0; epoch < epochs; epoch++) {
            for (int i = order.length - 1; i > 0; i--) {
                int other = random.nextInt(i + 1);
                int temporary = order[i]; order[i] = order[other]; order[other] = temporary;
            }
            double rate = learningRate / (1 + epoch * 0.05);
            for (int index : order) {
                Sample sample = samples.get(index);
                Observation observation = sample.observation();
                double maximum = Double.NEGATIVE_INFINITY;
                for (int a = 0; a < ACTIONS.size(); a++) {
                    probabilities[a] = observation.validActions().contains(ACTIONS.get(a))
                            ? score(weights[a], observation.features()) : Double.NEGATIVE_INFINITY;
                    maximum = Math.max(maximum, probabilities[a]);
                }
                double total = 0;
                for (int a = 0; a < ACTIONS.size(); a++) {
                    probabilities[a] = Math.exp(probabilities[a] - maximum);
                    total += probabilities[a];
                }
                int target = ACTIONS.indexOf(sample.teacher());
                // Temper the numerous REST examples; weights use training labels only.
                double classWeight = Math.min(4, Math.sqrt((double) samples.size() / (ACTIONS.size() * counts[target])));
                for (int a = 0; a < ACTIONS.size(); a++) {
                    double gradient = ((a == target ? 1 : 0) - probabilities[a] / total) * rate * classWeight;
                    weights[a][0] += gradient;
                    for (int f = 0; f < FEATURES.size(); f++) weights[a][f + 1] += gradient * observation.features().get(f);
                }
            }
        }
        return new LinearPolicy(weights);
    }

    @Override
    public Task choose(Observation observation) {
        validateObservation(observation);
        Task selected = null;
        double best = Double.NEGATIVE_INFINITY;
        for (int a = 0; a < ACTIONS.size(); a++) {
            Task action = ACTIONS.get(a);
            if (!observation.validActions().contains(action)) continue;
            double value = score(weights[a], observation.features());
            if (selected == null || value > best) {
                selected = action;
                best = value;
            }
        }
        if (selected == null) throw new IllegalArgumentException("No valid policy action");
        return selected;
    }

    /** Classification diagnostics on teacher states; none measures closed-loop survival. */
    public record Assessment(double agreement, double restLabelBaselineAgreement,
                             double macroRecall, int supportedTeacherClasses) { }

    public double agreement(List<Sample> samples) { return assess(samples).agreement(); }

    public Assessment assess(List<Sample> samples) {
        if (samples.isEmpty()) throw new IllegalArgumentException("Agreement requires samples");
        long[] support = new long[ACTIONS.size()];
        long[] correct = new long[ACTIONS.size()];
        long matching = 0;
        for (Sample sample : samples) {
            int target = ACTIONS.indexOf(sample.teacher());
            support[target]++;
            if (choose(sample.observation()) == sample.teacher()) { correct[target]++; matching++; }
        }
        int supported = 0;
        double recallSum = 0;
        for (int action = 0; action < support.length; action++) {
            if (support[action] > 0) {
                supported++;
                recallSum += (double) correct[action] / support[action];
            }
        }
        return new Assessment((double) matching / samples.size(),
                (double) support[ACTIONS.indexOf(Task.REST)] / samples.size(), recallSum / supported, supported);
    }

    private static void validateObservation(Observation observation) {
        Objects.requireNonNull(observation, "observation");
        if (observation.features().size() != FEATURES.size()) throw new IllegalArgumentException("Wrong observation schema");
        for (Double value : observation.features()) {
            if (value == null || !Double.isFinite(value) || value < 0 || value > 1) {
                throw new IllegalArgumentException("Observation features must be finite in [0,1]");
            }
        }
        if (observation.validActions().isEmpty() || !ACTIONS.containsAll(observation.validActions())) {
            throw new IllegalArgumentException("Invalid action mask");
        }
    }

    private static double score(double[] weights, List<Double> features) {
        double sum = weights[0];
        for (int i = 0; i < features.size(); i++) sum += weights[i + 1] * features.get(i);
        return sum;
    }

    /** Fixed order and hexadecimal doubles make model bytes reproducible and lossless. */
    public String encode() {
        StringBuilder result = new StringBuilder("GENESIS_LINEAR_POLICY " + MODEL_VERSION + "\n");
        result.append("observation_schema=").append(SCHEMA_VERSION).append('\n');
        result.append("features=").append(String.join(",", FEATURES)).append('\n');
        result.append("actions=").append(String.join(",", ACTIONS.stream().map(Enum::name).toList())).append('\n');
        for (double[] row : weights) {
            result.append(String.join(",", Arrays.stream(row).mapToObj(Double::toHexString).toList())).append('\n');
        }
        return result.toString();
    }

    public void save(Path path) throws IOException {
        Files.writeString(path, encode(), StandardCharsets.UTF_8);
    }

    public static LinearPolicy load(Path path) throws IOException {
        if (Files.size(path) > MAX_MODEL_BYTES) throw new IllegalArgumentException("Model exceeds byte limit");
        byte[] data;
        try (var input = Files.newInputStream(path)) { data = input.readNBytes(MAX_MODEL_BYTES + 1); }
        if (data.length > MAX_MODEL_BYTES) throw new IllegalArgumentException("Model exceeds byte limit");
        return decode(new String(data, StandardCharsets.UTF_8));
    }

    public static LinearPolicy decode(String text) {
        if (text == null || text.length() > MAX_MODEL_BYTES) throw new IllegalArgumentException("Invalid model length");
        List<String> lines = text.lines().toList();
        List<String> expected = List.of("GENESIS_LINEAR_POLICY " + MODEL_VERSION,
                "observation_schema=" + SCHEMA_VERSION, "features=" + String.join(",", FEATURES),
                "actions=" + String.join(",", ACTIONS.stream().map(Enum::name).toList()));
        if (lines.size() != 4 + ACTIONS.size() || !lines.subList(0, 4).equals(expected)) {
            throw new IllegalArgumentException("Model version or feature/action schema mismatch");
        }
        double[][] weights = new double[ACTIONS.size()][FEATURES.size() + 1];
        try {
            for (int a = 0; a < ACTIONS.size(); a++) {
                String[] row = lines.get(4 + a).split(",", -1);
                if (row.length != FEATURES.size() + 1) throw new IllegalArgumentException("Wrong model row length");
                for (int f = 0; f < row.length; f++) weights[a][f] = Double.parseDouble(row[f]);
            }
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Invalid model number", exception);
        }
        return new LinearPolicy(weights);
    }

    public String sha256() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encode().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
