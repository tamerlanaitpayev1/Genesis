package dev.genesis.core.factory;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static dev.genesis.core.factory.ResearchCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

class ResearchPlannerTest {
    @Test
    void researchConsumesScienceOnlyAfterPrerequisitesAndNeverPaysCompletedWorkAgain() {
        var initial = ResearchPlanner.State.initial();
        Map<String, Integer> stock = Map.of(RED, 100, GREEN, 100, BLUE, 100);
        assertTrue(ResearchPlanner.contribute(initial, OIL_PROCESSING, stock, 100).isEmpty());
        var automation = ResearchPlanner.contribute(initial, AUTOMATION, stock, 100).orElseThrow();
        assertTrue(automation.completed());
        assertEquals(Map.of(RED, 90, GREEN, 100, BLUE, 100), automation.stockAfter());
        assertEquals(Set.of(AUTOMATION), automation.stateAfter().unlocked());
        assertEquals(Map.of(), automation.stateAfter().paid());
        assertTrue(ResearchPlanner.contribute(automation.stateAfter(), AUTOMATION, automation.stockAfter(), 100).isEmpty());
        assertTrue(ResearchPlanner.contribute(initial, AUTOMATION, Map.of("minecraft:diamond", 100), 100).isEmpty());
        assertTrue(ResearchPlanner.contribute(initial, "genesis:missing", stock, 100).isEmpty());
        assertEquals(100, stock.get(RED));
    }

    @Test
    void partialScienceProgressSurvivesReconstructionAndCompletesForExactlyTheSameCost() {
        var initial = new ResearchPlanner.State(Set.of(AUTOMATION), Map.of());
        Map<String, Integer> stock = Map.of(RED, 15, GREEN, 15, "minecraft:stone", 1);
        var single = ResearchPlanner.contribute(initial, LOGISTICS, stock, 100).orElseThrow();
        var state = initial;
        for (int step = 0; step < 20; step++) {
            var plan = ResearchPlanner.contribute(state, LOGISTICS, stock, 1).orElseThrow();
            Map<String, Map<String, Integer>> savedPaid = new HashMap<>();
            plan.stateAfter().paid().forEach((tech, paid) -> savedPaid.put(tech, new HashMap<>(paid)));
            state = new ResearchPlanner.State(new HashSet<>(plan.stateAfter().unlocked()), savedPaid);
            stock = new HashMap<>(plan.stockAfter());
            assertEquals(step == 19, plan.completed());
        }
        assertEquals(single.stateAfter(), state);
        assertEquals(single.stockAfter(), stock);
        assertEquals(Map.of(RED, 5, GREEN, 5, "minecraft:stone", 1), stock);
    }

    @Test
    void shuffledScienceAndUnrelatedItemsDoNotChangeBoundedPayment() {
        var initial = new ResearchPlanner.State(Set.of(AUTOMATION), Map.of());
        Map<String, Integer> a = new LinkedHashMap<>();
        a.put(RED, 10); a.put(GREEN, 10); a.put(BLUE, 50);
        Map<String, Integer> b = new LinkedHashMap<>();
        b.put(BLUE, 50); b.put(GREEN, 10); b.put(RED, 10);
        var first = ResearchPlanner.contribute(initial, LOGISTICS, a, 3).orElseThrow();
        assertEquals(first, ResearchPlanner.contribute(initial, LOGISTICS, b, 3).orElseThrow());
        assertEquals(67, first.stockAfter().values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(Map.of(GREEN, 3), first.stateAfter().paid().get(LOGISTICS));
        assertEquals(50, first.stockAfter().get(BLUE));
    }

    @Test
    void savedStateRejectsForgedDependenciesExcessPaymentAndMutableAliases() {
        assertThrows(IllegalArgumentException.class, () -> new ResearchPlanner.State(Set.of(OIL_PROCESSING), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new ResearchPlanner.State(Set.of("genesis:unknown"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new ResearchPlanner.State(Set.of(), Map.of(OIL_PROCESSING, Map.of(RED, 1))));
        assertThrows(IllegalArgumentException.class, () -> new ResearchPlanner.State(Set.of(), Map.of(AUTOMATION, Map.of(RED, 11))));
        assertThrows(IllegalArgumentException.class, () -> new ResearchPlanner.State(Set.of(), Map.of(AUTOMATION, Map.of(RED, 10))));
        assertThrows(IllegalArgumentException.class, () -> new ResearchPlanner.State(Set.of(), Map.of(AUTOMATION, Map.of(GREEN, 1))));
        assertThrows(IllegalArgumentException.class, () -> new ResearchPlanner.State(Set.of(AUTOMATION), Map.of(AUTOMATION, Map.of(RED, 1))));
        Map<String, Integer> partial = new HashMap<>(Map.of(RED, 3));
        Map<String, Map<String, Integer>> paid = new HashMap<>(Map.of(AUTOMATION, partial));
        var state = new ResearchPlanner.State(Set.of(), paid);
        partial.put(RED, 9); paid.clear();
        assertEquals(Map.of(AUTOMATION, Map.of(RED, 3)), state.paid());
        assertThrows(UnsupportedOperationException.class, () -> state.paid().get(AUTOMATION).clear());
        assertThrows(IllegalArgumentException.class, () -> ResearchPlanner.contribute(state, AUTOMATION, Map.of(RED, 10), 0));
    }
}
