package dev.genesis.ai;
import org.junit.jupiter.api.Test;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class BerryObservedCriticV1Test {
    private static Observation view(int age, int berries) {
        return new SyntheticBerryRenewalWorldV1(7, 0, new SyntheticBerryRenewalWorldV1.Config(new Needs(50, 25, 10, 100), berries, 0, age, 15, false)).observe();
    }
    @Test void currentLocalImmatureStagesAreDifferentObservedInputsAndUnknownStageIsNotImagined() {
        double[] empty = BerryObservedCriticV1.features(view(-1, 1));
        assertEquals(24, empty.length); assertEquals(.125, empty[16]); assertEquals(1, empty[21]); assertEquals(0, empty[22]);
        for (int age = 0; age <= 3; age++) {
            double[] values = BerryObservedCriticV1.features(view(age, 1));
            assertEquals(0, values[16]); assertEquals(.125, values[17 + age]); assertEquals(2.0 / 6, values[21]); assertEquals(age / 3.0, values[22]);
            assertEquals(1.0 / 16, values[23]); for (double v : values) assertTrue(v >= 0 && v <= 1);
        }
    }
    @Test void theCriticReceivesOnlyTheActorObservationAndPreservesTheOldStatePrefix() {
        var observation = view(1, 4); var values = BerryObservedCriticV1.features(observation);
        assertArrayEquals(PhysicalAgentSupplyTrainingV3.stateFeatures(observation), Arrays.copyOf(values, 16));
        assertEquals(List.of(Observation.class), Arrays.asList(Arrays.stream(BerryObservedCriticV1.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("features")).findFirst().orElseThrow().getParameterTypes()));
        assertEquals(8, BerryObservedCriticV1.EXTRA_FEATURES.size());
    }
}
