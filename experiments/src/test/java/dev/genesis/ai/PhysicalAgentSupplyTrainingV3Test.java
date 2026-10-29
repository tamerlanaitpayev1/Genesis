package dev.genesis.ai;

import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Guards/arithmetic only. Never instantiates a world, especially reserved test seeds. */
class PhysicalAgentSupplyTrainingV3Test {
    @Test void oneFixedPlanHasSeparateMaximumAndValidationRejectedBudget() {
        var config = PhysicalAgentSupplyTrainingV3.Config.defaults();
        int training = config.rounds() * config.trainSeeds() * 3 * config.steps();
        int validation = 3 * config.validationSeeds() * 3 * config.steps();
        int test = 3 * config.testSeeds() * 3 * config.steps();
        assertEquals(6912, training + validation); assertEquals(10368, training + validation + test);
        assertEquals(5_100_001L, PhysicalAgentSupplyTrainingV3.TEST_SEED);
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentSupplyTrainingV3.Config(2, 6, 2, 4, 96, 180));
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentSupplyTrainingV3.Config(3, 6, 2, 4, 32, 180));
    }

    @Test void unseenTestIsOpenedOnlyByCompletedPassingValidation() {
        assertFalse(PhysicalAgentSupplyTrainingV3.validationAllowsTest(Map.of("validation", Map.of("supplyGate", Map.of("eligible", false)))));
        assertTrue(PhysicalAgentSupplyTrainingV3.validationAllowsTest(Map.of("validation", Map.of("supplyGate", Map.of("eligible", true)))));
        assertThrows(IllegalStateException.class, () -> PhysicalAgentSupplyTrainingV3.validationAllowsTest(Map.of()));
        assertThrows(IllegalStateException.class, () -> PhysicalAgentSupplyTrainingV3.validationAllowsTest(Map.of("validation", Map.of("supplyGate", Map.of("eligible", "true")))));
    }

    @Test void historicalWorldOrWrongSensorCannotStartThisDeclaredExperiment() {
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentSupplyTrainingV3.requireEnvironment(Map.of("--world-revision", "corrected-grass")));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentSupplyTrainingV3.requireEnvironment(Map.of("--world-revision", PhysicalAgentSupplyTrainingV3.WORLD_REVISION,
                "--expected-sensor-hash", "0".repeat(64), "--expected-world-hash", "0".repeat(64))));
    }

    @Test void helpAndRejectedConfigurationCannotConsumeReservedSeeds() throws Exception {
        var output = new ByteArrayOutputStream(); var stream = new PrintStream(output);
        assertEquals(0, PhysicalAgentSupplyTrainingV3.run(new String[]{"--help"}, stream));
        assertTrue(output.toString().contains("validation before reserved test"));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentSupplyTrainingV3.run(new String[]{"--steps", "16"}, stream));
    }
}
