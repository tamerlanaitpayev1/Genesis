package dev.genesis.ai;

import dev.genesis.core.agent.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class ResidualSuffixAblationV4Test {
    private static CandidatePolicyV3 prior() {
        double[] values = new double[CandidatePolicyV3.FEATURES.size()];
        for (int i = 0; i < values.length; i++) values[i] = (i % 7 - 3) / 20.0;
        values[0] = -0.0; return CandidatePolicyV3.fromWeights(values);
    }
    private static double[] feature(int index, double amount) { double[] result = new double[320]; result[index] = amount; return result; }
    private static double[] state() { double[] result = new double[16]; result[0] = 1; return result; }
    private static void prefixEquals(double[] expected, ResidualSuffixAblationV4 learner) {
        double[] actual = learner.model().weights(), residual = learner.residual();
        for (int i = 0; i < 256; i++) {
            assertEquals(Double.doubleToRawLongBits(expected[i]), Double.doubleToRawLongBits(actual[i]), "fixed coefficient " + i);
            assertEquals(0L, Double.doubleToRawLongBits(residual[i]), "untrainable residual " + i);
        }
    }
    @Test void oldCoefficientsIncludingNegativeZeroRemainBitwiseFixedAcrossUpdates() {
        var prior = prior(); var learner = new ResidualSuffixAblationV4(prior); String prefix = learner.frozenPrefixSha256();
        assertEquals(CandidatePolicyV4.fromWeights(Arrays.copyOf(prior.weights(), 320)).encode(), learner.model().encode());
        for (int step = 0; step < 100; step++) {
            learner.update(state(), feature(256 + step % 64, 1), feature(17, .5), step % 2 == 0 ? 8 : -8, state(), false);
            prefixEquals(prior.weights(), learner);
            assertEquals(prefix, ResidualSuffixAblationV4.prefixSha256(learner.model().weights()));
        }
        assertEquals(100, learner.updates());
    }
    @Test void oldFeatureEnergyStillContributesToFull320Normalizer() {
        var learner = new ResidualSuffixAblationV4(prior()); double[] chosen = feature(256, 1); chosen[0] = 1;
        learner.update(new double[16], chosen, new double[320], 1, null, true);
        assertEquals(.03 / 3, learner.residual()[256], 0); // A64-only normalizer would incorrectly produce.015.
        prefixEquals(prior().weights(), learner);
    }
    @Test void oldOnlyTransitionCanUpdateCriticWithoutUpdatingAnyActorCoordinate() {
        var learner = new ResidualSuffixAblationV4(prior());
        learner.update(state(), feature(1, 1), feature(2, .25), 1, null, true);
        assertEquals(.04, learner.valueWeights()[0], 0);
        assertArrayEquals(new double[320], learner.residual()); prefixEquals(prior().weights(), learner);
    }
    @Test void unchosenNewAffordanceStillReceivesCentredPolicyCredit() {
        var learner = new ResidualSuffixAblationV4(prior());
        learner.update(new double[16], new double[320], feature(256, .5), 1, null, true);
        assertEquals(-.03 * .5 / 1.25, learner.residual()[256], 0);
        prefixEquals(prior().weights(), learner);
    }
    @Test void suffixProjectionCannotRescaleTheFrozenPrior() {
        var p = prior(); var learner = new ResidualSuffixAblationV4(p); double[] chosen = new double[320], mean = new double[320];
        Arrays.fill(chosen, 1); Arrays.fill(mean, 256, 320, -1);
        for (int step = 0; step < 500; step++) learner.update(new double[16], chosen, mean, 8, null, true);
        assertTrue(ResidualSuffixAblationV4.l1(learner.residual()) <= 2.0 + 1e-12);
        assertTrue(ResidualSuffixAblationV4.l1(learner.residual()) >= 1.999999);
        prefixEquals(p.weights(), learner);
    }
    @Test void existingNonAgriculturalScoresStayExactlyEqualForIdenticalObservation() {
        var p = prior(); var learner = new ResidualSuffixAblationV4(p); var zero = learner.model(); var view = view();
        var food = CandidatePolicyV4.candidates(view).stream().filter(action -> action.kind() == Kind.EAT_CARRIED).findFirst().orElseThrow();
        learner.update(state(), CandidatePolicyV4.features(view, food), new double[320], 8, null, true);
        assertTrue(ResidualSuffixAblationV4.l1(learner.residual()) > 0); int checked = 0;
        for (var action : CandidatePolicyV4.candidates(view)) {
            double[] features = CandidatePolicyV4.features(view, action); boolean old = true;
            for (int i = 256; i < 320; i++) if (features[i] != 0) old = false;
            if (old) { assertEquals(Double.doubleToRawLongBits(zero.score(features)), Double.doubleToRawLongBits(learner.model().score(features))); checked++; }
        }
        assertTrue(checked >= 3); prefixEquals(p.weights(), learner);
    }
    @Test void malformedInputCannotPartiallyMutateEitherLearner() {
        var learner = new ResidualSuffixAblationV4(prior()); String before = learner.model().encode(); double[] bad = feature(257, Double.NaN);
        assertThrows(IllegalArgumentException.class, () -> learner.update(state(), bad, new double[320], 1, state(), false));
        assertThrows(IllegalArgumentException.class, () -> learner.update(state(), feature(256, 1), new double[320], Double.POSITIVE_INFINITY, state(), false));
        assertEquals(before, learner.model().encode()); assertEquals(0, learner.updates()); assertArrayEquals(new double[16], learner.valueWeights());
    }
    @Test void bootstrapAndExpectedDistributionStayNumericallyUnchanged() {
        var p = prior(); var learner = new ResidualSuffixAblationV4(p); var original = new ResidualExpectedSarsaV4(p);
        var choices = List.of(feature(0, 1), feature(256, -.5), feature(319, .25));
        assertArrayEquals(ResidualExpectedSarsaV4.expectedFeatures(choices, 1), ResidualSuffixAblationV4.expectedFeatures(choices, 1));
        for (int selected = 0; selected < choices.size(); selected++) assertEquals(ResidualExpectedSarsaV4.probability(3, 1, selected), ResidualSuffixAblationV4.probability(3, 1, selected), 0);
        // Suffix-only inputs make this first step identical to the full learner; future state is alive and bootstraps.
        var a = learner.update(state(), feature(256, 1), new double[320], .5, state(), false);
        var b = original.update(state(), feature(256, 1), new double[320], .5, state(), false);
        assertEquals(b.target(), a.target(), 0); assertEquals(b.appliedError(), a.appliedError(), 0);
        assertArrayEquals(original.valueWeights(), learner.valueWeights()); assertArrayEquals(original.residual(), learner.residual());
    }
    private static Observation view() {
        return new Observation("unit", "resident", 0, 1, new Position(0, 1, 0), new Needs(50, 25, 20, 100),
                Map.of("minecraft:sweet_berries", 1, "minecraft:wheat_seeds", 1),
                List.of(new SeenBlock(new Position(1, 0, 0), "minecraft:grass_block"), new SeenBlock(new Position(1, 1, 0), "minecraft:air"),
                        new SeenBlock(new Position(-1, 1, 0), "minecraft:barrel"), new SeenBlock(new Position(0, 1, 1), "minecraft:water")),
                "", new Feedback("AGENT", 0, "NONE", ""), AgentExperience.empty("resident"), AgentEquipment.observed(Map.of()), List.of(), List.of(), AgentSpatialMemory.empty("resident", 0));
    }
}
