package dev.genesis.core.environment;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static dev.genesis.core.environment.EnvironmentState.*;
import static org.junit.jupiter.api.Assertions.*;

class EnvironmentSimulationTest {
    @Test
    void interventionChangesRainAloneAndHasCausalDownstreamConsequences() {
        EnvironmentSimulation normal = EnvironmentSimulation.create(2, Condition.NORMAL);
        EnvironmentSimulation dry = EnvironmentSimulation.create(2, Condition.DRY);
        assertEquals(normal.state().regions(), dry.state().regions());
        assertEquals(normal.state().residents(), dry.state().residents());
        assertEquals(normal.state().ledger(), dry.state().ledger());
        for (int step = 0; step < 400; step++) {
            normal.step();
            dry.step();
            assertEquals(normal.state().randomState(), dry.state().randomState(),
                    "Weather interventions must consume the same random draws");
        }
        EnvironmentState first = normal.state(), second = dry.state();
        assertTrue(second.metrics().rainfall() < first.metrics().rainfall());
        assertTrue(second.metrics().foodGrowth() < first.metrics().foodGrowth());
        assertTrue(second.metrics().thirstStressSteps() > first.metrics().thirstStressSteps());
        assertTrue(second.metrics().hungerStressSteps() > first.metrics().hungerStressSteps());
        assertTrue(second.metrics().migrations() > first.metrics().migrations());
        assertTrue(meanHealth(second) < meanHealth(first));
    }

    @ParameterizedTest
    @EnumSource(Condition.class)
    void continuationPreservesWeatherLocalKnowledgeInventoryAndHistory(Condition condition) {
        EnvironmentSimulation continuous = EnvironmentSimulation.create(73, condition);
        continuous.advance(137);
        EnvironmentState checkpoint = continuous.state();
        EnvironmentSimulation restored = EnvironmentSimulation.restore(checkpoint);
        continuous.advance(663);
        restored.advance(663);
        assertEquals(continuous.state(), restored.state());
        EnvironmentSimulation fresh = EnvironmentSimulation.create(73, condition);
        fresh.advance(800);
        assertEquals(fresh.state(), continuous.state());
        assertEquals(137, checkpoint.tick(), "Saved immutable snapshots cannot mutate with the engine");
    }

    @ParameterizedTest
    @EnumSource(Condition.class)
    void waterFoodAndBoundedHistoryConserveAcrossEveryStepIncludingDeath(Condition condition) {
        EnvironmentSimulation simulation = EnvironmentSimulation.create(9, condition);
        for (int step = 0; step < 2_000; step++) {
            simulation.step();
            EnvironmentState state = simulation.state();
            long food = state.regions().stream().mapToLong(Region::food).sum()
                    + state.residents().stream().mapToLong(resident -> resident.inventory().food()).sum();
            long water = state.regions().stream().mapToLong(Region::water).sum()
                    + state.residents().stream().mapToLong(resident -> resident.inventory().water()).sum();
            Ledger ledger = state.ledger();
            assertEquals(ledger.initialFood() + ledger.generatedFood(),
                    food + ledger.consumedFood() + ledger.lostFood());
            assertEquals(ledger.initialWater() + ledger.generatedWater(),
                    water + ledger.consumedWater() + ledger.lostWater());
            assertTrue(state.events().size() <= HISTORY_CAPACITY);
            for (Resident resident : state.residents()) {
                assertTrue(resident.knowledge().size() <= REGION_COUNT);
                assertTrue(resident.health() >= 0 && resident.health() <= 1);
            }
        }
        if (condition == Condition.DRY) assertTrue(simulation.state().metrics().deaths() > 0);
    }

    @Test
    void abundantWaterDoesNotSpontaneouslyCauseDiseaseDisasterOrMigration() {
        EnvironmentSimulation simulation = EnvironmentSimulation.create(1, Condition.NORMAL);
        simulation.advance(400);
        EnvironmentState state = simulation.state();
        assertEquals(0, state.metrics().migrations());
        assertEquals(0, state.metrics().hungerStressSteps());
        assertEquals(0, state.metrics().thirstStressSteps());
        assertEquals(0, state.metrics().deaths());
        assertTrue(state.residents().stream().allMatch(resident -> resident.health() == 1));
        assertTrue(state.events().stream().noneMatch(event ->
                event.kind() == EventKind.HUNGER_STRESS || event.kind() == EventKind.THIRST_STRESS
                        || event.kind() == EventKind.DEATH));
    }

