package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.social.PersonalMemory;
import dev.genesis.core.social.RelationshipGraph;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LiveAdultAidTest {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final List<String> IDS = List.of("resident-1", "resident-2", "resident-3");

    @Test void urgentVisibleAdultCanReceiveVoluntaryHelpWithoutAnAssignedPersonality() {
        var state = founders();
        var decision = evaluate(state, healthy(), needy(8, 100, 95, 10), true, false, false, true, 0);
        assertTrue(decision.accepted());
        assertEquals(LiveAdultAid.Reason.REQUEST_ACCEPTED, decision.reason());
        assertTrue(decision.urgency() > decision.willingness());
        assertTrue(state.person(IDS.getFirst()).memory().entries().isEmpty(), "Evaluating creates no social event");
        assertEquals(decision, evaluate(state, healthy(), needy(8, 100, 95, 10), true, false, false, true, 0));
    }

    @Test void UnseenOrOutOfRangeNeedNeverBecomesAPhysicalRequest() {
        var state = founders();
        assertReason(LiveAdultAid.Reason.NOT_OBSERVED, evaluate(state, healthy(), needy(1, 40, 95, 80), false, false, false, true, 0));
        assertReason(LiveAdultAid.Reason.NOT_OBSERVED, evaluate(state, healthy(), needy(8.001, 40, 95, 80), true, false, false, true, 0));
        var upstairs = new LiveSociety.Observation(IDS.get(1), 0, 72.001, 0, 40, 95, 10, 80, 0);
        assertReason(LiveAdultAid.Reason.NOT_OBSERVED, evaluate(state, healthy(), upstairs, true, false, false, true, 0));
        assertReason(LiveAdultAid.Reason.NO_REQUEST, evaluate(state, healthy(), needy(1, 100, 89, 10), true, false, false, true, 0));
        assertReason(LiveAdultAid.Reason.NO_REQUEST, evaluate(state, healthy(), needy(1, 60, 74.99, 80), true, false, false, true, 0));
    }

    @Test void OwnNeedsDangerAndDependentCareTakePrecedenceOverRelationships() {
        var state = relationship(founders(), 1, 1);
        for (var self : List.of(self(100, 55, 10, 10, 0), self(100, 10, 55, 10, 0),
                self(100, 10, 10, 65, 0), self(69.99, 10, 10, 10, 0))) {
            assertReason(LiveAdultAid.Reason.OWN_NEEDS, evaluate(state, self, needy(1, 40, 99, 90), true, false, false, true, 0));
        }
        assertReason(LiveAdultAid.Reason.DANGER, evaluate(state, healthy(), needy(1, 40, 99, 90), true, true, false, true, 0));
        assertReason(LiveAdultAid.Reason.DANGER, evaluate(state, self(100, 10, 10, 10, .6), needy(1, 40, 99, 90), true, false, false, true, 0));
        assertReason(LiveAdultAid.Reason.DEPENDENT_CARE, evaluate(state, healthy(), needy(1, 40, 99, 90), true, false, true, true, 0));
        assertReason(LiveAdultAid.Reason.NO_MEAL, evaluate(state, healthy(), needy(1, 40, 99, 90), true, false, false, false, 0));
        var stressed = change(founders(), 0, person -> copy(person, person.biology(), true, .6, person.memory(), person.relationships()));
        assertReason(LiveAdultAid.Reason.OWN_NEEDS, evaluate(stressed, healthy(), needy(1, 40, 99, 90), true, false, false, true, 0));
    }

    @Test void DirectionalExperienceMateriallyChangesAMarginalDecisionAndEventuallyDecays() {
        var neutral = founders();
        var observation = needy(8, 60, 75, 10);
        assertReason(LiveAdultAid.Reason.UNWILLING, evaluate(neutral, healthy(), observation, true, false, false, true, 0));
        var trusting = relationship(neutral, 1, 1);
        assertTrue(evaluate(trusting, healthy(), observation, true, false, false, true, 0).accepted());
        assertReason(LiveAdultAid.Reason.UNWILLING, evaluate(trusting, healthy(), observation, true, false, false, true, 80_000));
        var reverseOnly = change(neutral, 1, person -> copy(person, person.biology(), true, 0,
                person.memory(), person.relationships().apply(0, 1, 1, 0)));
        assertReason(LiveAdultAid.Reason.UNWILLING, evaluate(reverseOnly, healthy(), observation, true, false, false, true, 0));
    }

    @Test void AcceptedRequestCooldownIsPersonalDirectAndSurvivesStrictSaveLoad() {
        var state = LiveSociety.recordAdultAidRequest(founders(), IDS.get(0), IDS.get(1), 10);
        var json = JSON.toJsonTree(state).getAsJsonObject();
        LiveSociety.validateJson(json, Set.copyOf(IDS), 10);
        var restored = JSON.fromJson(json, LiveSociety.State.class);
        assertEquals(state, restored);
        assertReason(LiveAdultAid.Reason.RECENT_REQUEST, evaluate(restored, healthy(), needy(1, 40, 95, 80), true, false, false, true, 609));
        assertTrue(evaluate(restored, healthy(), needy(1, 40, 95, 80), true, false, false, true, 610).accepted());
        var thirdNeeds = new LiveSociety.Observation(IDS.get(2), 0, 64, 0, 100, 10, 10, 10, 0);
        assertTrue(LiveAdultAid.evaluate(restored.person(IDS.get(2)), thirdNeeds, restored.person(IDS.get(1)),
                needy(1, 40, 95, 80), true, false, false, true, 11).accepted());
        assertTrue(restored.person(IDS.get(2)).memory().entries().isEmpty());
        assertEquals(RelationshipGraph.empty(), restored.person(IDS.get(1)).relationships(), "Request alone earns no credit");
    }

    @Test void HearsayCannotActivateTheHelpersOwnRequestCooldown() {
        var event = new PersonalMemory.Event(2, 10, PersonalMemory.Kind.REQUEST, 1, 0, 1, 0, List.of());
        var state = change(founders(), 0, person -> copy(person, person.biology(), true, 0,
                person.memory().hear(event, 2, 10), person.relationships()));
        assertTrue(evaluate(state, healthy(), needy(1, 40, 95, 80), true, false, false, true, 10).accepted());
    }

    @Test void RecipientReconsidersFoodAtDeliveryWithoutReceivingFreeHealth() {
        var person = founders().person(IDS.get(1));
        assertTrue(LiveAdultAid.acceptsMeal(person, needy(1, 40, 55, 80)));
        assertFalse(LiveAdultAid.acceptsMeal(person, needy(1, 40, 54.99, 80)));
        assertFalse(LiveAdultAid.acceptsMeal(person, needy(1, 0, 99, 80)));
        assertTrue(LiveAdultAid.requesting(person, needy(1, 100, 75, 75)));
        assertFalse(LiveAdultAid.requesting(person, needy(1, 100, 75, 74.99)));
        assertThrows(IllegalArgumentException.class, () -> LiveAdultAid.acceptsMeal(person, healthy()));
    }

    @Test void ActualDeliveryAddsOnlyParticipantMemoryAndRecipientsGratitude() {
        var initial = founders();
        var requested = LiveSociety.recordAdultAidRequest(initial, IDS.get(0), IDS.get(1), 10);
        var delivered = LiveSociety.recordAdultAid(requested, IDS.get(0), IDS.get(1), 20, 1);
        LiveSociety.validate(delivered, IDS, 20);
        assertEquals(initial.person(IDS.get(2)), delivered.person(IDS.get(2)), "A nonwitness inherits no private request or delivery");
        for (String id : IDS.subList(0, 2)) {
            var entries = delivered.person(id).memory().entries();
            assertEquals(List.of(PersonalMemory.Kind.REQUEST, PersonalMemory.Kind.GIFT), entries.stream().map(entry -> entry.event().kind()).toList());
            assertEquals(1, entries.get(0).event().actor());
            assertEquals(0, entries.get(1).event().actor());
            assertTrue(entries.stream().allMatch(entry -> entry.event().food() == 1 && entry.event().witnesses().isEmpty()
                    && entry.provenance() == PersonalMemory.Provenance.DIRECT));
        }
        assertEquals(.04, delivered.person(IDS.get(1)).relationships().get(0).trust());
        assertEquals(.08, delivered.person(IDS.get(1)).relationships().get(0).gratitude());
        assertEquals(RelationshipGraph.empty(), delivered.person(IDS.get(0)).relationships());
        assertEquals(initial.person(IDS.get(0)).biology(), delivered.person(IDS.get(0)).biology());
        assertEquals(delivered, JSON.fromJson(JSON.toJson(delivered), LiveSociety.State.class));
    }

    @Test void AdultAidRejectsDeadChildrenSelfWrongQuantityAndReversedTime() {
        var state = founders();
        assertThrows(IllegalArgumentException.class, () -> LiveSociety.recordAdultAid(state, IDS.get(0), IDS.get(0), 1, 1));
        for (int quantity : new int[]{-1, 0, 2, 64})
            assertThrows(IllegalArgumentException.class, () -> LiveSociety.recordAdultAid(state, IDS.get(0), IDS.get(1), 1, quantity));
        var dead = change(state, 1, person -> copy(person, person.biology(), false, 0, person.memory(), person.relationships()));
        assertReason(LiveAdultAid.Reason.NOT_ADULT_OR_ALIVE, evaluate(dead, healthy(), needy(1, 40, 95, 80), true, false, false, true, 1));
        assertThrows(IllegalArgumentException.class, () -> LiveSociety.recordAdultAidRequest(dead, IDS.get(0), IDS.get(1), 1));
        var child = change(state, 1, person -> {
            var b = person.biology();
            return copy(person, new BiologicalProfile(120, b.sexDevelopment(), b.reproductiveCapabilities(),
                    b.sexualOrientation(), b.reproductiveHealth(), b.genotype()), true, 0, person.memory(), person.relationships());
        });
        assertReason(LiveAdultAid.Reason.NOT_ADULT_OR_ALIVE, evaluate(child, healthy(), needy(1, 40, 95, 80), true, false, false, true, 1));
        assertThrows(IllegalArgumentException.class, () -> LiveSociety.recordAdultAid(child, IDS.get(0), IDS.get(1), 1, 1));
        var future = LiveSociety.recordAdultAidRequest(state, IDS.get(0), IDS.get(1), 10);
        assertThrows(IllegalArgumentException.class, () -> LiveSociety.recordAdultAid(future, IDS.get(0), IDS.get(1), 9, 1));
        assertThrows(IllegalArgumentException.class, () -> evaluate(future, healthy(), needy(1, 40, 95, 80), true, false, false, true, 9));
    }

    @Test void ManyDeliveriesRemainBoundedAndDoNotChangeUnrelatedBiographies() {
        var initial = founders(); var state = initial;
        for (int i = 1; i <= 100; i++) state = LiveSociety.recordAdultAid(state, IDS.get(0), IDS.get(1), i, 1);
        assertEquals(64, state.person(IDS.get(0)).memory().entries().size());
        assertEquals(101, state.nextEventId());
        assertEquals(initial.person(IDS.get(2)), state.person(IDS.get(2)));
        LiveSociety.validate(state, IDS, 100);
        LiveSociety.validateJson(JSON.toJsonTree(state).getAsJsonObject(), Set.copyOf(IDS), 100);
    }

    @Test void AdultAidDisplayDoesNotCallAnAdultAChildOrPromiseAnUnfinishedGift() {
        assertEquals("genesis.activity.care", ResidentNames.activityKey("FEED_CHILD"));
        assertEquals("genesis.activity.aid_pickup", ResidentNames.activityKey("TAKE_AID_FOOD"));
        assertEquals("genesis.activity.aid_delivery", ResidentNames.activityKey("FEED_ADULT"));
        assertEquals("genesis.activity.paused", ResidentNames.activityKey("FEED_ADULT", "", true, ""));
        assertEquals("genesis.reason.adult_aid_wait", ResidentNames.decisionTextKey("Accepted a nearby offer of food; waiting briefly for delivery"));
        assertEquals("genesis.reason.adult_aid_cancelled", ResidentNames.decisionTextKey("Adult aid cancelled; carried food retained"));
    }

    private static LiveSociety.State founders() { return LiveSociety.founders(1234, 0, IDS); }
    private static LiveSociety.Observation healthy() { return self(100, 10, 10, 10, 0); }
    private static LiveSociety.Observation self(double health, double hunger, double thirst, double fatigue, double stress) {
        return new LiveSociety.Observation(IDS.get(0), 0, 64, 0, health, hunger, thirst, fatigue, stress);
    }
    private static LiveSociety.Observation needy(double x, double health, double hunger, double fatigue) {
        return new LiveSociety.Observation(IDS.get(1), x, 64, 0, health, hunger, 10, fatigue, 0);
    }
    private static LiveAdultAid.Decision evaluate(LiveSociety.State state, LiveSociety.Observation helper,
            LiveSociety.Observation requester, boolean visible, boolean danger, boolean dependent, boolean food, long tick) {
        return LiveAdultAid.evaluate(state.person(IDS.get(0)), helper, state.person(IDS.get(1)), requester,
                visible, danger, dependent, food, tick);
    }
    private static void assertReason(LiveAdultAid.Reason reason, LiveAdultAid.Decision actual) {
        assertFalse(actual.accepted()); assertEquals(reason, actual.reason());
    }
    private static LiveSociety.State relationship(LiveSociety.State state, double trust, double gratitude) {
        return change(state, 0, person -> copy(person, person.biology(), true, 0,
                person.memory(), person.relationships().apply(1, trust, gratitude, 0)));
    }
    private static LiveSociety.State change(LiveSociety.State state, int index,
                                            java.util.function.UnaryOperator<LiveSociety.Person> operation) {
        var people = new ArrayList<>(state.people()); people.set(index, operation.apply(people.get(index)));
        return new LiveSociety.State(state.seed(), state.config(), state.startedAtTick(), state.lastTick(),
                state.nextPlanId(), state.nextEventId(), people, state.bonds(), state.plans());
    }
    private static LiveSociety.Person copy(LiveSociety.Person p, BiologicalProfile biology, boolean alive, double stress,
                                           PersonalMemory memory, RelationshipGraph relationships) {
        return new LiveSociety.Person(p.id(), biology, p.parents(), p.caregivers(), p.bornAtTick(), p.lastFamilyTick(),
                alive, alive ? -1 : 0, stress, p.readiness(), memory, relationships, p.experiences());
    }
}
