package dev.genesis.social;

import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SocialExperimentIndexTest {
    @Test
    void eventPreviewUsesOnlyTheBoundedActualTailAndLinksTheCompleteStream() {
        var simulation = SocialSimulation.create(1, 10);
        var initial = simulation.state();
        simulation.advance(1000);
        var state = simulation.state();
        assertTrue(state.nextEventId() - 1 > state.events().size(), "Exercise eviction from the objective snapshot tail");
        String page = SocialExperimentIndex.render(List.of(initial), List.of(state));
        assertEquals(SocialExperimentIndex.MAX_PREVIEW_EVENTS, page.split("<tr data-event-id=", -1).length - 1);
        assertTrue(page.contains("data-total-events=\"" + (state.nextEventId() - 1) + "\""));
        assertTrue(page.contains("data-preview-events=\"32\""));
        for (var event : state.events().subList(state.events().size() - 32, state.events().size()))
            assertTrue(page.contains("<tr data-event-id=\"" + event.id() + "\""));
        assertFalse(page.contains("<tr data-event-id=\"" + state.events().getFirst().id() + "\""));
        assertTrue(page.contains("href=\"events.csv\""));
        assertTrue(page.contains("объективный журнал наблюдателя"));
        assertTrue(page.contains("href=\"seed-1-abundant-memory-on-initial.json\""));
        assertFalse(page.contains("<script"));
        assertEquals(state, simulation.state(), "Rendering cannot change the experiment");
    }

    @Test
    void allThirtyTwoAllowedCasesKeepTheirBaselineOrControlRoleWithoutMergingSnapshots() {
        List<SocialState> initials = new ArrayList<>(), finals = new ArrayList<>();
        for (long seed = 1; seed <= 8; seed++) for (var condition : SocialState.Condition.values())
            for (boolean memory : List.of(true, false)) {
                var simulation = SocialSimulation.create(seed, 10, condition, memory);
                initials.add(simulation.state());
                simulation.tick();
                finals.add(simulation.state());
            }
        String page = SocialExperimentIndex.render(initials, finals);
        assertEquals(32, page.split("<tr data-scenario=", -1).length - 1);
        assertTrue(page.contains("Основной baseline"));
        assertTrue(page.contains("Контроль социальной памяти"));
        assertTrue(page.contains("Стресс ограниченных ресурсов"));
        assertTrue(page.contains("Стресс + контроль памяти"));
        assertTrue(page.contains("href=\"initial-observer.html\""));
        assertTrue(page.contains("href=\"observer.html\""));
        assertDoesNotThrow(() -> SocialObserverReport.render(initials));
        assertDoesNotThrow(() -> SocialObserverReport.render(finals));
    }

    @Test
    void initialAndFinalIdentityMismatchCannotProduceAFalseComparison() {
        var first = SocialSimulation.create(1, 10);
        var initial = first.state();
        var other = SocialSimulation.create(2, 10);
        other.tick();
        assertThrows(IllegalArgumentException.class, () -> SocialExperimentIndex.render(List.of(initial), List.of(other.state())));
    }

    @Test
    void sameSeedCannotHideAForagingPolicyChangeBetweenInitialAndFinalState() {
        var initial = SocialSimulation.create(1, 10).state();
        var legacy = SocialSimulation.create(1, 10, SocialState.Condition.ABUNDANT, true,
                SocialState.ForagingPolicy.LEGACY_WANTED_ONLY);
        legacy.tick();
        assertThrows(IllegalArgumentException.class,
                () -> SocialExperimentIndex.render(List.of(initial), List.of(legacy.state())));
    }
}
