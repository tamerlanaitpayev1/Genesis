package dev.genesis.core.social;

import java.util.Objects;

/** Small inspectable baseline using bodily deficits and experienced exchange value. */
public final class MotivationSystem {
    private MotivationSystem() { }

    public enum Goal { SATISFY_THIRST, SATISFY_HUNGER, REST, BUILD_RESERVE, EXPLORE, CONSIDER_EXCHANGE,
        CARE_FOR_DEPENDENT, WAIT_FOR_CARE, RESPOND_TO_PROPOSAL, SHARE_INFORMATION }

    /** Hunger, thirst and fatigue are deficits: zero satisfied, one urgent. */
    public record Needs(double hunger, double thirst, double fatigue, double health) {
        public Needs {
            unit(hunger);
            unit(thirst);
            unit(fatigue);
            unit(health);
        }
    }

    public static Goal decide(Needs needs, int food, int water, BeliefSystem beliefs) {
        Objects.requireNonNull(needs, "needs");
        Objects.requireNonNull(beliefs, "beliefs");
        if (food < 0 || water < 0) throw new IllegalArgumentException("Negative personal stock");
        if (needs.thirst() >= 0.65) return Goal.SATISFY_THIRST;
        if (needs.hunger() >= 0.65) return Goal.SATISFY_HUNGER;
        if (needs.fatigue() >= 0.7 || needs.health() < 0.4) return Goal.REST;
        if (Math.min(food, water) < 2) return Goal.BUILD_RESERVE;
        // Mild experiential bias; eligibility and actual exchange terms remain runtime decisions.
        if (beliefs.value(BeliefSystem.Topic.EXCHANGE_BENEFIT) > 0.55) return Goal.CONSIDER_EXCHANGE;
        return Goal.EXPLORE;
    }

    private static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1) {
            throw new IllegalArgumentException("Need must be finite in 0..1");
        }
    }
}
