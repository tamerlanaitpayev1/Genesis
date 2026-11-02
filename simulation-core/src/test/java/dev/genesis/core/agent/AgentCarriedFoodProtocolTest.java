package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentCarriedFoodProtocolTest {
    @Test void explicitOwnFoodHasNoContainerAndRecordsTheSelectedItem() {
        for (String food : AgentFood.items()) {
            var intent = new Intent("own-food", 1, Kind.EAT_CARRIED, null, food, 1);
            var body = new AgentExperience.Body(0, new Position(0, 64, 0), new Needs(70, 10, 5, 100), Map.of(food, 2));
            var view = new Observation("own-food", "resident-1", 0, 1, body.position(), body.needs(), body.cargo(), List.of(), "IDLE");
            var memory = AgentExperience.begin(AgentExperience.empty("resident-1"), view, intent, "test-carried-food", body);
            assertEquals(food, memory.episodes().getFirst().action().resourceId());
            assertNull(memory.episodes().getFirst().action().target());
            assertEquals(1, memory.episodes().getFirst().action().count());
        }
    }
    @Test void ParametersCannotTurnFoodIntoRemoteConsumptionOrAnArbitraryItemSink() {
        for (String item : List.of("", "minecraft:coal", "minecraft:wheat_seeds", "minecraft:wheat"))
            assertThrows(IllegalArgumentException.class, () -> new Intent("own-food", 1, Kind.EAT_CARRIED, null, item, 1));
        for (int count : new int[]{0, 2, 64})
            assertThrows(IllegalArgumentException.class, () -> new Intent("own-food", 1, Kind.EAT_CARRIED, null, "minecraft:bread", count));
        assertThrows(IllegalArgumentException.class, () -> new Intent("own-food", 1, Kind.EAT_CARRIED, new Position(0, 64, 0), "minecraft:bread", 1));
    }
    @Test void ExistingContainerEatAndFrozenPoliciesRetainTheirVocabulary() {
        var barrel = new Position(1, 64, 0);
        assertDoesNotThrow(() -> new Intent("old-eat", 1, Kind.EAT, barrel));
        assertThrows(IllegalArgumentException.class, () -> new Intent("old-eat", 1, Kind.EAT, null));
        assertThrows(IllegalArgumentException.class, () -> new Intent("old-eat", 1, Kind.EAT, barrel, "minecraft:bread", 1));
        var view = new Observation("old-eat", "resident-1", 0, 1, new Position(0, 64, 0), new Needs(70, 10, 5, 100),
                Map.of("minecraft:bread", 1), List.of(new SeenBlock(barrel, "minecraft:barrel")), "IDLE");
        for (var choices : List.of(CandidatePolicy.candidates(view), CandidatePolicyV2.candidates(view), CandidatePolicyV3.candidates(view)))
            assertTrue(choices.stream().noneMatch(intent -> intent.kind() == Kind.EAT_CARRIED));
        assertEquals(50, AgentFood.hungerReduction("minecraft:bread"));
        assertEquals(35, AgentFood.hungerReduction("minecraft:apple"));
        assertEquals(35, AgentFood.hungerReduction("minecraft:sweet_berries"));
    }
}
