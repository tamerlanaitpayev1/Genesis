package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.CandidatePolicyV3;
import dev.genesis.core.agent.CandidatePolicyV4;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Numerical algorithm/unit fixtures only, never evidence of learnt native resource supply. */
class ResidualExpectedSarsaV4Test {
    @Test void exactV3PriorCopiesAll256CoefficientsAndOnlyAdds64Zeros() {
        double[] coefficients = new double[256]; coefficients[0] = .15; coefficients[243] = -.17; coefficients[255] = .23;
        var prior = CandidatePolicyV3.fromWeights(coefficients); var learner = new ResidualExpectedSarsaV4(prior);
        assertArrayEquals(coefficients, Arrays.copyOf(learner.model().weights(), 256));
        assertArrayEquals(new double[64], Arrays.copyOfRange(learner.model().weights(), 256, 320));
        assertArrayEquals(new double[320], learner.residual()); assertArrayEquals(new double[16], learner.valueWeights());
    }

    @Test void exactFirstUpdateCanBeIndependentlyReconstructedForANewFoodFeature() {
        var learner = new ResidualExpectedSarsaV4(base()); double[] chosen = new double[320], mean = new double[320];
        chosen[256] = 1; mean[256] = .25;
        var update = learner.update(state(), chosen, mean, .6, state(), false);
        assertEquals(.6, update.rawError(), 0); assertEquals(.6, update.appliedError(), 0);
        assertEquals(.08 * .6 / 2, learner.valueWeights()[0], 0);
        assertEquals(.03 * .6 * .75 / (1 + .75 * .75), learner.residual()[256], 1e-16);
        assertEquals(1, learner.updates()); assertEquals(0, update.centredAdvantage());
    }
    private static CandidatePolicyV2 base() {
        double[] weights = new double[243];
        for (int i = 0; i < weights.length; i++) weights[i] = i / 243.0;
        return CandidatePolicyV2.fromWeights(weights);
    }
    private static double[] state() { double[] state = new double[16]; state[0] = 1; return state; }
    private static double[] feature(double first) { double[] values = new double[320]; values[0] = first; return values; }

    @Test void warmStartCopiesEveryOldCoefficientAndAddsNoHandSetExplorationPreference() {
        var old = base(); String encoded = old.encode(); var learner = new ResidualExpectedSarsaV4(old); var warm = learner.model();
        assertArrayEquals(old.weights(), Arrays.copyOf(warm.weights(), 243));
        assertArrayEquals(new double[77], Arrays.copyOfRange(warm.weights(), 243, 320));
        learner.update(state(), feature(1), feature(.5), -.1, state(), false);
        assertEquals(encoded, old.encode()); assertEquals(warm.encode(), CandidatePolicyV4.fromWeights(Arrays.copyOf(old.weights(), 320)).encode());
    }

    @Test void policyMeanUsesTheActualUniformGreedyMixtureAndCentresItsAdvantages() {
        var choices = List.of(feature(1), feature(-1)); var mean = ResidualExpectedSarsaV4.expectedFeatures(choices, 0);
        assertEquals(.8, mean[0], 1e-12);
        double a = ResidualExpectedSarsaV4.probability(2, 0, 0), b = ResidualExpectedSarsaV4.probability(2, 0, 1);
        assertEquals(1, a + b, 1e-12); assertEquals(0, a * (1 - mean[0]) + b * (-1 - mean[0]), 1e-12);
    }

    @Test void commonStateBenefitCannotCreateAnUncontrastedActionPreference() {
        var learner = new ResidualExpectedSarsaV4(base()); var identical = feature(1);
        for (int i = 0; i < 30; i++) learner.update(state(), identical, identical, .5, state(), false);
        assertEquals(0, ResidualExpectedSarsaV4.l1(learner.residual())); assertTrue(learner.value(state()) > 0);
    }

    @Test void aCostlyUnhelpfulTransitionLowersItsRelativeResidualAtTheFirstUpdate() {
        var learner = new ResidualExpectedSarsaV4(base()); var update = learner.update(state(), feature(1), feature(.1), -.116, state(), false);
        assertTrue(update.appliedError() < 0); assertTrue(learner.residual()[0] < 0); assertEquals(-.116, update.target(), 1e-12);
        assertEquals(0, update.stateValue()); // Frozen baseline scores never masquerade as state/Q estimates.
    }

    @Test void actualDeathStopsBootstrapButAnAliveBudgetTruncationDoesNot() {
        var alive = new ResidualExpectedSarsaV4(base()); var dead = new ResidualExpectedSarsaV4(base());
        alive.update(state(), feature(1), feature(1), 1, state(), false);
        dead.update(state(), feature(1), feature(1), 1, state(), false);
        var continuing = alive.update(state(), feature(1), feature(1), 0, state(), false);
        var terminal = dead.update(state(), feature(1), feature(1), 0, null, true);
        assertTrue(continuing.nextValue() > 0); assertEquals(0, terminal.nextValue()); assertEquals(0, terminal.target());
    }

    @Test void manyContradictoryTransitionsRemainInsidePredeclaredInfluenceAndValueBounds() {
        var learner = new ResidualExpectedSarsaV4(base());
        for (int i = 0; i < 2000; i++) {
            var update = learner.update(state(), feature(i % 2 == 0 ? 1 : -1), feature(0), i % 3 == 0 ? -8 : 8, state(), false);
            assertTrue(update.residualL1() <= ResidualExpectedSarsaV4.MAX_RESIDUAL_L1 + 1e-12);
            assertTrue(update.valueL1() <= ResidualExpectedSarsaV4.MAX_VALUE_L1 + 1e-12);
            assertTrue(Math.abs(update.appliedError()) <= 1);
        }
        var exposed = learner.residual(); exposed[0] = 900;
        assertTrue(Math.abs(learner.residual()[0]) <= ResidualExpectedSarsaV4.MAX_RESIDUAL_L1);
    }

    @Test void malformedTransitionCannotPartiallyChangeTheLearnedState() {
        var learner = new ResidualExpectedSarsaV4(base()); var malformed = feature(1); malformed[254] = Double.NaN;
        String original = learner.model().encode();
        assertThrows(IllegalArgumentException.class, () -> learner.update(state(), malformed, feature(0), .1, state(), false));
        assertEquals(original, learner.model().encode()); assertEquals(0, learner.updates()); assertArrayEquals(new double[16], learner.valueWeights());
    }


    @Test void compactTraceVectorRetainsEveryCoefficientAndNegativeZeroExactly() {
        double[] source = new double[320]; source[5] = Math.PI / 7; source[27] = -0.0; source[244] = -.125;
        Object encoded = PhysicalAgentSupplyTrainingV4.vector(source);
        assertInstanceOf(Map.class, encoded);
        Map<?, ?> compact = (Map<?, ?>) encoded; double[] restored = new double[((Number) compact.get("size")).intValue()];
        for (Object entry : (List<?>) compact.get("nonzero")) {
            List<?> pair = (List<?>) entry; restored[((Number) pair.get(0)).intValue()] = ((Number) pair.get(1)).doubleValue();
        }
        for (int i = 0; i < source.length; i++) assertEquals(Double.doubleToRawLongBits(source[i]), Double.doubleToRawLongBits(restored[i]));
        double[] dense = new double[320]; Arrays.fill(dense, Math.PI / 7);
        assertInstanceOf(double[].class, PhysicalAgentSupplyTrainingV4.vector(dense));
    }
}
