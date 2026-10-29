package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Pure DTO/recording tests; these are not evidence of native equipping, mining or witnessing. */
class AgentCapabilitiesTest {
    private static final Position HOME = new Position(0, 64, 0);
    private static final Needs NEEDS = new Needs(20, 30, 40, 100);
    private static final Feedback NONE = new Feedback("AGENT", 0, "NONE", "");

    private static Observation observe(AgentEquipment.Snapshot equipment, List<AgentPerception.SeenPerson> people,
                                       List<AgentPerception.LocalEvent> events) {
        return new Observation("lease", "r", 30, 1, HOME, NEEDS, Map.of("minecraft:wooden_pickaxe", 1), List.of(),
                "IDLE", NONE, AgentExperience.empty("r"), equipment, people, events);
    }

    @Test void equipmentDistinguishesUnknownFromKnownEmptyAndRetainsExactDurability() {
        assertNotEquals(AgentEquipment.unknown(), AgentEquipment.observed(Map.of()));
        assertFalse(AgentEquipment.unknown().known());
        var values = new HashMap<String, Integer>();
        values.put("minecraft:wooden_pickaxe", 7); values.put("minecraft:iron_axe", 250);
        var equipment = AgentEquipment.observed(values);
        values.clear();
        assertEquals(Map.of("minecraft:wooden_pickaxe", 7, "minecraft:iron_axe", 250), equipment.remainingUses());
        assertThrows(UnsupportedOperationException.class, () -> equipment.remainingUses().clear());
        assertThrows(IllegalArgumentException.class, () -> AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 60)));
        assertThrows(IllegalArgumentException.class, () -> AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 0)));
        assertThrows(IllegalArgumentException.class, () -> AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 1, "minecraft:iron_pickaxe", 250)));
        assertThrows(IllegalArgumentException.class, () -> AgentEquipment.observed(Map.of("minecraft:diamond_pickaxe", 10)));
        assertThrows(IllegalArgumentException.class, () -> new AgentEquipment.Snapshot(false, Map.of("minecraft:wooden_pickaxe", 1)));
    }

    @Test void equipIsAnExplicitSingleOwnToolRequestAndDoesNotMutateOrCreateInventory() {
        Observation view = observe(AgentEquipment.observed(Map.of()), List.of(), List.of());
        Intent request = new Intent(view.token(), 1, Kind.EQUIP, null, "minecraft:wooden_pickaxe", 1);
        assertEquals(Kind.EQUIP, request.kind());
        assertEquals(Map.of("minecraft:wooden_pickaxe", 1), view.cargo());
        assertTrue(view.equipment().remainingUses().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new Intent("lease", 1, Kind.EQUIP, HOME, "minecraft:wooden_pickaxe", 1));
        assertThrows(IllegalArgumentException.class, () -> new Intent("lease", 1, Kind.EQUIP, null, "minecraft:wooden_pickaxe", 2));
        assertThrows(IllegalArgumentException.class, () -> new Intent("lease", 1, Kind.EQUIP, null, "minecraft:oak_log", 1));
    }

    @Test void legacyConstructorsDoNotFabricateEquipmentOrPerceptionHistory() {
        Observation old = new Observation("lease", "r", 0, 1, HOME, NEEDS, Map.of(), List.of(), "IDLE");
        assertFalse(old.equipment().known()); assertTrue(old.localPeople().isEmpty()); assertTrue(old.localEvents().isEmpty());
        var body = new AgentExperience.Body(0, HOME, NEEDS, Map.of());
        var scene = new AgentExperience.Scene(body, List.of(), 0);
        assertFalse(body.equipment().known());
        assertEquals(0, scene.observedPeopleCount()); assertEquals(0, scene.observedEventCount());
        assertTrue(scene.localPeople().isEmpty()); assertTrue(scene.localEvents().isEmpty());
    }

    @Test void witnessSequenceCountsOnlyThatWitnessAndRetainsABoundedImmutableRing() {
        var a = AgentPerception.empty("a");
        var b = AgentPerception.empty("b");
        for (int i = 0; i < 20; i++) a = AgentPerception.remember(a, i, AgentPerception.EventKind.INJURY, HOME, "resident:victim", "");
        assertEquals(16, a.events().size()); assertEquals(5, a.events().getFirst().sequence());
        assertEquals(20, a.events().getLast().sequence()); assertEquals(21, a.nextSequence());
        var bAfter = AgentPerception.remember(b, 20, AgentPerception.EventKind.DEATH, HOME, "resident:victim", "");
        assertEquals(1, bAfter.events().getFirst().sequence()); assertEquals("b", bAfter.events().getFirst().witnessId());
        assertEquals("", bAfter.events().getFirst().actorId());
        assertTrue(b.events().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> bAfter.events().clear());
        assertThrows(IllegalArgumentException.class, () -> AgentPerception.remember(bAfter, 19, AgentPerception.EventKind.INJURY, HOME, "resident:victim", ""));
    }

    @Test void exactBoundedPersonIdentitiesExcludeMalformedUuidAndDuplicateBodies() {
        String player = "player:123e4567-e89b-12d3-a456-426614174000";
        var person = new AgentPerception.SeenPerson(player, "minecraft:player", HOME, true, false);
        assertEquals(player, person.id());
        assertThrows(IllegalArgumentException.class, () -> new AgentPerception.SeenPerson("player:1-1-1-1-1", "minecraft:player", HOME, false, false));
        assertThrows(IllegalArgumentException.class, () -> new AgentPerception.SeenPerson("mob:123E4567-E89B-12D3-A456-426614174000", "minecraft:zombie", HOME, false, false));
        assertThrows(IllegalArgumentException.class, () -> new AgentPerception.SeenPerson("resident:", "minecraft:villager", HOME, false, false));
        assertThrows(IllegalArgumentException.class, () -> AgentPerception.people(List.of(person, person)));
        var tooMany = new ArrayList<AgentPerception.SeenPerson>();
        for (int i = 0; i < 17; i++) tooMany.add(new AgentPerception.SeenPerson("resident:r" + i, "minecraft:villager", HOME, false, false));
        assertThrows(IllegalArgumentException.class, () -> AgentPerception.people(tooMany));
    }

    @Test void aViewRejectsAnotherWitnessFutureEventsAndGappedGlobalCounters() {
        var foreign = new AgentPerception.LocalEvent("someone-else", 1, 20, AgentPerception.EventKind.DEATH, HOME, "resident:v", "");
        var future = new AgentPerception.LocalEvent("r", 1, 31, AgentPerception.EventKind.DEATH, HOME, "resident:v", "");
        var first = new AgentPerception.LocalEvent("r", 1, 20, AgentPerception.EventKind.INJURY, HOME, "resident:v", "");
        var gapped = new AgentPerception.LocalEvent("r", 4, 21, AgentPerception.EventKind.DEATH, HOME, "resident:v", "");
        assertThrows(IllegalArgumentException.class, () -> observe(AgentEquipment.unknown(), List.of(), List.of(foreign)));
        assertThrows(IllegalArgumentException.class, () -> observe(AgentEquipment.unknown(), List.of(), List.of(future)));
        assertThrows(IllegalArgumentException.class, () -> observe(AgentEquipment.unknown(), List.of(), List.of(first, gapped)));
        assertThrows(IllegalArgumentException.class, () -> new AgentPerception.WitnessMemory("r", 5, List.of(gapped)));
    }

    @Test void acceptedExperienceRetainsOwnEquipmentAndExplicitlyTruncatesPerceivedContext() {
        var people = new ArrayList<AgentPerception.SeenPerson>();
        var witness = AgentPerception.empty("r");
        for (int i = 0; i < 16; i++) {
            people.add(new AgentPerception.SeenPerson("resident:other" + i, "minecraft:villager", new Position(i, 64, 1), i % 2 == 0, false));
            witness = AgentPerception.remember(witness, i, AgentPerception.EventKind.INJURY, HOME, "resident:other" + i, "");
        }
        var equipment = AgentEquipment.observed(Map.of("minecraft:wooden_axe", 12));
        Observation view = observe(equipment, people, witness.events());
        Intent intent = new Intent(view.token(), 1, Kind.EQUIP, null, "minecraft:wooden_pickaxe", 1);
        var accepted = new AgentExperience.Body(31, HOME, NEEDS, view.cargo(), equipment);
        var memory = AgentExperience.begin(view.memory(), view, intent, "capabilities-fixture", accepted);
        var scene = memory.episodes().getFirst().before();
        assertEquals(equipment, scene.body().equipment());
        assertEquals(16, scene.observedPeopleCount()); assertEquals(16, scene.observedEventCount());
        assertEquals(view.localPeople().subList(0, 4), scene.localPeople());
        assertEquals(view.localEvents().subList(12, 16), scene.localEvents());
        people.clear();
        assertEquals(4, scene.localPeople().size()); assertEquals(4, scene.localEvents().size());
        var afterEquipment = AgentEquipment.observed(Map.of("minecraft:wooden_axe", 12, "minecraft:wooden_pickaxe", 59));
        memory = AgentExperience.finish(memory, 1, new AgentExperience.Body(32, HOME, NEEDS, Map.of(), afterEquipment), "COMPLETED");
        var episode = memory.episodes().getFirst();
        assertEquals(1, episode.accepted().cargo().get("minecraft:wooden_pickaxe"));
        assertEquals(59, episode.after().equipment().remainingUses().get("minecraft:wooden_pickaxe"));
        assertTrue(episode.after().cargo().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> scene.localEvents().clear());
    }

    @Test void enclosingMemoryRejectsAHiddenForeignWitnessEvenIfTheSceneIsWellShaped() {
        var body = new AgentExperience.Body(10, HOME, NEEDS, Map.of());
        var foreign = new AgentPerception.LocalEvent("someone-else", 1, 1, AgentPerception.EventKind.DEATH, HOME, "resident:v", "");
        var scene = new AgentExperience.Scene(body, List.of(), 0, List.of(), 0, List.of(foreign), 1);
        var episode = new AgentExperience.Episode(1, "fixture", scene,
                new AgentExperience.Action(Kind.WAIT, null, "", 0), body, null, "ACCEPTED");
        assertThrows(IllegalArgumentException.class, () -> new AgentExperience.State("r", List.of(episode)));
    }
}
