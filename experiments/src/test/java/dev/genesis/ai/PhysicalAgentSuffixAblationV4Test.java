package dev.genesis.ai;

import dev.genesis.core.agent.*;
import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Metadata, privacy and vocabulary checks only. No world or cohort is constructed. */
class PhysicalAgentSuffixAblationV4Test {
    @Test void onlyThePreviouslyExposedTrainAndDevelopmentDomainsAreConfigurable() {
        var c = PhysicalAgentSuffixAblationV4.Config.defaults();
        assertEquals(7_100_001L, PhysicalAgentSuffixAblationV4.TRAIN_SEED); assertEquals(7_900_001L, PhysicalAgentSuffixAblationV4.DEVELOPMENT_SEED);
        assertEquals(12960, c.rounds() * c.trainSeeds() * 3 * c.decisionsPerEpisode());
        assertEquals(18720, (c.rounds() * c.trainSeeds() * 3 + 4 * c.developmentSeeds() * 3) * c.decisionsPerEpisode());
        assertEquals(18720, PhysicalAgentSuffixAblationV4.MAX_ACTIONS); assertEquals(96L * 1024 * 1024, PhysicalAgentSuffixAblationV4.MAX_OUTPUT_BYTES);
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentSuffixAblationV4.Config(3, 6, 3, 2400, 180));
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentSuffixAblationV4.Config(3, 6, 2, 2410, 180));
    }
    @Test void helpAndFreshSeedOptionsCannotStartWorlds() throws Exception {
        var bytes = new ByteArrayOutputStream(); var output = new PrintStream(bytes);
        assertEquals(0, PhysicalAgentSuffixAblationV4.run(new String[]{"--help"}, output)); assertTrue(bytes.toString().contains("reused cohorts only"));
        for (String flag : List.of("--test-seeds", "--validation-seeds", "--development-seed", "--train-seed", "--test-start", "--ticks", "--steps"))
            assertThrows(IllegalArgumentException.class, () -> PhysicalAgentSuffixAblationV4.run(new String[]{flag, "1"}, output));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentSuffixAblationV4.requireEnvironment(Map.of("--world-revision", "different")));
    }
    @Test void pinnedOriginalAndZeroShotAreFixedArtifactsRatherThanSelectedAfterEvaluation() {
        assertEquals("3e6add894a82cff6d42935986199eb142ae0b0215e10bf8983a111d8ed3788a5", PhysicalAgentSuffixAblationV4.ORIGINAL_SHA256);
        assertEquals("60822a46b001bb936efaaa6f9c569c0ad01f7a79cb7d2f4dce2c00170ae9a451", PhysicalAgentSuffixAblationV4.ZERO_SHOT_SHA256);
        assertEquals(PhysicalAgentSupplyTrainingV4.PRIOR_SHA256, PhysicalAgentSuffixAblationV4.PRIOR_SHA256);
        assertEquals(PhysicalAgentSupplyTrainingV4.WORLD_REVISION, PhysicalAgentSuffixAblationV4.WORLD_REVISION);
    }
    @Test void criticAndFixtureVocabularyRemainIdenticalAtLowHunger() {
        var view = new Observation("unit", "resident", 0, 1, new Position(0, 1, 0), new Needs(0, 25, 20, 100),
                Map.of("minecraft:sweet_berries", 1, "minecraft:wheat_seeds", 1), List.of(new SeenBlock(new Position(1, 0, 0), "minecraft:grass_block"),
                        new SeenBlock(new Position(1, 1, 0), "minecraft:air"), new SeenBlock(new Position(-1, 1, 0), "minecraft:barrel")), "",
                new Feedback("AGENT", 0, "NONE", ""), AgentExperience.empty("resident"), AgentEquipment.observed(Map.of("minecraft:wooden_hoe", 59)), List.of(), List.of(), AgentSpatialMemory.empty("resident", 0));
        var model = CandidatePolicyV4.fromWeights(new double[320]);
        var original = PhysicalAgentSupplyTrainingV4.choices(model, view); var ablation = PhysicalAgentSuffixAblationV4.choices(model, view);
        assertEquals(original.intents(), ablation.intents()); assertEquals(original.masked(), ablation.masked()); assertEquals(original.greedy(), ablation.greedy());
        assertArrayEquals(PhysicalAgentSupplyTrainingV4.stateFeatures(view), PhysicalAgentSuffixAblationV4.stateFeatures(view));
        assertTrue(ablation.intents().stream().anyMatch(action -> action.kind() == Kind.EAT_CARRIED));
        assertTrue(ablation.intents().stream().noneMatch(action -> action.kind() == Kind.TILL || action.kind() == Kind.PLACE));
    }
}
