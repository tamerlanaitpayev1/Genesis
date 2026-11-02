package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Artificial weights/synthetic observations only; these tests are not training or survival evidence. */
class CandidatePolicyV5Test {
    private static final Position HOME = new Position(0, 64, 0), ORE = new Position(1, 63, 0);
    private static Observation view(List<SeenBlock> cells) {
        return new Observation("lease", "r", 100, 1, HOME, new Needs(45, 35, 15, 100),
                Map.of("minecraft:sweet_berries", 1), cells, "IDLE", new Feedback("AGENT", 0, "NONE", ""),
                AgentExperience.empty("r"), AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 59)),
                List.of(), List.of(), AgentSpatialMemory.empty("r", 0));
    }
    private static List<SeenBlock> ground(String status) {
        var cells = new ArrayList<>(AgentSensorV3.targets(HOME).stream()
                .map(p -> new SeenBlock(p, p.y() < HOME.y() ? "minecraft:dirt" : "minecraft:air")).toList());
        cells.removeIf(c -> c.position().equals(ORE));
        cells.add(new SeenBlock(ORE, "minecraft:coal_ore", status == null ? Map.of() : Map.of(AgentMiningAvailability.PROPERTY, status)));
        return cells;
    }
    @Test void onlyExplicitUnavailableMiningIsRemovedAndEveryRetainedChoiceKeepsItsOrder() {
        var observation = view(ground("unavailable")); var before = CandidatePolicyV4.candidates(observation);
        var ore = before.stream().filter(a -> a.kind() == Kind.HARVEST && ORE.equals(a.target())).findFirst().orElseThrow();
        var after = CandidatePolicyV5.candidates(observation);
        assertEquals(before.stream().filter(a -> !a.equals(ore)).toList(), after);
        assertTrue(after.stream().anyMatch(a -> a.kind() == Kind.MOVE));
        assertTrue(after.stream().anyMatch(a -> a.kind() == Kind.EAT_CARRIED));
        assertTrue(after.stream().anyMatch(a -> a.kind() == Kind.WAIT));
        for (String status : Arrays.asList(null, "unknown", "future", "available")) {
            var unknown = view(ground(status)); assertEquals(CandidatePolicyV4.candidates(unknown), CandidatePolicyV5.candidates(unknown));
        }
    }
    @Test void nonMineralHarvestIsNotRemovedByAForeignUnavailableMarkerAndNoMoveIsPrescribed() {
        var cells = new ArrayList<>(ground("unavailable"));
        var tree = new Position(-1, 64, 0); cells.removeIf(c -> c.position().equals(tree));
        cells.add(new SeenBlock(tree, "minecraft:oak_log", Map.of(AgentMiningAvailability.PROPERTY, "unavailable")));
        var observation = view(cells);
        assertTrue(CandidatePolicyV5.candidates(observation).stream().anyMatch(a -> a.kind() == Kind.HARVEST && tree.equals(a.target())));
        var zero = CandidatePolicyV5.fromWeights(new double[320]);
        assertEquals(Kind.WAIT, zero.decide(observation).intent().kind());
        var unequipped = new Observation("lease", "r", 100, 1, HOME, observation.needs(),
                Map.of("minecraft:wooden_pickaxe", 1), ground("unavailable"), "IDLE", observation.feedback(),
                observation.memory(), AgentEquipment.observed(Map.of()), List.of(), List.of(), observation.spatialMemory());
        assertTrue(CandidatePolicyV5.candidates(unequipped).stream().anyMatch(a -> a.kind() == Kind.EQUIP
                && a.resourceId().equals("minecraft:wooden_pickaxe")));
    }
    @Test void exactV4FeaturesWeightsScoresAndFrozenEncodingAreRetained() {
        var weights = new double[320]; for (int i = 0; i < weights.length; i++) weights[i] = (i % 7 - 3) * .01;
        var old = CandidatePolicyV4.fromWeights(weights); var encoded = old.encode(); var hash = old.sha256();
        var model = CandidatePolicyV5.fromWeights(weights); var observation = view(ground("unavailable"));
        assertEquals(CandidatePolicyV4.FEATURES, CandidatePolicyV5.FEATURES);
        for (var action : CandidatePolicyV5.candidates(observation)) {
            assertArrayEquals(CandidatePolicyV4.features(observation, action), CandidatePolicyV5.features(observation, action));
            assertEquals(old.score(CandidatePolicyV4.features(observation, action)), model.score(CandidatePolicyV5.features(observation, action)));
        }
        assertEquals(encoded, old.encode()); assertEquals(hash, old.sha256()); assertNotEquals(hash, model.sha256());
        assertArrayEquals(old.weights(), model.weights()); var copy = model.weights(); copy[0] = 99; assertNotEquals(99, model.weights()[0]);
        assertEquals(model.decide(observation), model.decide(observation, new SelectionDiagnostic.Capture()));
    }
    @Test void explicitCanonicalFamilyRejectsChangedDefinitionsCrossVersionAndMalformedWeights() {
        var model = CandidatePolicyV5.fromWeights(new double[320]);
        assertEquals(model.encode(), CandidatePolicyV5.decode(model.encode()).encode());
        assertEquals(5, AgentPolicy.decode(model.encode()).version());
        assertEquals(model.sha256(), AgentPolicy.decode(model.encode()).sha256());
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.decode(model.encode()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV5.decode(CandidatePolicyV4.fromWeights(new double[320]).encode()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV5.decode(model.encode().replace(CandidatePolicyV5.SENSOR_CONTRACT, "hidden-map")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV5.decode(model.encode().replace(CandidatePolicyV5.CATALOG_SHA256, "0".repeat(64))));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV5.decode(model.encode().replaceFirst("0x0.0p0", "0.0")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV5.fromWeights(new double[256]));
        var bad = new double[320]; bad[319] = Double.NaN;
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV5.fromWeights(bad));
    }
    @Test void privateLearningExplicitlyRejectsV5WhileV4StateAndCompatibilityStayIntact() {
        var old = CandidatePolicyV4.fromWeights(new double[320]); var adapter = new PersonalPolicyAdapter(old);
        var state = adapter.fresh("r", 0); var hash = state.sha256();
        var model = CandidatePolicyV5.fromWeights(old.weights());
        var failure = assertThrows(IllegalArgumentException.class, () -> new PersonalPolicyAdapter(model));
        assertTrue(failure.getMessage().contains("V5 private learning is not supported"));
        assertTrue(PersonalLearning.compatible(state.contract())); assertEquals(hash, state.sha256());
        var claimed = new PersonalLearning.Contract(5, model.sha256(), state.contract().featureHash(), 320, PersonalLearning.RULE_HASH);
        assertFalse(PersonalLearning.compatible(claimed));
    }
    @Test void deadOrInterruptedViewCannotSelectAndForeignTokenCannotProduceFeatures() {
        var view = view(ground("unknown")); var model = CandidatePolicyV5.fromWeights(new double[320]);
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV5.features(view, new Intent("other", 1, Kind.WAIT, null)));
        var dead = new Observation(view.token(), "r", 100, 1, HOME, view.needs(), view.cargo(), view.blocks(), "IDLE", view.feedback(),
                view.memory(), view.equipment(), List.of(), List.of(), AgentSpatialMemory.terminate(view.spatialMemory()));
        assertThrows(IllegalArgumentException.class, () -> model.decide(dead));
        try { Thread.currentThread().interrupt(); assertThrows(CancellationException.class, () -> model.decide(view)); }
        finally { Thread.interrupted(); }
    }
}
