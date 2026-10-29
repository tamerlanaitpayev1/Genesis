package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.CandidatePolicyV3;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Numerical algorithm/unit fixtures only, never evidence of learnt native resource supply. */
class ResidualExpectedSarsaV3Test {
    private static CandidatePolicyV2 base() {
        double[] weights = new double[243];
        for (int i = 0; i < weights.length; i++) weights[i] = i / 243.0;
        return CandidatePolicyV2.fromWeights(weights);
    }
    private static double[] state() { double[] state = new double[16]; state[0] = 1; return state; }
    private static double[] feature(double first) { double[] values = new double[256]; values[0] = first; return values; }

    @Test void warmStartCopiesEveryOldCoefficientAndAddsNoHandSetExplorationPreference() {
        var old = base(); String encoded = old.encode(); var learner = new ResidualExpectedSarsaV3(old); var warm = learner.model();
        assertArrayEquals(old.weights(), Arrays.copyOf(warm.weights(), 243));
        assertArrayEquals(new double[13], Arrays.copyOfRange(warm.weights(), 243, 256));
        learner.update(state(), feature(1), feature(.5), -.1, state(), false);
        assertEquals(encoded, old.encode()); assertEquals(warm.encode(), CandidatePolicyV3.fromWeights(Arrays.copyOf(old.weights(), 256)).encode());
    }

    @Test void policyMeanUsesTheActualUniformGreedyMixtureAndCentresItsAdvantages() {
        var choices = List.of(feature(1), feature(-1)); var mean = ResidualExpectedSarsaV3.expectedFeatures(choices, 0);
        assertEquals(.8, mean[0], 1e-12);
        double a = ResidualExpectedSarsaV3.probability(2, 0, 0), b = ResidualExpectedSarsaV3.probability(2, 0, 1);
        assertEquals(1, a + b, 1e-12); assertEquals(0, a * (1 - mean[0]) + b * (-1 - mean[0]), 1e-12);
    }

    @Test void commonStateBenefitCannotCreateAnUncontrastedActionPreference() {
        var learner = new ResidualExpectedSarsaV3(base()); var identical = feature(1);
        for (int i = 0; i < 30; i++) learner.update(state(), identical, identical, .5, state(), false);
        assertEquals(0, ResidualExpectedSarsaV3.l1(learner.residual())); assertTrue(learner.value(state()) > 0);
    }

    @Test void aCostlyUnhelpfulTransitionLowersItsRelativeResidualAtTheFirstUpdate() {
        var learner = new ResidualExpectedSarsaV3(base()); var update = learner.update(state(), feature(1), feature(.1), -.116, state(), false);
        assertTrue(update.appliedError() < 0); assertTrue(learner.residual()[0] < 0); assertEquals(-.116, update.target(), 1e-12);
        assertEquals(0, update.stateValue()); // Frozen baseline scores never masquerade as state/Q estimates.
    }

    @Test void actualDeathStopsBootstrapButAnAliveBudgetTruncationDoesNot() {
        var alive = new ResidualExpectedSarsaV3(base()); var dead = new ResidualExpectedSarsaV3(base());
        alive.update(state(), feature(1), feature(1), 1, state(), false);
        dead.update(state(), feature(1), feature(1), 1, state(), false);
        var continuing = alive.update(state(), feature(1), feature(1), 0, state(), false);
        var terminal = dead.update(state(), feature(1), feature(1), 0, null, true);
        assertTrue(continuing.nextValue() > 0); assertEquals(0, terminal.nextValue()); assertEquals(0, terminal.target());
    }

    @Test void manyContradictoryTransitionsRemainInsidePredeclaredInfluenceAndValueBounds() {
        var learner = new ResidualExpectedSarsaV3(base());
        for (int i = 0; i < 2000; i++) {
            var update = learner.update(state(), feature(i % 2 == 0 ? 1 : -1), feature(0), i % 3 == 0 ? -8 : 8, state(), false);
            assertTrue(update.residualL1() <= ResidualExpectedSarsaV3.MAX_RESIDUAL_L1 + 1e-12);
            assertTrue(update.valueL1() <= ResidualExpectedSarsaV3.MAX_VALUE_L1 + 1e-12);
            assertTrue(Math.abs(update.appliedError()) <= 1);
        }
        var exposed = learner.residual(); exposed[0] = 900;
        assertTrue(Math.abs(learner.residual()[0]) <= ResidualExpectedSarsaV3.MAX_RESIDUAL_L1);
    }

    @Test void malformedTransitionCannotPartiallyChangeTheLearnedState() {
        var learner = new ResidualExpectedSarsaV3(base()); var malformed = feature(1); malformed[254] = Double.NaN;
        String original = learner.model().encode();
        assertThrows(IllegalArgumentException.class, () -> learner.update(state(), malformed, feature(0), .1, state(), false));
        assertEquals(original, learner.model().encode()); assertEquals(0, learner.updates()); assertArrayEquals(new double[16], learner.valueWeights());
    }

    @Test void totalBudgetIncludesBothEvaluationSplitsAndAllThreeArms() {
        var c = PhysicalAgentResidualTrainingV3.Config.defaults();
        assertEquals(10368, (c.rounds() * c.trainSeeds() + 3 * (c.validationSeeds() + c.testSeeds())) * 3 * c.steps());
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentResidualTrainingV3.Config(3, 7, 2, 4, 96, 180));
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentResidualTrainingV3.Config(3, 6, 2, 5, 96, 180));
        assertTrue(PhysicalAgentResidualTrainingV3.TEST_SEED > PhysicalAgentResidualTrainingV3.VALIDATION_SEED + 4);
    }

    @Test void compactTraceVectorRetainsEveryCoefficientAndNegativeZeroExactly() {
        double[] source = new double[256]; source[5] = Math.PI / 7; source[27] = -0.0; source[244] = -.125;
        Object encoded = PhysicalAgentResidualTrainingV3.vector(source);
        assertInstanceOf(Map.class, encoded);
        Map<?, ?> compact = (Map<?, ?>) encoded; double[] restored = new double[((Number) compact.get("size")).intValue()];
        for (Object entry : (List<?>) compact.get("nonzero")) {
            List<?> pair = (List<?>) entry; restored[((Number) pair.get(0)).intValue()] = ((Number) pair.get(1)).doubleValue();
        }
        for (int i = 0; i < source.length; i++) assertEquals(Double.doubleToRawLongBits(source[i]), Double.doubleToRawLongBits(restored[i]));
        double[] dense = new double[256]; Arrays.fill(dense, Math.PI / 7);
        assertInstanceOf(double[].class, PhysicalAgentResidualTrainingV3.vector(dense));
    }
}
