package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV4;
import java.util.*;

/** New experiment learner only; frozen V4 actor vocabulary and first256 coefficients. */
final class ElapsedSuffixLearnerV1 {
    static final String METHOD = "berry-elapsed-v1-frozen256-suffix64-critic24-full320-normalization";
    static final double ACTOR_RATE = .03, VALUE_RATE = .08, MAX_RESIDUAL_L1 = 2, MAX_VALUE_L1 = 32;
    private final CandidatePolicyV4 prior;
    private final double[] residual = new double[320], value = new double[24];
    private long updates, actorUpdates;
    ElapsedSuffixLearnerV1(CandidatePolicyV4 prior, String expectedSha256) {
        this.prior = Objects.requireNonNull(prior);
        if (!prior.sha256().equals(expectedSha256)) throw new IllegalArgumentException("Explicit canonical prior SHA required");
    }
    CandidatePolicyV4 model() {
        double[] combined = prior.weights();
        for (int i = 256; i < 320; i++) combined[i] += residual[i];
        return CandidatePolicyV4.fromWeights(combined);
    }
    double[] residual() { return residual.clone(); }
    double[] valueWeights() { return value.clone(); }
    long updates() { return updates; }
    long actorUpdates() { return actorUpdates; }
    record Update(long elapsedTicks, double discount, double stateValue, double centredAdvantage, double nextValue,
                  double reward, double unclippedTarget, double target, double rawError, double appliedError,
                  double actorNormalizer, double valueNormalizer, double residualL1, double valueL1,
                  boolean actorUpdated, long updates) { }

    Optional<Update> update(double[] state, double[] chosen, double[] expected, double reward,
                            double[] next, long elapsed, boolean died, boolean resolved, boolean trainActor) {
        bounded(state, 24); bounded(chosen, 320); bounded(expected, 320);
        if (!Double.isFinite(reward) || Math.abs(reward) > 32 || elapsed < 1 || elapsed > BerryGrowthClockV1.MAX_WORLD_TICKS)
            throw new IllegalArgumentException("Invalid bounded body transition");
        // Resolved includes CANCELLED and DIED. Only an ACCEPTED, unfinished action has resolved=false.
        if (!resolved) {
            if (died) throw new IllegalArgumentException("Death is terminal, not a pending cutoff");
            return Optional.empty(); // Paid partial time remains in the world trace, never a fake completed action.
        }
        if (!died) bounded(next, 24);
        double[] centred = new double[320]; for (int i = 0; i < 320; i++) centred[i] = chosen[i] - expected[i];
        double before = dot(value, state), advantage = dot(residual, centred), future = died ? 0 : dot(value, next);
        double discount = ElapsedBodyRewardV1.discount(elapsed), rawTarget = reward + discount * future;
        double target = clip(rawTarget, 8), raw = target - before - advantage, error = clip(raw, 1);
        double actorNorm = norm(centred), valueNorm = norm(state);
        for (int i = 0; i < 24; i++) value[i] += VALUE_RATE * error * state[i] / valueNorm;
        project(value, MAX_VALUE_L1);
        if (trainActor) {
            for (int i = 256; i < 320; i++) residual[i] += ACTOR_RATE * error * centred[i] / actorNorm;
            project(residual, MAX_RESIDUAL_L1); actorUpdates++;
        }
        return Optional.of(new Update(elapsed, discount, before, advantage, future, reward, rawTarget, target, raw, error,
                actorNorm, valueNorm, l1(residual), l1(value), trainActor, ++updates));
    }
    /** Caller declares exploration; uniform curriculum means epsilon1, later collection may use epsilon.20. */
    static double[] expectedFeatures(List<double[]> choices, int greedy, double epsilon) {
        if (choices == null || choices.isEmpty() || choices.size() > 128 || greedy < 0 || greedy >= choices.size()
                || !Double.isFinite(epsilon) || epsilon < 0 || epsilon > 1) throw new IllegalArgumentException("Invalid distribution");
        double[] result = new double[320];
        for (int a = 0; a < choices.size(); a++) {
            bounded(choices.get(a), 320); double probability = epsilon / choices.size() + (a == greedy ? 1 - epsilon : 0);
            for (int i = 0; i < 320; i++) result[i] += probability * choices.get(a)[i];
        }
        for (int i = 0; i < 320; i++) result[i] = clip(result[i], 1);
        return result;
    }
    private static double norm(double[] features) { double result = 1; for (double x : features) result += x * x; return result; }
    private static double dot(double[] a, double[] b) { double result = 0; for (int i = 0; i < a.length; i++) result += a[i] * b[i]; return result; }
    static double l1(double[] a) { double result = 0; for (double x : a) result += Math.abs(x); return result; }
    private static void project(double[] a, double cap) { double total = l1(a); if (total > cap) for (int i = 0; i < a.length; i++) a[i] *= cap / total; }
    private static double clip(double value, double cap) { return Math.max(-cap, Math.min(cap, value)); }
    private static void bounded(double[] a, int size) {
        if (a == null || a.length != size) throw new IllegalArgumentException("Wrong feature shape");
        for (double x : a) if (!Double.isFinite(x) || Math.abs(x) > 1) throw new IllegalArgumentException("Unbounded feature");
    }
}
