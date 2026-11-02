package dev.genesis.ai;
import dev.genesis.core.agent.CandidatePolicyV4;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Artificial numerical unit vectors are not trained model weights or evidence of learned agriculture. */
class ElapsedSuffixLearnerV1Test {
    private static CandidatePolicyV4 prior() {
        double[] weights = new double[320]; weights[0] = -.0; weights[12] = .35; weights[255] = -.2; weights[256] = .1;
        return CandidatePolicyV4.fromWeights(weights);
    }
    private static ElapsedSuffixLearnerV1 learner() { var prior = prior(); return new ElapsedSuffixLearnerV1(prior, prior.sha256()); }
    private static double[] state() { double[] s = new double[24]; s[0] = 1; return s; }
    @Test void exactSuffixUpdateIncludesFrozenPrefixFeaturesInItsNormalizer() {
        var learner = learner(); double[] chosen = new double[320], mean = new double[320]; chosen[0] = 1; chosen[256] = 1; mean[256] = .25;
        var update = learner.update(state(), chosen, mean, .6, state(), 120, false, true, true).orElseThrow();
        assertEquals(1 + 1 + .75 * .75, update.actorNormalizer(), 0);
        assertEquals(.03 * .6 * .75 / update.actorNormalizer(), learner.residual()[256], 1e-16);
        assertEquals(.08 * .6 / 2, learner.valueWeights()[0], 0); assertEquals(0, learner.residual()[0], 0);
        assertArrayEquals(Arrays.copyOf(prior().weights(), 256), Arrays.copyOf(learner.model().weights(), 256));
    }
    @Test void longAndShortActionsUseTheirActualElapsedDiscountAndOnlyDeathStopsBootstrap() {
        var shortAction = learner(); var longAction = learner(); var death = learner(); double[] zero = new double[320];
        for (var l : List.of(shortAction, longAction, death)) l.update(state(), zero, zero, 1, state(), 1, false, true, false);
        var shortUpdate = shortAction.update(state(), zero, zero, 0, state(), 10, false, true, false).orElseThrow();
        var longUpdate = longAction.update(state(), zero, zero, 0, state(), 2400, false, true, false).orElseThrow();
        var deadUpdate = death.update(state(), zero, zero, 0, null, 10, true, true, false).orElseThrow();
        assertEquals(ElapsedBodyRewardV1.discount(10) * .04, shortUpdate.target(), 1e-15);
        assertTrue(longUpdate.target() < shortUpdate.target()); assertEquals(0, deadUpdate.nextValue()); assertEquals(0, deadUpdate.target());
    }
    @Test void pendingCutoffHasNoActorOrCriticUpdateAndCriticOnlyPhaseDoesNotMoveThePolicy() {
        var l = learner(); String initial = l.model().encode(); double[] chosen = new double[320]; chosen[256] = 1;
        assertTrue(l.update(state(), chosen, new double[320], -.2, null, 11, false, false, true).isEmpty());
        assertEquals(0, l.updates()); assertEquals(initial, l.model().encode()); assertArrayEquals(new double[24], l.valueWeights());
        l.update(state(), chosen, new double[320], .8, state(), 400, false, true, false);
        assertEquals(initial, l.model().encode()); assertTrue(l.valueWeights()[0] > 0); assertEquals(0, l.actorUpdates());
    }
    @Test void explicitPriorHashAndBoundedMeanAreRequired() {
        assertThrows(IllegalArgumentException.class, () -> new ElapsedSuffixLearnerV1(prior(), "0".repeat(64)));
        double[] a = new double[320], b = new double[320]; a[256] = 1; b[256] = -1;
        assertEquals(0, ElapsedSuffixLearnerV1.expectedFeatures(List.of(a, b), 0, 1)[256], 0);
        assertEquals(.8, ElapsedSuffixLearnerV1.expectedFeatures(List.of(a, b), 0, .2)[256], 1e-12);
        assertThrows(IllegalArgumentException.class, () -> ElapsedSuffixLearnerV1.expectedFeatures(List.of(a), 0, Double.NaN));
    }
    @Test void repeatedAdversarialUpdatesStayBoundedWithoutChangingAnyFrozenCoefficient() {
        var l = learner(); double[] a = new double[320], b = new double[320]; Arrays.fill(a, 1); Arrays.fill(b, -1);
        for (int i = 0; i < 800; i++) l.update(state(), a, b, 8, null, 20, true, true, true);
        assertTrue(ElapsedSuffixLearnerV1.l1(l.residual()) <= 2 + 1e-12); assertTrue(ElapsedSuffixLearnerV1.l1(l.valueWeights()) <= 32 + 1e-12);
        assertArrayEquals(Arrays.copyOf(prior().weights(), 256), Arrays.copyOf(l.model().weights(), 256));
    }
}