    @Test
    void localSurveyDoesNotRevealDiagonalRegions() {
        EnvironmentSimulation simulation = EnvironmentSimulation.create(1, Condition.DRY);
        simulation.step();
        for (Resident resident : simulation.state().residents()) {
            assertEquals(3, resident.knowledge().size());
            for (KnownRegion known : resident.knowledge()) {
                assertTrue(known.regionId() == resident.regionId()
                        || neighbors(known.regionId(), resident.regionId()));
                assertEquals(1, known.observedAt());
            }
        }
        assertEquals(0, simulation.state().metrics().migrations(),
                "A dry scenario label must not directly instruct migration");
    }

    @Test
    void migrationUsesAdjacentObservedSupplyAndNeverTeleportsToDistantWater() {
        EnvironmentSimulation baseline = EnvironmentSimulation.create(1, Condition.DRY);
        EnvironmentState initial = baseline.state();
        List<Region> regions = List.of(new Region(0, 0, 40), new Region(1, 0, 40),
                new Region(2, 80, 40), new Region(3, 160, 40));
        List<Resident> residents = new ArrayList<>(initial.residents());
        Resident first = residents.getFirst();
        residents.set(0, new Resident(0, 0, .1, .8, 1, Inventory.EMPTY, List.of(), first.lastAction()));
        EnvironmentSimulation simulation = EnvironmentSimulation.restore(new EnvironmentState(
                SCHEMA_VERSION, 1, 0, 1, 1, Condition.DRY, regions, residents,
                new Ledger(160, 240, 0, 0, 0, 0, 0, 0), initial.metrics(), List.of()));
        simulation.step();
        Resident moved = simulation.state().residents().getFirst();
        assertEquals(2, moved.regionId(), "Only the adjacent wet region is reachable this step");
        assertEquals(Action.MOVE, moved.lastAction());
        assertTrue(moved.knowledge().stream().noneMatch(known -> known.regionId() == 3));
    }

    @Test
    void plantGrowthChargesAccessibleWaterAndOverflowIsAccountedAsLoss() {
        EnvironmentSimulation simulation = EnvironmentSimulation.create(3, Condition.NORMAL);
        simulation.advance(400);
        EnvironmentState state = simulation.state();
        assertTrue(state.metrics().foodGrowth() > 0);
        assertTrue(state.metrics().overflowWater() > 0);
        assertEquals(state.metrics().foodGrowth(), state.metrics().growthWater());
        assertEquals(state.ledger().lostWater(), state.metrics().evaporation()
                + state.metrics().growthWater() + state.metrics().overflowWater());
        assertEquals(state.ledger().lostFood(), state.metrics().foodSpoilage());
    }

    @Test
    void invalidLedgerCounterHistoryAndHealthAreRejected() {
        EnvironmentState state = EnvironmentSimulation.create(1, Condition.NORMAL).state();
        Ledger corrupted = new Ledger(221, 360, 0, 0, 0, 0, 0, 0);
        assertThrows(IllegalArgumentException.class, () -> new EnvironmentState(
                state.schemaVersion(), state.seed(), state.tick(), state.randomState(), state.nextEventId(),
                state.condition(), state.regions(), state.residents(), corrupted, state.metrics(), state.events()));
        assertThrows(IllegalArgumentException.class, () -> new Resident(
                0, 0, 0, 0, Double.NaN, Inventory.EMPTY, List.of(), Action.REST));
        assertThrows(IllegalArgumentException.class, () -> new Resident(
                0, 0, 0, 0, 0, Inventory.EMPTY, List.of(), Action.REST));
        assertThrows(IllegalArgumentException.class, () -> new EnvironmentState(
                state.schemaVersion(), state.seed(), state.tick(), state.randomState(), 2,
                state.condition(), state.regions(), state.residents(), state.ledger(),
                state.metrics(), List.of()));
    }

    @Test
    void historyAndObservationListsAreImmutable() {
        EnvironmentSimulation simulation = EnvironmentSimulation.create(4, Condition.DRY);
        simulation.advance(5);
        EnvironmentState state = simulation.state();
        assertThrows(UnsupportedOperationException.class, () -> state.events().clear());
        assertThrows(UnsupportedOperationException.class, () -> state.regions().clear());
        assertThrows(UnsupportedOperationException.class, () -> state.residents().clear());
        assertThrows(UnsupportedOperationException.class, () -> state.residents().getFirst().knowledge().clear());
    }

    @Test
    void invalidDurationsCannotPartiallyAdvanceSimulation() {
        EnvironmentSimulation simulation = EnvironmentSimulation.create(1, Condition.NORMAL);
        EnvironmentState before = simulation.state();
        assertThrows(IllegalArgumentException.class, () -> simulation.advance(-1));
        assertThrows(IllegalArgumentException.class, () -> simulation.advance((int) MAX_TICKS + 1));
        assertEquals(before, simulation.state());
    }

    private static double meanHealth(EnvironmentState state) {
        return state.residents().stream().mapToDouble(Resident::health).average().orElseThrow();
    }
}
