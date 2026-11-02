package dev.genesis.ai;

import dev.genesis.core.agent.*;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** No worlds are constructed: configuration, observation privacy, masks and evidence encoding only. */
class PhysicalAgentSupplyTrainingV4Test {
    @Test void FullTimePlanHasAnExplicitTotalActionAndEvidenceBound() {
        var c = PhysicalAgentSupplyTrainingV4.Config.defaults();
        int training = c.rounds() * c.trainSeeds() * 3 * c.decisionsPerEpisode();
        int validation = 3 * c.validationSeeds() * 3 * c.decisionsPerEpisode(); int test = 3 * c.testSeeds() * 3 * c.decisionsPerEpisode();
        assertEquals(12960, training); assertEquals(17280, training + validation); assertEquals(25920, training + validation + test);
        assertEquals(96L * 1024 * 1024, PhysicalAgentSupplyTrainingV4.MAX_OUTPUT_BYTES);
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentSupplyTrainingV4.Config(3, 6, 2, 4, 2410, 180));
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentSupplyTrainingV4.Config(3, 6, 2, 5, 2400, 180));
    }
    @Test void ReservedTestRequiresCompletedPassingValidation() {
        assertFalse(PhysicalAgentSupplyTrainingV4.validationAllowsTest(Map.of("validation", Map.of("supplyGate", Map.of("eligible", false)))));
        assertTrue(PhysicalAgentSupplyTrainingV4.validationAllowsTest(Map.of("validation", Map.of("supplyGate", Map.of("eligible", true)))));
        assertThrows(IllegalStateException.class, () -> PhysicalAgentSupplyTrainingV4.validationAllowsTest(Map.of()));
        assertThrows(IllegalStateException.class, () -> PhysicalAgentSupplyTrainingV4.validationAllowsTest(Map.of("validation", Map.of("supplyGate", Map.of("eligible", "true")))));
    }
    @Test void HelpAndStaleContractsCannotOpenTrialWorlds() throws Exception {
        var bytes = new ByteArrayOutputStream(); var out = new PrintStream(bytes);
        assertEquals(0, PhysicalAgentSupplyTrainingV4.run(new String[]{"--help"}, out)); assertTrue(bytes.toString().contains("validation before reserved test"));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentSupplyTrainingV4.run(new String[]{"--steps", "16"}, out));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentSupplyTrainingV4.requireEnvironment(Map.of("--world-revision", "corrected-grass-vertical-v1")));
    }
    private static Observation view() {
        return new Observation("unit", "resident", 0, 1, new Position(0, 1, 0), new Needs(50, 25, 20, 100),
                Map.of("minecraft:sweet_berries", 1, "minecraft:wheat_seeds", 1, "minecraft:apple", 1),
                List.of(new SeenBlock(new Position(1, 0, 0), "minecraft:grass_block"), new SeenBlock(new Position(1, 1, 0), "minecraft:air"),
                        new SeenBlock(new Position(-1, 1, 0), "minecraft:barrel")), "", new Feedback("AGENT", 0, "NONE", ""),
                AgentExperience.empty("resident"), AgentEquipment.observed(Map.of("minecraft:wooden_hoe", 59)), List.of(), List.of(), AgentSpatialMemory.empty("resident", 0));
    }
    @Test void UnsupportedFarmingAndItemVocabularyAreMaskedBeforeScoringButOwnFoodRemains() {
        var result = PhysicalAgentSupplyTrainingV4.choices(CandidatePolicyV4.fromWeights(new double[320]), view());
        assertTrue(result.intents().stream().allMatch(SyntheticSurvivalWorldV4::supportedIntent));
        assertTrue(result.intents().stream().anyMatch(action -> action.kind() == Kind.EAT_CARRIED));
        assertTrue(result.masked().keySet().stream().anyMatch(key -> key.startsWith("TILL:")));
        assertTrue(result.masked().keySet().stream().anyMatch(key -> key.startsWith("PLACE:")));
        assertTrue(result.masked().keySet().stream().anyMatch(key -> key.startsWith("WITHDRAW:minecraft:wooden_hoe")));
        assertTrue(result.intents().stream().anyMatch(action -> action.kind() == Kind.WITHDRAW)); // Unknown stock is not an oracle mask.
        assertEquals(2.0 / 16, PhysicalAgentSupplyTrainingV4.stateFeatures(view())[6], 0);
    }
    @Test void CanonicalDigestIncludesEveryObservationFieldAndIgnoresMapInsertionOrder() {
        var a = new LinkedHashMap<String, Object>(); a.put("x", 1); a.put("y", -0.0);
        var b = new LinkedHashMap<String, Object>(); b.put("y", -0.0); b.put("x", 1);
        assertEquals(PhysicalAgentSupplyTrainingV4.fingerprint(a), PhysicalAgentSupplyTrainingV4.fingerprint(b));
        var view = view(); String original = PhysicalAgentSupplyTrainingV4.fingerprint(view);
        var changed = new Observation(view.token(), view.residentId(), view.tick(), view.nextSequence(), view.position(), view.needs(), Map.of("minecraft:apple", 1), view.blocks(), view.activeTask(),
                view.feedback(), view.memory(), view.equipment(), view.localPeople(), view.localEvents(), view.spatialMemory());
        assertNotEquals(original, PhysicalAgentSupplyTrainingV4.fingerprint(changed));
        @SuppressWarnings("unchecked") var decoded = (Map<String, Object>) PhysicalAgentSupplyTrainingV4.canonical(view);
        assertEquals(15, decoded.size()); assertTrue(decoded.containsKey("memory")); assertTrue(decoded.containsKey("localEvents")); assertTrue(decoded.containsKey("spatialMemory"));
    }
}
