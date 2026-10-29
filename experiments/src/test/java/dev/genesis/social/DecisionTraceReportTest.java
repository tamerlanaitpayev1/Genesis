package dev.genesis.social;

import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.MotivationSystem;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.Test;

import java.io.BufferedWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DecisionTraceReportTest {
    @Test
    void csvExportsTheCapturedEncounterNotCurrentTruthOrTheLatestPersonalObservation() throws Exception {
        var state = fixture();
        var row = csvRows(state).getFirst();
        assertEquals("true", row.get("care_evidence_present"));
        assertEquals("1", row.get("care_dependent"));
        assertEquals("4", row.get("care_observed_at"));
        assertEquals("4", row.get("care_last_known_x"));
        assertEquals("4", row.get("care_last_known_z"));
        assertEquals("4", row.get("care_observer_x"));
        assertEquals("3", row.get("care_observer_z"));
        assertEquals("0.25", row.get("care_observed_hunger"));
        assertEquals("0.7", row.get("care_observed_thirst"));
        assertEquals("2", row.get("care_observed_food"));
        assertEquals("0", row.get("care_observed_water"));
        assertEquals("true", row.get("care_observed_alive"));
        assertEquals("true", row.get("care_observed_dependent"));
        assertEquals("-1", row.get("other_food"), "Historical evidence must not become a visible current holding");
        assertEquals("9", row.get("x"), "Actor position at decision is distinct from the encounter position");
        assertEquals(new SocialState.Position(1, 1), state.residents().get(1).position());
        assertEquals(95, state.residents().getFirst().careObservations().getFirst().observedAt());
    }

    @Test
    void htmlAndCsvUseAgeAtTheDecisionAndTheSixteenStepBoundary() throws Exception {
        var state = fixture();
        var entries = traceViews(state);
        var fresh = evidence(entries.get(0));
        var stale = evidence(entries.get(1));
        assertEquals(15L, fresh.get("ageAtDecision"));
        assertEquals(false, fresh.get("recheckDueAtDecision"));
        assertEquals(16L, stale.get("ageAtDecision"));
        assertEquals(true, stale.get("recheckDueAtDecision"));
        assertEquals(4L, stale.get("observedAt"));
        assertEquals(4, stale.get("lastKnownX"));
        assertEquals(4, stale.get("lastKnownZ"));
        assertEquals(4, stale.get("observerX"));
        assertEquals(3, stale.get("observerZ"));
        assertEquals(.25, stale.get("observedHunger"));
        assertEquals(.7, stale.get("observedThirst"));
        assertEquals(2, stale.get("observedFood"));
        assertEquals(0, stale.get("observedWater"));
        assertEquals(true, stale.get("observedAlive"));
        assertEquals(true, stale.get("observedDependent"));
        assertEquals("CHECK_DEPENDENT", entries.get(1).get("action"));
        var rows = csvRows(state);
        assertEquals("15", rows.get(0).get("care_age_at_decision"));
        assertEquals("false", rows.get(0).get("care_recheck_due_at_decision"));
        assertEquals("16", rows.get(1).get("care_age_at_decision"));
        assertEquals("true", rows.get(1).get("care_recheck_due_at_decision"));
        String page = SocialObserverReport.render(List.of(state));
        assertTrue(page.contains("личное наблюдение до решения, а не текущее состояние ребёнка"));
        assertTrue(page.contains("Последнее наблюдённое место ребёнка"));
        assertTrue(page.contains("Место наблюдателя при встрече"));
        assertTrue(page.contains("требовалась перепроверка по сроку"));
        assertTrue(page.contains("срок перепроверки ещё не наступил"));
        assertTrue(page.contains("\"ageAtDecision\":15,\"recheckDueAtDecision\":false"));
        assertTrue(page.contains("\"ageAtDecision\":16,\"recheckDueAtDecision\":true"));
        assertEquals(100, state.tick(), "Freshness must not be recomputed at the current snapshot tick");
    }

    @Test
    void legacyCareAndUnrelatedActionsLeaveAbsentEvidenceEmptyWithoutFabricatingZeroes() throws Exception {
        var state = fixture();
        var rows = csvRows(state);
        var views = traceViews(state);
        for (int index : List.of(2, 3)) {
            assertEquals("false", rows.get(index).get("care_evidence_present"));
            rows.get(index).forEach((name, value) -> {
                if (name.startsWith("care_") && !name.equals("care_evidence_present")) assertEquals("", value, name);
            });
            assertEquals(List.of(), ((Map<?, ?>) views.get(index).get("context")).get("careEvidence"));
        }
        assertEquals("CARE_FOR_DEPENDENT", views.get(2).get("goal"));
        assertEquals("REST", views.get(3).get("goal"));
        String page = SocialObserverReport.render(List.of(state));
        assertTrue(page.contains("entry.goal==='CARE_FOR_DEPENDENT'&&!c.careEvidence.length"));
        assertTrue(page.contains("Не записано; сведения о ребёнке задним числом не восстанавливаются"));
        assertEquals(state, SocialSimulation.restore(state).state(), "Reporting must leave all captured evidence intact");
    }

    @Test
    void labelsSurroundingCareContextRemainEscapedInHtmlAndQuotedInCsv() throws Exception {
        var state = fixture();
        String label = "care, \"old\"\n</script><img src=x onerror=alert(1)>&\u2028";
        String page = SocialObserverReport.renderNamed(List.of(new SocialObserverReport.Snapshot(label, state)));
        assertFalse(page.contains(label));
        assertFalse(page.contains("<img"));
        assertTrue(page.contains("\\u003c/script\\u003e"));
        assertTrue(page.contains("\\u0026\\u2028"));
        assertEquals(2, page.split("</script>", -1).length - 1);
        assertTrue(page.contains(".textContent"));
        assertFalse(page.contains(".innerHTML"));
        assertTrue(page.contains("\"careEvidence\":[{\"dependent\":1,\"observedAt\":4"));
        String csv = csv(state, label);
        assertTrue(csv.startsWith("\"" + label.replace("\"", "\"\"") + "\",\"0\",\"1\""));
        assertTrue(csv.contains("\"true\",\"1\",\"4\",\"16\",\"true\",\"4\",\"4\",\"4\",\"3\""));
    }

    private static SocialState fixture() {
        // Controlled report fixture: old trace, newer personal sighting, current world all differ.
        // No claim is made that this is an observed simulation run.
        var base = SocialSimulation.create(7, 2, SocialState.Condition.ABUNDANT, true).state();
        var resident = base.residents().getFirst();
        var observed = new SocialState.CareObservation(1, new SocialState.Position(4, 4),
                new SocialState.Position(4, 3), .25, .7, new SocialState.Inventory(2, 0), true, true, 4);
        var recent = new SocialState.CareObservation(1, new SocialState.Position(12, 12),
                new SocialState.Position(12, 11), .01, .01, new SocialState.Inventory(6, 6), true, false, 95);
        var trace = DecisionTrace.empty()
                .append(19, MotivationSystem.Goal.CARE_FOR_DEPENDENT, DecisionTrace.Action.MOVE_TO_DEPENDENT,
                        DecisionTrace.Reason.DEPENDENT_NEEDS_RESOURCE, 1, -1, -1, context(List.of(observed), .1))
                .append(20, MotivationSystem.Goal.CARE_FOR_DEPENDENT, DecisionTrace.Action.CHECK_DEPENDENT,
                        DecisionTrace.Reason.DEPENDENT_OBSERVATION_STALE, 1, -1, -1, context(List.of(observed), .1))
                .append(21, MotivationSystem.Goal.CARE_FOR_DEPENDENT, DecisionTrace.Action.MOVE_TO_DEPENDENT,
                        DecisionTrace.Reason.DEPENDENT_NEEDS_RESOURCE, 1, -1, -1, context(List.of(), .1))
                .append(22, MotivationSystem.Goal.REST, DecisionTrace.Action.REST,
                        DecisionTrace.Reason.FATIGUE_OR_LOW_HEALTH, -1, -1, -1, context(List.of(), .8));
        var changed = new SocialState.Resident(resident.id(), new SocialState.Position(14, 14), .02, .02, .02, 1,
                resident.inventory(), resident.memory(), resident.knowledge(), resident.relationships(), resident.beliefs(),
                resident.reflection(), resident.knownPatches(), resident.nextSocialTick(), "RESTING", resident.biology(),
                resident.autonomy(), resident.lastDecision(), trace, List.of(recent));
        var other = base.residents().get(1);
        var relocated = new SocialState.Resident(other.id(), new SocialState.Position(1, 1), .01, .01, .01, 1,
                other.inventory(), other.memory(), other.knowledge(), other.relationships(), other.beliefs(), other.reflection(),
                other.knownPatches(), other.nextSocialTick(), other.lastAction(), other.biology(), other.autonomy(),
                other.lastDecision(), other.decisionTrace(), other.careObservations());
        return new SocialState(base.schemaVersion(), base.seed(), 100, base.randomState(), base.nextEventId(),
                base.nextInteractionId(), base.condition(), base.memoryEnabled(), List.of(changed, relocated), base.patches(),
                base.ledger(), base.metrics(), base.events(), base.lifecycle(), base.dynamics(), base.foragingPolicy());
    }

    private static DecisionTrace.Context context(List<SocialState.CareObservation> evidence, double fatigue) {
        return new DecisionTrace.Context(new SocialState.Position(9, 9), new MotivationSystem.Needs(.1, .1, fatigue, 1),
                new SocialState.Inventory(1, 1), .5, .5, 0, 0, -1, -1, -1, -1,
                AutonomySystem.Context.neutral(), evidence);
    }

    private static List<Map<?, ?>> traceViews(SocialState state) {
        return ((List<?>) SocialObserverReport.residentView(state.residents().getFirst()).get("decisionTrace"))
                .stream().<Map<?, ?>>map(value -> (Map<?, ?>) value).toList();
    }

    private static Map<?, ?> evidence(Map<?, ?> entry) {
        return (Map<?, ?>) ((List<?>) ((Map<?, ?>) entry.get("context")).get("careEvidence")).getFirst();
    }

    private static String csv(SocialState state, String label) throws Exception {
        StringWriter text = new StringWriter();
        try (BufferedWriter writer = new BufferedWriter(text)) { DecisionTraceReport.append(writer, label, state); }
        return text.toString();
    }

    private static List<Map<String, String>> csvRows(SocialState state) throws Exception {
        String[] header = DecisionTraceReport.HEADER.split(",", -1);
        List<Map<String, String>> rows = new ArrayList<>();
        // All fields in this fixture are numeric/enums or a plain label. Escaping is tested separately.
        for (String line : csv(state, "care-fixture").lines().toList()) {
            String[] cells = line.substring(1, line.length() - 1).split("\",\"", -1);
            assertEquals(header.length, cells.length);
            Map<String, String> row = new LinkedHashMap<>();
            for (int index = 0; index < cells.length; index++) row.put(header[index], cells[index]);
            assertEquals(header.length, row.size(), "CSV column names must be unique");
            rows.add(row);
        }
        assertEquals(4, rows.size());
        return rows;
    }
}
