package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.CandidatePolicyV3;
import dev.genesis.core.agent.CandidatePolicyV4;

import java.util.Arrays;
import java.util.List;

/** Isolated update-mask ablation on reused cohorts; fixed prior prefix and unchanged full320 normalization. */
final class ResidualSuffixAblationV4 {
    static final int STATE_FEATURES = 16, TRAINABLE_START = 256, TRAINABLE_END = 320;
    static final double EPSILON = .20, GAMMA = .97, ACTOR_RATE = .03, VALUE_RATE = .08;
    static final double MAX_RESIDUAL_L1 = 2.0, MAX_VALUE_L1 = 32, ERROR_CLIP = 1;
    static final String METHOD = "p2-suffix64-fixed-prefix256-centred-expected-sarsa-full320norm-reused-cohorts-v1";
    private final double[] prior, residual = new double[320], value = new double[STATE_FEATURES];
    private long updates;

    ResidualSuffixAblationV4(CandidatePolicyV2 base) {
        prior = Arrays.copyOf(base.weights(), 320);
    }
    ResidualSuffixAblationV4(CandidatePolicyV3 base) {
        prior = Arrays.copyOf(base.weights(), 320);
    }
    CandidatePolicyV4 model() {
        double[] combined = prior.clone();
        for (int i = TRAINABLE_START; i < combined.length; i++) combined[i] += residual[i];
        return CandidatePolicyV4.fromWeights(combined);
    }
    double[] residual() { return residual.clone(); }
    double[] valueWeights() { return value.clone(); }
    long updates() { return updates; }
    double value(double[] state) { bounded(state, STATE_FEATURES); return dot(value, state); }

    record Update(double stateValue, double centredAdvantage, double nextValue, double target,
                  double rawError, double appliedError, double residualL1, double valueL1, long updates) { }

    Update update(double[] state, double[] chosenFeatures, double[] expectedFeatures,
                  double reward, double[] nextState, boolean terminal) {
        bounded(state, STATE_FEATURES); bounded(chosenFeatures, 320); bounded(expectedFeatures, 320);
        if (!Double.isFinite(reward) || Math.abs(reward) > 8) throw new IllegalArgumentException("Invalid own transition reward");
        if (!terminal) bounded(nextState, STATE_FEATURES);
        double[] centred = new double[320];
        for (int i = 0; i < centred.length; i++) centred[i] = chosenFeatures[i] - expectedFeatures[i];
        double before = dot(value, state), advantage = dot(residual, centred);
        double future = terminal ? 0 : dot(value, nextState);
        double target = clip(reward + GAMMA * future, 8), raw = target - before - advantage, error = clip(raw, ERROR_CLIP);
        // The frozen prior scores are a policy prior only. They never enter the return target.
        adjust(value, state, VALUE_RATE * error); project(value, MAX_VALUE_L1);
        adjustSuffix(residual, centred, ACTOR_RATE * error); projectSuffix(residual, MAX_RESIDUAL_L1);
        return new Update(before, advantage, future, target, raw, error, l1(residual), l1(value), ++updates);
    }

    /** Mean under the exact20%uniform/80%first-on-tie-greedy collection distribution. */
    static double[] expectedFeatures(List<double[]> choices, int greedy) {
        if (choices == null || choices.isEmpty() || choices.size() > 128 || greedy < 0 || greedy >= choices.size())
            throw new IllegalArgumentException("Invalid bounded policy distribution");
        double[] result = new double[320];
        for (int action = 0; action < choices.size(); action++) {
            double[] features = choices.get(action); bounded(features, 320);
            double probability = probability(choices.size(), greedy, action);
            for (int feature = 0; feature < result.length; feature++) result[feature] += probability * features[feature];
        }
        for (int i = 0; i < result.length; i++) result[i] = clip(result[i], 1); // Only possible round-off beyond the convex bound.
        return result;
    }
    static double probability(int count, int greedy, int action) {
        if (count < 1 || count > 128 || greedy < 0 || greedy >= count || action < 0 || action >= count)
            throw new IllegalArgumentException("Invalid action probability");
        return EPSILON / count + (action == greedy ? 1 - EPSILON : 0);
    }
    private static void adjust(double[] weights, double[] features, double amount) {
        double norm = 1; for (double feature : features) norm += feature * feature;
        for (int i = 0; i < weights.length; i++) weights[i] += amount * features[i] / norm;
    }
    private static void adjustSuffix(double[] weights, double[] features, double amount) {
        // Preserve the original full320 normalizer; only the update mask changes.
        double norm = 1; for (double feature : features) norm += feature * feature;
        for (int i = TRAINABLE_START; i < weights.length; i++) weights[i] += amount * features[i] / norm;
    }
    private static void projectSuffix(double[] weights, double limit) {
        double total = l1(weights); if (total <= limit) return;
        for (int i = TRAINABLE_START; i < weights.length; i++) weights[i] *= limit / total;
    }
    String frozenPrefixSha256() { return prefixSha256(prior); }
    static String prefixSha256(double[] weights) {
        if (weights == null || weights.length < TRAINABLE_START) throw new IllegalArgumentException("Missing fixed prefix");
        var text = new StringBuilder();
        for (int i = 0; i < TRAINABLE_START; i++) text.append(Double.toHexString(weights[i])).append('\n');
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void project(double[] weights, double limit) {
        double total = l1(weights); if (total <= limit) return;
        for (int i = 0; i < weights.length; i++) weights[i] *= limit / total;
    }
    static double l1(double[] values) { double result = 0; for (double value : values) result += Math.abs(value); return result; }
    private static double dot(double[] a, double[] b) { double result = 0; for (int i = 0; i < a.length; i++) result += a[i] * b[i]; return result; }
    private static double clip(double value, double limit) { return Math.max(-limit, Math.min(limit, value)); }
    private static void bounded(double[] values, int length) {
        if (values == null || values.length != length) throw new IllegalArgumentException("Wrong bounded feature length");
        for (double value : values) if (!Double.isFinite(value) || Math.abs(value) > 1) throw new IllegalArgumentException("Unbounded feature");
    }
}
