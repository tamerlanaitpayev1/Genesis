package dev.genesis.fabric.live;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** Bodies continue in AGENT, while choices and social interpretation remain with the controller. */
class LiveSocietyAgentModeTest {
    private static final LiveSociety.Config FAST = new LiveSociety.Config(20, 2, 3, 1200);
    private static final LiveSociety.Habitat SUPPLIED = new LiveSociety.Habitat(100, 32, true);

    @Test void agentBodiesAgeWithoutInventingAcquaintanceReadinessPlansOrTrust() {
        var initial = founders(3, 1);
        var state = initial;
        for (long tick : new long[]{20, 220, 420, 1040})
            state = LiveSociety.advance(state, tick, observations(state), SUPPLIED, LiveSociety.SocialMode.AGENT);
        assertEquals(initial.bonds(), state.bonds());
        assertEquals(initial.plans(), state.plans());
        for (var before : initial.people()) {
            var after = state.person(before.id());
            assertEquals(before.biology().ageMonths() + 52, after.biology().ageMonths());
            assertEquals(before.readiness(), after.readiness());
            assertEquals(before.memory(), after.memory());
            assertEquals(before.relationships(), after.relationships());
            assertEquals(before.experiences(), after.experiences());
        }
        // Legacy callers keep their previous proximity inference, even with new initiatives disabled.
        var legacy = LiveSociety.advance(initial, 20, observations(initial), SUPPLIED, false);
        assertFalse(legacy.bonds().isEmpty());
        assertTrue(legacy.plans().isEmpty());
        assertEquals(LiveSociety.advance(initial, 20, observations(initial), SUPPLIED),
                LiveSociety.advance(initial, 20, observations(initial), SUPPLIED, LiveSociety.SocialMode.BASELINE));
    }

    @Test void physicalDeathDoesNotCreateUnwitnessedGriefOrModifyOtherRelationships() {
        var initial = founders(2, 1);
        var inputs = observations(initial);
        var victim = inputs.getFirst();
        inputs.set(0, new LiveSociety.Observation(victim.id(), victim.x(), victim.y(), victim.z(), 0, 20, 20, 10, 0));
        var dead = LiveSociety.advance(initial, 20, inputs, SUPPLIED, LiveSociety.SocialMode.AGENT);
        assertFalse(dead.person(victim.id()).alive());
        var survivor = dead.person("resident-2");
        assertEquals(initial.person("resident-2").experiences(), survivor.experiences());
        assertEquals(initial.person("resident-2").memory(), survivor.memory());
        assertEquals(initial.person("resident-2").relationships(), survivor.relationships());
        assertEquals(0, survivor.stress());
        var later = LiveSociety.advance(dead, 220, observations(dead), SUPPLIED, LiveSociety.SocialMode.AGENT);
        assertEquals(dead.person(victim.id()), later.person(victim.id()), "Dead biography must remain frozen");
    }

    @Test void witnessedThreatDoesNotWithdrawAnotherAgentsFamilyAgreement() {
        var state = plannedThree();
        var plan = state.plans().getFirst();
        String outsider = state.people().stream().map(LiveSociety.Person::id)
                .filter(id -> !id.equals(plan.ovaId()) && !id.equals(plan.spermId())).findFirst().orElseThrow();
        var witnesses = List.of(plan.ovaId(), plan.spermId());
        var injury = LiveSociety.observeThreat(state, outsider, witnesses, state.lastTick(), false, LiveSociety.SocialMode.AGENT);
        assertEquals(state, injury, "Raw injury witnessing must not infer stress, trust or withdrawal");
        var death = LiveSociety.observeThreat(state, outsider, witnesses, state.lastTick(), true, LiveSociety.SocialMode.AGENT);
        assertFalse(death.person(outsider).alive());
        assertEquals(state.plans(), death.plans());
        for (String witness : witnesses) assertEquals(state.person(witness), death.person(witness));
        var lossOfParticipant = LiveSociety.observeThreat(state, plan.ovaId(), List.of(), state.lastTick(), true,
                LiveSociety.SocialMode.AGENT);
        assertTrue(lossOfParticipant.plans().isEmpty(), "An agreement cannot continue after a participant dies");
        assertTrue(LiveSociety.observeThreat(state, outsider, witnesses, state.lastTick(), false).plans().isEmpty(),
                "Legacy threat reaction changed unexpectedly");
    }

    @Test void difficultNeedsDoNotManufactureAWithdrawalButBodiesStillObeyAgeLimits() {
        var state = plannedThree();
        var plan = state.plans().getFirst();
        var observations = observations(state);
        for (int i = 0; i < observations.size(); i++) {
            var before = observations.get(i);
            observations.set(i, new LiveSociety.Observation(before.id(), before.x(), before.y(), before.z(), 60, 90, 90, 90, 0));
        }
        var strained = LiveSociety.advance(state, state.lastTick() + 20, observations, SUPPLIED, LiveSociety.SocialMode.AGENT);
        assertEquals(state.plans(), strained.plans(), "Need thresholds must not act as a controller's withdrawal of consent");
        assertEquals(state.person(plan.ovaId()).readiness(), strained.person(plan.ovaId()).readiness());
        var aged = LiveSociety.advance(strained, strained.lastTick() + 24_000, observations(strained), SUPPLIED,
                LiveSociety.SocialMode.AGENT);
        assertTrue(aged.people().stream().noneMatch(LiveSociety.Person::alive));
        assertTrue(aged.plans().isEmpty());
    }

    private static LiveSociety.State plannedThree() {
        for (long seed = 1; seed <= 100; seed++) {
            var state = founders(3, seed);
            for (long tick : new long[]{20, 220, 420}) state = LiveSociety.advance(state, tick, observations(state), SUPPLIED);
            if (!state.plans().isEmpty()) return state;
        }
        throw new AssertionError("No deterministic compatible family fixture");
    }
    private static LiveSociety.State founders(int size, long seed) {
        return LiveSociety.founders(seed, 0, IntStream.rangeClosed(1, size).mapToObj(i -> "resident-" + i).toList(), FAST);
    }
    private static List<LiveSociety.Observation> observations(LiveSociety.State state) {
        List<LiveSociety.Observation> result = new ArrayList<>();
        for (var person : state.people())
            result.add(new LiveSociety.Observation(person.id(), 0, 64, 0, person.alive() ? 100 : 0, 20, 20, 10, 0));
        return result;
    }
}
