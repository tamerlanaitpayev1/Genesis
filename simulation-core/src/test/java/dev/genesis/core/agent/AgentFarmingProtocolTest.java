package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentFarmingProtocolTest {
    private static final Position SOIL = new Position(2, 63, 0), AIR = new Position(2, 64, 0), HOME = new Position(0, 64, 0);
    private static final Needs NEEDS = new Needs(10, 10, 10, 100);

    @Test void tillIsAnUnparameterizedSoilTargetWithoutChangingFrozenPolicyVocabularies() {
        assertDoesNotThrow(() -> new Intent("t", 1, Kind.TILL, SOIL));
        assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.TILL, null));
        assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.TILL, SOIL, "minecraft:wooden_hoe", 0));
        assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.TILL, SOIL, "", 1));
        var view = observation(List.of(new SeenBlock(SOIL, "minecraft:dirt"), new SeenBlock(AIR, "minecraft:air")));
        assertTrue(CandidatePolicy.candidates(view).stream().noneMatch(action -> action.kind() == Kind.TILL));
        assertTrue(CandidatePolicyV2.candidates(view).stream().noneMatch(action -> action.kind() == Kind.TILL));
        assertEquals(115, CandidatePolicy.FEATURES.size()); assertEquals(243, CandidatePolicyV2.FEATURES.size());
    }

    @Test void newFarmingScenesRetainTheActualPairedCellBeforeOtherContext() {
        for (boolean till : List.of(true, false)) {
            var cells = new ArrayList<SeenBlock>();
            for (int x = 10; x < 72; x++) cells.add(new SeenBlock(new Position(x, 64, 0), "minecraft:air"));
            cells.add(new SeenBlock(SOIL, till ? "minecraft:dirt" : "minecraft:farmland")); cells.add(new SeenBlock(AIR, "minecraft:air"));
            var view = observation(cells);
            var action = till ? new Intent(view.token(), 1, Kind.TILL, SOIL)
                    : new Intent(view.token(), 1, Kind.PLACE, AIR, "minecraft:wheat_seeds", 1);
            var memory = AgentExperience.begin(AgentExperience.empty("resident-1"), view, action, "test:farming",
                    new AgentExperience.Body(0, HOME, NEEDS, Map.of()));
            var scene = memory.episodes().getFirst().before();
            assertEquals(64, scene.observedBlockCount()); assertEquals(8, scene.blocks().size());
            assertEquals(till ? SOIL : AIR, scene.blocks().get(0).position());
            assertEquals(till ? AIR : SOIL, scene.blocks().get(1).position());
        }
    }

    @Test void aSelectedPlantCellDoesNotInventAnUnobservedSupportBlock() {
        var view = observation(List.of(new SeenBlock(AIR, "minecraft:air")));
        for (String item : List.of("minecraft:wheat_seeds", "minecraft:sweet_berries", "minecraft:oak_sapling"))
            assertThrows(IllegalArgumentException.class, () -> AgentExperience.begin(AgentExperience.empty("resident-1"), view,
                    new Intent(view.token(), 1, Kind.PLACE, AIR, item, 1), "test:farming", new AgentExperience.Body(0, HOME, NEEDS, Map.of())));
    }

    private static Observation observation(List<SeenBlock> cells) {
        return new Observation("farming-token", "resident-1", 0, 1, HOME, NEEDS, Map.of(), cells, "IDLE");
    }
}
