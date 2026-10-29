package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentContainerAccessTest {
    private static final Position HOME = new Position(0, 64, 0);
    private static final Position OWN = new Position(2, 64, 0), FOREIGN = new Position(-1, 64, 0);

    private static SeenBlock barrel(Position point) {
        return new SeenBlock(point, "minecraft:barrel", Map.of("facing", "north", "open", "false"));
    }
    private static Observation view(List<SeenBlock> blocks) {
        return new Observation("container-test", "r", 0, 1, HOME, new Needs(80, 20, 15, 100),
                Map.of("minecraft:coal", 1, "minecraft:oak_planks", 1), blocks, "IDLE",
                new Feedback("AGENT", 0, "NONE", ""), AgentExperience.empty("r"), AgentEquipment.observed(Map.of()));
    }
    private static boolean inventoryUse(Intent intent) {
        return intent.kind() == Kind.EAT || intent.kind() == Kind.DEPOSIT || intent.kind() == Kind.WITHDRAW;
    }

    @Test void decorationPreservesCellsNativePropertiesAndInputsWithoutRevealingAnUnseenStockpile() {
        var foreign = barrel(FOREIGN);
        var ordinary = new SeenBlock(new Position(0, 63, 0), "minecraft:dirt");
        var before = List.of(foreign, ordinary, barrel(OWN));
        var annotated = AgentContainerAccess.decorate(before, OWN);
        assertEquals(before.stream().map(SeenBlock::position).toList(), annotated.stream().map(SeenBlock::position).toList());
        assertEquals(before.stream().map(SeenBlock::blockId).toList(), annotated.stream().map(SeenBlock::blockId).toList());
        assertEquals(AgentContainerAccess.UNAVAILABLE, annotated.getFirst().properties().get(AgentContainerAccess.PROPERTY));
        assertEquals(AgentContainerAccess.AVAILABLE, annotated.getLast().properties().get(AgentContainerAccess.PROPERTY));
        for (int index : List.of(0, 2)) {
            assertEquals(3, annotated.get(index).properties().size());
            assertEquals("north", annotated.get(index).properties().get("facing"));
            assertEquals("false", annotated.get(index).properties().get("open"));
            assertEquals(2, before.get(index).properties().size());
        }
        assertSame(ordinary, annotated.get(1));
        assertThrows(UnsupportedOperationException.class, () -> annotated.clear());
        assertThrows(UnsupportedOperationException.class, () -> annotated.getFirst().properties().clear());
        var onlyForeign = AgentContainerAccess.decorate(List.of(foreign), OWN);
        assertEquals(List.of(FOREIGN), onlyForeign.stream().map(SeenBlock::position).toList());
        assertEquals(List.of(), AgentContainerAccess.decorate(List.of(), OWN));
        assertEquals(annotated, AgentContainerAccess.decorate(annotated, OWN));
        var relocated = AgentContainerAccess.decorate(annotated, FOREIGN);
        assertFalse(AgentContainerAccess.unavailable(relocated.getFirst()));
        assertTrue(AgentContainerAccess.unavailable(relocated.getLast()));
    }

    @Test void strictExistingBoundsRemainEnforcedWithoutDroppingNativeProperties() {
        var tooMany = new ArrayList<SeenBlock>();
        for (int i = 0; i <= MAX_BLOCKS; i++) tooMany.add(barrel(new Position(i, 64, 0)));
        assertThrows(IllegalArgumentException.class, () -> AgentContainerAccess.decorate(tooMany, OWN));
        assertThrows(IllegalArgumentException.class, () -> AgentContainerAccess.decorate(null, OWN));
        assertThrows(IllegalArgumentException.class, () -> AgentContainerAccess.decorate(List.of(), null));
        var nullCell = new ArrayList<SeenBlock>(); nullCell.add(null);
        assertThrows(IllegalArgumentException.class, () -> AgentContainerAccess.decorate(nullCell, OWN));
        var properties = new LinkedHashMap<String, String>();
        for (int i = 0; i < MAX_BLOCK_PROPERTIES; i++) properties.put("native_" + i, "value");
        var full = new SeenBlock(OWN, "minecraft:barrel", properties);
        assertThrows(IllegalArgumentException.class, () -> AgentContainerAccess.decorate(List.of(full), OWN));
        assertEquals(MAX_BLOCK_PROPERTIES, full.properties().size());
        var ordinary = new SeenBlock(OWN, "minecraft:stone", properties);
        assertSame(ordinary, AgentContainerAccess.decorate(List.of(ordinary), OWN).getFirst());
    }

    @Test void twoBarrelsMaskOnlyExplicitlyUnavailableInventoryActionsAndDoNotForceDelivery() {
        var blocks = AgentContainerAccess.decorate(List.of(barrel(FOREIGN), barrel(OWN)), OWN);
        var observation = view(blocks);
        var old = CandidatePolicy.candidates(observation);
        assertTrue(old.stream().anyMatch(action -> inventoryUse(action) && FOREIGN.equals(action.target())));
        var candidates = CandidatePolicyV2.candidates(observation);
        assertTrue(candidates.stream().noneMatch(action -> inventoryUse(action) && FOREIGN.equals(action.target())));
        for (Kind kind : List.of(Kind.EAT, Kind.DEPOSIT, Kind.WITHDRAW))
            assertTrue(candidates.stream().anyMatch(action -> action.kind() == kind && OWN.equals(action.target())));
        assertEquals(old.stream().filter(action -> !inventoryUse(action)).toList(),
                candidates.stream().filter(action -> !inventoryUse(action)).toList());
        assertEquals(observation, view(blocks));
        assertEquals(Kind.WAIT, CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]).decide(observation).intent().kind());
        assertTrue(candidates.size() <= CandidatePolicyV2.MAX_CANDIDATES);
        for (Intent action : candidates) for (double feature : CandidatePolicyV2.features(observation, action))
            assertTrue(Double.isFinite(feature) && Math.abs(feature) <= 1);
    }

    @Test void missingUnknownAndNonBarrelMarkersDoNotInventAnAccessRestriction() {
        for (Map<String, String> properties : List.of(Map.<String, String>of(),
                Map.of(AgentContainerAccess.PROPERTY, "unknown"), Map.of(AgentContainerAccess.PROPERTY, "UNAVAILABLE"))) {
            var observation = view(List.of(new SeenBlock(OWN, "minecraft:barrel", properties)));
            assertEquals(CandidatePolicy.candidates(observation), CandidatePolicyV2.candidates(observation));
        }
        var water = new SeenBlock(OWN, "minecraft:water", Map.of(AgentContainerAccess.PROPERTY, AgentContainerAccess.UNAVAILABLE));
        assertFalse(AgentContainerAccess.unavailable(water));
        assertTrue(CandidatePolicyV2.candidates(view(List.of(water))).stream().anyMatch(action -> action.kind() == Kind.DRINK));
        assertFalse(AgentContainerAccess.unavailable(null));
    }

    @Test void moreThanSixteenForeignBarrelsCannotCrowdTheAvailableLateBarrelOutOfTheContainerBudget() {
        var blocks = new ArrayList<SeenBlock>();
        for (int i = 0; i < 20; i++) blocks.add(barrel(new Position(i - 20, 64, 0)));
        blocks.add(barrel(OWN));
        var annotated = AgentContainerAccess.decorate(blocks, OWN);
        var observation = view(annotated);
        var before = view(annotated);
        assertTrue(CandidatePolicy.candidates(observation).stream().noneMatch(action -> inventoryUse(action) && OWN.equals(action.target())));
        var candidates = CandidatePolicyV2.candidates(observation);
        for (Kind kind : List.of(Kind.EAT, Kind.DEPOSIT, Kind.WITHDRAW))
            assertTrue(candidates.stream().anyMatch(action -> action.kind() == kind && OWN.equals(action.target())));
        assertTrue(candidates.stream().filter(AgentContainerAccessTest::inventoryUse).allMatch(action -> OWN.equals(action.target())));
        assertEquals(before, observation);
        assertEquals(21, observation.blocks().size());
        assertTrue(candidates.size() <= CandidatePolicyV2.MAX_CANDIDATES);
        var reversed = new ArrayList<>(annotated); java.util.Collections.reverse(reversed);
        assertEquals(candidates, CandidatePolicyV2.candidates(view(reversed)));
    }

    @Test void inaccessibleBarrelStillSupportsOtherPhysicalCandidatesAboveIt() {
        var feet = new Position(FOREIGN.x(), FOREIGN.y() + 1, FOREIGN.z());
        var head = new Position(feet.x(), feet.y() + 1, feet.z());
        var observation = view(AgentContainerAccess.decorate(List.of(barrel(FOREIGN), barrel(OWN),
                new SeenBlock(feet, "minecraft:air"), new SeenBlock(head, "minecraft:air")), OWN));
        var candidates = CandidatePolicyV2.candidates(observation);
        for (Kind kind : List.of(Kind.MOVE, Kind.PLACE))
            assertTrue(candidates.stream().anyMatch(action -> action.kind() == kind && feet.equals(action.target())));
        assertEquals(CandidatePolicy.candidates(observation).stream().filter(action -> !inventoryUse(action)).toList(),
                candidates.stream().filter(action -> !inventoryUse(action)).toList());
    }

    @Test void newSensorHeaderRejectsAnUnannotatedV2ArtifactAndLeavesV1Untouched() {
        var model = CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]);
        assertTrue(CandidatePolicyV2.SENSOR_CONTRACT.contains("barrel-access-v1"));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV2.decode(
                model.encode().replace(CandidatePolicyV2.SENSOR_CONTRACT, CandidatePolicy.SENSOR_CONTRACT)));
        var v1 = CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        assertEquals(v1.encode(), CandidatePolicy.decode(v1.encode()).encode());
        assertEquals(model.encode(), CandidatePolicyV2.decode(model.encode()).encode());
    }
}
