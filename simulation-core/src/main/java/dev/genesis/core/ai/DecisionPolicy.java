package dev.genesis.core.ai;

import dev.genesis.core.WorldState.Task;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Optional stateless work selector shared by all residents. Implementations must be bounded,
 * deterministic and free of I/O; they receive no mutable simulation state. Urgent needs and
 * mandatory cargo delivery never enter this interface. A policy cannot create or pay for work.
 */
@FunctionalInterface
public interface DecisionPolicy {
    int SCHEMA_VERSION = 1;
    List<Task> ACTIONS = List.of(Task.GATHER_WOOD, Task.FETCH_WATER, Task.GATHER_FOOD,
            Task.PRODUCE_FOOD, Task.BUILD, Task.REST);
    List<String> FEATURES = List.of("hunger", "thirst", "fatigue", "health",
            "stock_wood_ratio", "stock_food_ratio", "stock_water_ratio",
            "projected_wood_ratio", "projected_food_ratio", "projected_water_ratio",
            "population_ratio", "project_present", "project_work_remaining", "housing_coverage",
            "farm_reachable", "farm_water_available");

    /** Null, an unavailable action or a RuntimeException selects the unchanged rule teacher. */
    Task choose(Observation observation);

    /**
     * Version-1 features have the order above and are finite values in [0,1]. Stock/projected
     * ratios are clipped at the existing rule target; population is divided by 100 and clipped.
     * Tick and residentId are trace metadata, deliberately excluded from model features.
     * Resource/farm actions have a reachable target. BUILD requires a funded project; REST is
     * structurally allowed. Their routes are still checked by the ordinary task executor, so
     * "valid" is an assignment contract, not a promise that navigation or future work succeeds.
     */
    record Observation(long tick, String residentId, List<Double> features, Set<Task> validActions) {
        public Observation {
            if (tick < 0) throw new IllegalArgumentException("Negative observation tick");
            Objects.requireNonNull(residentId, "residentId");
            if (residentId.isBlank()) throw new IllegalArgumentException("Blank resident id");
            features = List.copyOf(features);
            if (features.size() != FEATURES.size()) throw new IllegalArgumentException("Wrong observation feature count");
            for (double feature : features) if (!Double.isFinite(feature) || feature < 0 || feature > 1)
                throw new IllegalArgumentException("Observation features must be finite and normalized");
            Objects.requireNonNull(validActions, "validActions");
            if (validActions.isEmpty() || !ACTIONS.containsAll(validActions))
                throw new IllegalArgumentException("Invalid work action mask");
            validActions = Collections.unmodifiableSet(EnumSet.copyOf(validActions));
        }
    }

    record Decision(Observation observation, Task teacher, Task selected, boolean fallback) {
        public Decision {
            Objects.requireNonNull(observation, "observation");
            if (!observation.validActions().contains(teacher) || !observation.validActions().contains(selected))
                throw new IllegalArgumentException("Teacher and selected action must belong to the mask");
        }
    }

    /**
     * Called once per free work decision, before assignment. Observer exceptions propagate:
     * an offline recorder must fail its experiment on an I/O error, not publish a partial success.
     * Neither this observer nor the policy is serialized; restore must supply the same policy.
     */
    @FunctionalInterface
    interface Observer { void observe(Decision decision); }
}
