package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class LiveSocietyTest {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final LiveSociety.Habitat SUPPLIED = new LiveSociety.Habitat(100, 32, true);
    private static final LiveSociety.Config FAST = new LiveSociety.Config(20, 2, 3, 1200);

    @Test void biographiesAreStableAndLiveCalendarHasNoOfflineCatchup() {
        LiveSociety.State first = founders(10);
        assertEquals(first, LiveSociety.founders(first.seed(), 0, ids(10), FAST));
        assertTrue(first.people().stream().map(person -> person.biology().ageMonths()).distinct().count() > 1);
        assertEquals(first, LiveSociety.advance(first, 0, observations(first), SUPPLIED));
        LiveSociety.State advanced = LiveSociety.advance(first, 20, observations(first), SUPPLIED);
        assertEquals(first.person("resident-1").biology().ageMonths() + 1,
                advanced.person("resident-1").biology().ageMonths());
        assertThrows(IllegalArgumentException.class,
                () -> LiveSociety.advance(advanced, 19, observations(advanced), SUPPLIED));
    }

    @Test void birthsNeedDirectAcquaintanceTwoIndependentChoicesAndPhysicalSurplus() {
        LiveSociety.State base = founders(2);
        var first = LiveSociety.advance(base, 20, observations(base), SUPPLIED);
        var second = LiveSociety.advance(first, 220, observations(first), SUPPLIED);
        assertTrue(first.plans().isEmpty()); assertTrue(second.plans().isEmpty());
        var willing = LiveSociety.advance(second, 420, observations(second), SUPPLIED);
        assertEquals(1, willing.plans().size());
        var hungry = observations(second);
        var observation = hungry.getFirst();
        hungry.set(0, new LiveSociety.Observation(observation.id(), 0, 64, 0, 100, 90, 20, 10, 0));
        var refused = LiveSociety.advance(second, 420, hungry, SUPPLIED);
        assertTrue(refused.plans().isEmpty());
        assertEquals(LiveSociety.Readiness.NEEDS, refused.people().getFirst().readiness());
        for (LiveSociety.Habitat shortage : List.of(new LiveSociety.Habitat(5, 32, true),
                new LiveSociety.Habitat(100, 2, true), new LiveSociety.Habitat(100, 32, false)))
            assertTrue(LiveSociety.advance(second, 420, observations(second), shortage).plans().isEmpty());
    }

    @Test void disablingInitiativesKeepsAgeAndLocalAcquaintanceWithoutStartingFamilyPlans() {
        var base = founders(2);
        assertEquals(LiveSociety.advance(base, 20, observations(base), SUPPLIED),
                LiveSociety.advance(base, 20, observations(base), SUPPLIED, true));
        var state = base;
        for (long tick : new long[]{20, 220, 420, 460})
            state = LiveSociety.advance(state, tick, observations(state), SUPPLIED, false);
        assertTrue(state.plans().isEmpty(), "A supplied agent-controlled pair must not receive a scripted family plan");
        assertEquals(base.nextPlanId(), state.nextPlanId());
        assertEquals(base.person("resident-1").biology().ageMonths() + 23,
                state.person("resident-1").biology().ageMonths());
        assertFalse(state.bonds().isEmpty(), "Disabling decisions must not erase physical proximity evidence");
        assertEquals(state, LiveSociety.advance(state, state.lastTick(), observations(state), SUPPLIED, false));
        var restored = JSON.fromJson(JSON.toJson(state), LiveSociety.State.class);
        assertEquals(LiveSociety.advance(state, 480, observations(state), SUPPLIED, false),
                LiveSociety.advance(restored, 480, observations(restored), SUPPLIED, false));
    }

    @Test void disablingInitiativesPreservesExistingBirthConsequencesAndObservedDeath() {
        var planned = founders(2);
        for (long tick : new long[]{20, 220, 420})
            planned = LiveSociety.advance(planned, tick, observations(planned), SUPPLIED);
        assertEquals(1, planned.plans().size());
        var matured = LiveSociety.advance(planned, 460, observations(planned), SUPPLIED, false);
        assertEquals(planned.plans(), matured.plans());
        assertEquals(planned.nextPlanId(), matured.nextPlanId());
        assertEquals(1, LiveSociety.dueBirths(matured, 460, observations(matured), SUPPLIED).size());
        var observed = observations(planned);
        observed.set(0, new LiveSociety.Observation("resident-1", 0, 64, 0, 0, 100, 100, 100, 0));
        var dead = LiveSociety.advance(planned, 460, observed, SUPPLIED, false);
        assertFalse(dead.person("resident-1").alive());
        assertEquals(460, dead.person("resident-1").deathTick());
        assertTrue(dead.plans().isEmpty(), "Physical death still invalidates an existing family plan");
        var later = LiveSociety.advance(dead, 480, observations(dead), SUPPLIED, false);
        assertFalse(later.person("resident-1").alive());
    }

    @Test void birthCommitIsSingleUseAndChildInheritsWithoutInventoryOrAdultWorkEligibility() {
        LiveSociety.State due = due();
        var requests = LiveSociety.dueBirths(due, due.lastTick(), observations(due), SUPPLIED);
        assertEquals(1, requests.size());
        LiveSociety.Birth request = requests.getFirst();
        assertEquals(2, request.foodCost());
        LiveSociety.State born = LiveSociety.completeBirth(due, request, "resident-3", due.lastTick());
        LiveSociety.Person child = born.person("resident-3");
        assertEquals(0, child.biology().ageMonths()); assertTrue(child.child());
        assertEquals(List.of(request.ovaId(), request.spermId()), child.parents());
        assertEquals(child.parents(), child.caregivers());
        assertTrue(child.biology().genotype().specified());
        assertTrue(child.memory().entries().isEmpty());
        assertTrue(born.plans().isEmpty());
        assertTrue(LiveSociety.closeKin(born, child.id(), request.ovaId()));
        assertTrue(LiveSociety.closeKin(born, child.id(), request.spermId()));
        assertThrows(IllegalArgumentException.class,
                () -> LiveSociety.completeBirth(born, request, "resident-4", due.lastTick()));
        assertTrue(LiveSociety.dueBirths(due, due.lastTick(), observations(due),
                new LiveSociety.Habitat(5, 32, true)).isEmpty());
    }

    @Test void distressAndDeathWithdrawPlansAndDeadPeopleNeverResurrectFromHealthyObservation() {
        LiveSociety.State due = due();
        var threatened = LiveSociety.observeThreat(due, "resident-1", List.of("resident-2"), due.lastTick(), false);
        assertTrue(threatened.plans().isEmpty());
        assertEquals(1, threatened.person("resident-2").stress());
        var dead = LiveSociety.observeThreat(due, "resident-1", List.of(), due.lastTick(), true);
        assertFalse(dead.person("resident-1").alive()); assertTrue(dead.plans().isEmpty());
        assertEquals(0, dead.person("resident-2").stress(), "A nonwitness is not notified by the threat API");
        var later = LiveSociety.advance(dead, due.lastTick() + 20, observations(dead), SUPPLIED);
        assertFalse(later.person("resident-1").alive());
        assertEquals(dead.person("resident-1").deathTick(), later.person("resident-1").deathTick());
        var injured = observations(due);
        injured.set(0, new LiveSociety.Observation("resident-1", 0, 64, 0, 40, 20, 20, 10, 0));
        assertTrue(LiveSociety.advance(due, due.lastTick() + 20, injured, SUPPLIED).plans().isEmpty());
    }

    @Test void physicalCareCreatesPersonalEvidenceAndOrphansCanReceiveNewCaregivers() {
        LiveSociety.State due = due();
        var request = LiveSociety.dueBirths(due, due.lastTick(), observations(due), SUPPLIED).getFirst();
        var born = LiveSociety.completeBirth(due, request, "resident-3", due.lastTick());
        var fed = LiveSociety.recordCare(born, request.ovaId(), "resident-3", due.lastTick(), 1);
        assertEquals(1, fed.person("resident-3").memory().entries().size());
        assertEquals(1, fed.person(request.ovaId()).memory().entries().size());
        assertEquals(0, fed.person(request.spermId()).memory().entries().size());
        assertTrue(fed.person("resident-3").relationships().get(numeric(request.ovaId())).trust() > 0);
        assertThrows(IllegalArgumentException.class,
                () -> LiveSociety.recordCare(fed, "resident-3", request.ovaId(), due.lastTick(), 1));

        var people = new ArrayList<>(fed.people());
        people.add(LiveSociety.founders(999, due.lastTick(), List.of("resident-4"), FAST).people().getFirst());
        var enlarged = new LiveSociety.State(fed.seed(), fed.config(), fed.startedAtTick(), fed.lastTick(),
                fed.nextPlanId(), fed.nextEventId(), people, fed.bonds(), fed.plans());
        var oneDead = LiveSociety.observeThreat(enlarged, request.ovaId(), List.of(), due.lastTick(), true);
        var orphaned = LiveSociety.observeThreat(oneDead, request.spermId(), List.of(), due.lastTick(), true);
        var awaitingAgent = LiveSociety.advance(orphaned, due.lastTick() + 20, observations(orphaned), SUPPLIED, false);
        assertEquals(orphaned.person("resident-3").caregivers(), awaitingAgent.person("resident-3").caregivers(),
                "Agent control must not automatically choose a replacement caregiver");
        assertEquals(orphaned.person("resident-3").experiences(), awaitingAgent.person("resident-3").experiences());
        assertEquals(orphaned.person("resident-3").biology().ageMonths() + 1,
                awaitingAgent.person("resident-3").biology().ageMonths());
        var adopted = LiveSociety.advance(orphaned, due.lastTick() + 20, observations(orphaned), SUPPLIED);
        assertEquals(List.of("resident-4"), adopted.person("resident-3").caregivers());
        assertEquals(born.person("resident-3").parents(), adopted.person("resident-3").parents());
        assertEquals(1, adopted.person("resident-3").memory().entries().size(), "Adoption invents no food transfer");
    }

    @Test void strictJsonRoundtripAndResumePreserveFamilyScheduleExactly() {
        LiveSociety.State first = founders(2);
        first = LiveSociety.advance(first, 20, observations(first), SUPPLIED);
        first = LiveSociety.advance(first, 220, observations(first), SUPPLIED);
        String snapshot = JSON.toJson(first);
        var restored = JSON.fromJson(snapshot, LiveSociety.State.class);
        assertEquals(first, restored);
        var expected = LiveSociety.advance(first, 420, observations(first), SUPPLIED);
        var actual = LiveSociety.advance(restored, 420, observations(restored), SUPPLIED);
        assertEquals(expected, actual);
        JsonObject valid = JSON.toJsonTree(expected).getAsJsonObject();
        assertDoesNotThrow(() -> LiveSociety.validateJson(valid, Set.of("resident-1", "resident-2"), 420));
        for (String field : new ArrayList<>(valid.keySet())) {
            JsonObject bad = valid.deepCopy(); bad.remove(field);
            assertThrows(RuntimeException.class,
                    () -> LiveSociety.validateJson(bad, Set.of("resident-1", "resident-2"), 420), field);
        }
        JsonObject unknown = valid.deepCopy(); unknown.addProperty("invented", true);
        assertThrows(RuntimeException.class,
                () -> LiveSociety.validateJson(unknown, Set.of("resident-1", "resident-2"), 420));
        JsonObject coerced = valid.deepCopy(); coerced.addProperty("nextPlanId", "2");
        assertThrows(RuntimeException.class,
                () -> LiveSociety.validateJson(coerced, Set.of("resident-1", "resident-2"), 420));
        JsonObject personMissing = valid.deepCopy();
        personMissing.getAsJsonArray("people").get(0).getAsJsonObject().remove("stress");
        assertThrows(RuntimeException.class,
                () -> LiveSociety.validateJson(personMissing, Set.of("resident-1", "resident-2"), 420));
        assertThrows(IllegalArgumentException.class,
                () -> LiveSociety.validate(expected, List.of("resident-1"), 420));
    }

    @Test void deathFreezesTheEntireBiographyAcrossTimeAndLaterThreats() {
        var initial = founders(3);
        var dead = LiveSociety.observeThreat(initial, "resident-1", List.of(), initial.lastTick(), true);
        var biography = dead.person("resident-1");
        var later = LiveSociety.advance(dead, dead.lastTick() + 20, observations(dead), SUPPLIED, false);
        assertEquals(biography, later.person("resident-1"), "Dead people must not recover stress or continue personal updates");
        assertTrue(later.person("resident-2").alive());
        var witnessed = LiveSociety.observeThreat(later, "resident-2", List.of("resident-1"), later.lastTick(), false);
        assertEquals(biography, witnessed.person("resident-1"), "An archived person cannot witness a new event");
        var repeated = LiveSociety.observeThreat(witnessed, "resident-1", List.of("resident-3"), later.lastTick(), true);
        assertEquals(biography, repeated.person("resident-1"), "A duplicate death must not create a new personal experience");
        assertEquals(repeated, JSON.fromJson(JSON.toJson(repeated), LiveSociety.State.class));
    }

    @Test void deadResidentsKeepTheirHistoryAndRegisteredPopulationIsBounded() {
        LiveSociety.State state = founders(32);
        var advanced = LiveSociety.advance(state, 420, observations(state), SUPPLIED);
        assertTrue(advanced.plans().isEmpty());
        assertTrue(advanced.people().stream().allMatch(person -> person.readiness() == LiveSociety.Readiness.CAPACITY));
        assertThrows(IllegalArgumentException.class, () -> founders(33));
        assertThrows(IllegalArgumentException.class, () -> LiveSociety.advance(state, 20,
                observations(state).subList(0, 31), SUPPLIED));
    }

    @Test void childAgeUsesItsBirthPhaseWhenCalendarAndBirthDoNotAlign() {
        var base = founders(2);
        var config = new LiveSociety.Config(1200, 1, 36, 1200);
        var state = LiveSociety.founders(base.seed(), 0, ids(2), config);
        for (long tick : new long[]{20, 220, 420, 1620})
            state = LiveSociety.advance(state, tick, observations(state), SUPPLIED);
        var birth = LiveSociety.dueBirths(state, 1620, observations(state), SUPPLIED).getFirst();
        state = LiveSociety.completeBirth(state, birth, "resident-3", 1620);
        state = LiveSociety.advance(state, 2400, observations(state), SUPPLIED);
        assertEquals(0, state.person("resident-3").biology().ageMonths());
        state = LiveSociety.advance(state, 2820, observations(state), SUPPLIED);
        assertEquals(1, state.person("resident-3").biology().ageMonths());
        var restored = JSON.fromJson(JSON.toJson(state), LiveSociety.State.class);
        assertEquals(state, restored);
        var expected = LiveSociety.advance(state, 4020, observations(state), SUPPLIED);
        var actual = LiveSociety.advance(restored, 4020, observations(restored), SUPPLIED);
        assertEquals(expected, actual);
        assertEquals(2, actual.person("resident-3").biology().ageMonths());
    }

    private static LiveSociety.State founders(int count) {
        // Choose one deterministic seed with a compatible first pair; no runtime intervention is needed.
        for (long seed = 1; seed < 100; seed++) {
            var state = LiveSociety.founders(seed, 0, ids(count), FAST);
            if (count < 2 || state.people().get(0).biology().sexDevelopment()
                    != state.people().get(1).biology().sexDevelopment()) return state;
        }
        throw new AssertionError("No test cohort");
    }
    private static LiveSociety.State due() {
        var state = founders(2);
        for (long tick : new long[]{20, 220, 420, 460})
            state = LiveSociety.advance(state, tick, observations(state), SUPPLIED);
        assertEquals(1, state.plans().size());
        return state;
    }
    private static List<LiveSociety.Observation> observations(LiveSociety.State state) {
        List<LiveSociety.Observation> result = new ArrayList<>();
        for (var person : state.people()) result.add(new LiveSociety.Observation(person.id(), 0, 64, 0, 100, 20, 20, 10, 0));
        return result;
    }
    private static List<String> ids(int count) { return IntStream.rangeClosed(1, count).mapToObj(id -> "resident-" + id).toList(); }
    private static int numeric(String id) { return Integer.parseInt(id.substring(9)) - 1; }
}
