package dev.genesis.core.social;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Explicit empirical estimates, not a learned psychology model.
 * P=(1+positive)/(2+positive+negative), confidence=n/(n+4).
 * Each evidence mass is capped at 32 and decays by exp(-elapsed/8192).
 */
public record BeliefSystem(Map<Topic, Estimate> beliefs) {
    public static final double MAX_EVIDENCE = 32;
    public static final double DECAY_TICKS = 8192.0;
    public enum Topic { COOPERATION, EXCHANGE_BENEFIT }

    public record Estimate(double positiveEvidence, double negativeEvidence, long updatedAt) {
        public Estimate {
            if (!valid(positiveEvidence) || !valid(negativeEvidence) || updatedAt < 0) {
                throw new IllegalArgumentException("Invalid belief evidence");
            }
        }

        public double probability() {
            return (1 + positiveEvidence) / (2 + positiveEvidence + negativeEvidence);
        }

        public double confidence() {
            double total = positiveEvidence + negativeEvidence;
            return total / (total + 4);
        }

        public Estimate at(long tick) {
            if (tick < updatedAt) throw new IllegalArgumentException("Belief time reversal");
            double decay = StrictMath.exp(-(tick - updatedAt) / DECAY_TICKS);
            return new Estimate(positiveEvidence * decay, negativeEvidence * decay, tick);
        }

        private static boolean valid(double value) {
            return Double.isFinite(value) && value >= 0 && value <= MAX_EVIDENCE;
        }
    }

    public BeliefSystem {
        EnumMap<Topic, Estimate> copy = new EnumMap<>(Topic.class);
        copy.putAll(beliefs);
        for (Topic topic : Topic.values()) {
            if (!copy.containsKey(topic) || copy.get(topic) == null) {
                throw new IllegalArgumentException("Missing belief topic");
            }
        }
        beliefs = Collections.unmodifiableMap(copy);
    }

    public static BeliefSystem empty() {
        EnumMap<Topic, Estimate> initial = new EnumMap<>(Topic.class);
        for (Topic topic : Topic.values()) initial.put(topic, new Estimate(0, 0, 0));
        return new BeliefSystem(initial);
    }

    public Estimate estimate(Topic topic) {
        return beliefs.get(Objects.requireNonNull(topic, "topic"));
    }

    public double value(Topic topic) {
        return estimate(topic).probability();
    }

    public BeliefSystem at(long tick) {
        EnumMap<Topic, Estimate> result = new EnumMap<>(Topic.class);
        beliefs.forEach((topic, value) -> result.put(topic, value.at(tick)));
        return new BeliefSystem(result);
    }

    public BeliefSystem observe(Topic topic, double benefit, long tick) {
        if (!Double.isFinite(benefit) || benefit < -1 || benefit > 1) {
            throw new IllegalArgumentException("Benefit must be in -1..1");
        }
        Estimate before = estimate(topic).at(tick);
        EnumMap<Topic, Estimate> result = new EnumMap<>(Topic.class);
        result.putAll(beliefs);
        result.put(topic, new Estimate(Math.min(MAX_EVIDENCE, before.positiveEvidence() + Math.max(0, benefit)),
                Math.min(MAX_EVIDENCE, before.negativeEvidence() + Math.max(0, -benefit)), tick));
        return new BeliefSystem(result);
    }
}
