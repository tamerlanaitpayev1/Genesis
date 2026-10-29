package dev.genesis.social;

import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.MotivationSystem;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SocialObserverReportTest {
    @TempDir Path directory;

    @Test
    void sameSnapshotsProduceIdenticalOfflinePageWithoutChangingState() throws Exception {
        SocialSimulation simulation = SocialSimulation.create(3, 10, SocialState.Condition.ABUNDANT, true);
        simulation.advance(80);
        SocialState state = simulation.state();
        SocialObserverReport.write(directory.resolve("one"), List.of(state));
        SocialObserverReport.write(directory.resolve("two"), List.of(state));
        String page = Files.readString(directory.resolve("one/observer.html"));
        assertEquals(page, Files.readString(directory.resolve("two/observer.html")));
        assertEquals(state, simulation.state());
        assertTrue(page.contains("Сохранённые снимки."));
        assertTrue(page.contains("Оценка текущей потребности по правилам"));
        assertTrue(page.contains("Записанная история решений"));
        assertTrue(page.contains("Последнее записанное действие"));
        assertTrue(page.contains("connect-src 'none'"));
        assertFalse(page.contains("fetch("));
        assertFalse(page.contains("src=\"http"));
        assertFalse(page.contains("/*__GENESIS_DATA__*/"));
        assertTrue(page.contains("\"foragingPolicy\":\"KNOWN_RESERVE_V1\""));
        assertTrue(page.contains("id=\"foraging-policy\""));
    }

    @Test
    void sameSeedWithDifferentForagingPoliciesRemainsTwoDistinctObserverScenarios() {
        SocialState current = SocialSimulation.create(1, 10).state();
        SocialState legacy = SocialSimulation.create(1, 10, SocialState.Condition.ABUNDANT, true,
                SocialState.ForagingPolicy.LEGACY_WANTED_ONLY).state();
        String page = assertDoesNotThrow(() -> SocialObserverReport.render(List.of(current, legacy)));
        assertTrue(page.contains("\"foragingPolicy\":\"KNOWN_RESERVE_V1\""));
        assertTrue(page.contains("\"foragingPolicy\":\"LEGACY_WANTED_ONLY\""));
    }

    @Test
    void untrustedActionTextCannotCloseEmbeddedJsonOrCreateHtml() {
        SocialState state = initial();
        String action = "</script><img src=x onerror=alert(1)>&\"\n\u2028";
        SocialState changed = withResident(state, copy(state.residents().getFirst(), 1, action));
        String page = SocialObserverReport.render(List.of(changed));
        assertFalse(page.contains(action));
        assertFalse(page.contains("<img"));
        assertTrue(page.contains("\\u003c/script\\u003e"));
        assertTrue(page.contains("\\u0026\\\"\\n\\u2028"));
        assertEquals(2, page.split("</script>", -1).length - 1);
        assertTrue(page.contains(".textContent"));
        assertFalse(page.contains(".innerHTML"));
    }

    @Test
    void personalViewContainsOnlyRetainedObservationsAndNoWorldEventOracle() {
        SocialState initial = initial();
        assertEquals(8, initial.patches().size());
        Map<String, Object> view = SocialObserverReport.residentView(initial.residents().getFirst());
        assertEquals(List.of(), view.get("knownPatches"));
        assertEquals(List.of(), view.get("memory"));
        assertEquals(List.of(), view.get("knowledge"));
        assertEquals(List.of(), view.get("decisionTrace"));
        assertEquals(1L, view.get("traceNextSequence"));
        assertFalse(view.containsKey("worldPatches"));
        assertFalse(view.containsKey("events"));
        assertFalse(view.containsKey("otherResidents"));
        String page = SocialObserverReport.render(List.of(initial));
        assertTrue(page.contains("\"worldPatches\":["));
        assertTrue(page.contains("\"knownPatches\":[]"));
        assertFalse(page.contains("\"witnesses\":"));
        assertTrue(page.contains("<option value=\"personal\">"));
        assertTrue(page.contains("personal?resident.knownPatches:state.worldPatches"));
        assertTrue(page.contains("personal?[resident]:state.residents"));
    }

    @Test
    void intentIsComputedFromCurrentStateAndIsAbsentAfterDeath() {
        SocialState.Resident resident = initial().residents().getFirst();
        var living = SocialObserverReport.residentView(copy(resident, 1, "trade"));
        assertEquals("trade", living.get("lastAction"));
        assertEquals("BUILD_RESERVE", living.get("intention"));
        var dead = SocialObserverReport.residentView(copy(resident, 0, "rest"));
        assertEquals("rest", dead.get("lastAction"));
        assertEquals("NONE", dead.get("intention"));
    }

    @Test
    void historicalTraceUsesCapturedContextEvenWhenCurrentNeedsAndIntentHaveChanged() {
        var resident = initial().residents().getFirst();
        var context = new DecisionTrace.Context(resident.position(), new MotivationSystem.Needs(.1, .2, .9, 1),
                new SocialState.Inventory(4, 3), .7, .6, 2, 0, -1, -1, -1, -1, AutonomySystem.Context.neutral());
        var trace = DecisionTrace.empty().append(0, MotivationSystem.Goal.REST, DecisionTrace.Action.REST,
                DecisionTrace.Reason.FATIGUE_OR_LOW_HEALTH, -1, -1, -1, context);
        var changed = new SocialState.Resident(resident.id(), resident.position(), .0, .0, .0, 1,
                new SocialState.Inventory(0, 0), resident.memory(), resident.knowledge(), resident.relationships(),
                resident.beliefs(), resident.reflection(), resident.knownPatches(), resident.nextSocialTick(), "rest",
                resident.biology(), resident.autonomy(), resident.lastDecision(), trace);
        var view = SocialObserverReport.residentView(changed);
        assertEquals("BUILD_RESERVE", view.get("intention"));
        var entries = (List<?>) view.get("decisionTrace");
        assertEquals(1, entries.size());
        var recorded = (Map<?, ?>) entries.getFirst();
        assertEquals("REST", recorded.get("goal"));
        assertEquals("REST", recorded.get("action"));
        assertEquals("FATIGUE_OR_LOW_HEALTH", recorded.get("reason"));
        var captured = (Map<?, ?>) recorded.get("context");
        assertEquals(.9, captured.get("fatigue"));
        assertEquals(4, captured.get("food"));
        assertEquals(2, captured.get("knownPatchCount"));
        assertEquals(0.0, view.get("fatigue"));
        assertEquals(0, view.get("food"));
        assertEquals(List.of(), view.get("memory"), "Observer trace must not manufacture personal memory");
        assertEquals(trace, changed.decisionTrace());
    }

    @Test
    void actualDecisionTailRemainsBoundedAndVisibleWithSocialMemoryDisabled() {
        var simulation = SocialSimulation.create(3, 10, SocialState.Condition.ABUNDANT, false);
        simulation.advance(80);
        var state = simulation.state();
        for (var resident : state.residents()) {
            var view = SocialObserverReport.residentView(resident);
            var trace = (List<?>) view.get("decisionTrace");
            assertEquals(resident.decisionTrace().entries().size(), trace.size());
            assertTrue(trace.size() <= DecisionTrace.CAPACITY);
            assertFalse(trace.isEmpty());
            assertEquals(List.of(), view.get("memory"));
            assertEquals(resident.decisionTrace().nextSequence(), view.get("traceNextSequence"));
        }
        assertEquals(state, simulation.state());
    }

    @Test
    void invalidScenarioListsAreRejectedBeforeReplacingExistingReport() throws Exception {
        SocialState state = initial();
        SocialObserverReport.write(directory, List.of(state));
        String previous = Files.readString(directory.resolve("observer.html"));
        assertThrows(IllegalArgumentException.class, () -> SocialObserverReport.write(directory, List.of()));
        assertThrows(IllegalArgumentException.class, () -> SocialObserverReport.write(directory,
                Collections.nCopies(SocialObserverReport.MAX_SCENARIOS + 1, state)));
        assertThrows(IllegalArgumentException.class, () -> SocialObserverReport.write(directory, List.of(state, state)));
        assertThrows(NullPointerException.class, () -> SocialObserverReport.write(directory, Collections.singletonList(null)));
        assertEquals(previous, Files.readString(directory.resolve("observer.html")));
    }

    @Test
    void objectiveBiologyAndHistoricalDecisionRemainSeparateFromCurrentContextAndKnowledge() {
        var resident = initial().residents().getFirst();
        var context = new AutonomySystem.Context(1, 0.5, 0.5, 0.9, 0.9, 0, 0.5, 0.5);
        var decision = AutonomySystem.evaluate(context, 1, 1, 0, false,
                AutonomySystem.Reason.PROTECTING_RESERVE, true);
        var changed = new SocialState.Resident(resident.id(), resident.position(), resident.hunger(), resident.thirst(),
                resident.fatigue(), resident.health(), resident.inventory(), resident.memory(), resident.knowledge(),
                resident.relationships(), resident.beliefs(), resident.reflection(), resident.knownPatches(),
                resident.nextSocialTick(), resident.lastAction(), resident.biology(), AutonomySystem.Context.neutral(), decision);
        var view = SocialObserverReport.residentView(changed);
        var biology = (Map<?, ?>) view.get("biology");
        var recorded = (Map<?, ?>) view.get("lastDecision");
        assertEquals(resident.biology().ageMonths(), biology.get("ageMonths"));
        assertEquals("PRESSURED_COMPLIANCE", recorded.get("choice"));
        assertEquals(0.9, ((Map<?, ?>) recorded.get("contextAtDecision")).get("perceivedThreat"));
        assertEquals(0.0, ((Map<?, ?>) view.get("autonomy")).get("perceivedThreat"));
        assertEquals(List.of(), view.get("knowledge"));
        assertEquals(List.of(), view.get("memory"));
    }

    @Test
    void namedCheckpointsCanShowTheSameWorldTwiceWithoutEmbeddingExecutableLabels() throws Exception {
        var initial = initial();
        var simulation = SocialSimulation.restore(initial);
        simulation.advance(5);
        String label = "</script><img src=x>";
        SocialObserverReport.writeNamed(directory, List.of(new SocialObserverReport.Snapshot(label, initial),
                new SocialObserverReport.Snapshot("five steps later", simulation.state())));
        String page = Files.readString(directory.resolve("observer.html"));
        assertFalse(page.contains(label));
        assertTrue(page.contains("\\u003c/script\\u003e"));
        assertTrue(page.contains("\"enabled\":false"));
        assertTrue(page.contains("\"families\":[]"));
        assertTrue(page.contains("five steps later"));
        assertThrows(IllegalArgumentException.class, () -> SocialObserverReport.renderNamed(List.of(
                new SocialObserverReport.Snapshot("same", initial), new SocialObserverReport.Snapshot("same", simulation.state()))));
    }

    private static SocialState initial() {
        return SocialSimulation.create(7, 10, SocialState.Condition.ABUNDANT, true).state();
    }

    private static SocialState.Resident copy(SocialState.Resident resident, double health, String lastAction) {
        return new SocialState.Resident(resident.id(), resident.position(), resident.hunger(), resident.thirst(),
                resident.fatigue(), health, resident.inventory(), resident.memory(), resident.knowledge(),
                resident.relationships(), resident.beliefs(), resident.reflection(), resident.knownPatches(),
                resident.nextSocialTick(), lastAction, resident.biology(), resident.autonomy(), resident.lastDecision(), resident.decisionTrace());
    }

    private static SocialState withResident(SocialState state, SocialState.Resident resident) {
        List<SocialState.Resident> residents = new ArrayList<>(state.residents());
        residents.set(resident.id(), resident);
        return new SocialState(state.schemaVersion(), state.seed(), state.tick(), state.randomState(),
                state.nextEventId(), state.nextInteractionId(), state.condition(), state.memoryEnabled(),
                residents, state.patches(), state.ledger(), state.metrics(), state.events(), state.lifecycle(),
                state.dynamics(), state.foragingPolicy());
    }
}
