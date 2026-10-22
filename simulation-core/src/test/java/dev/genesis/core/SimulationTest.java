package dev.genesis.core;

import dev.genesis.core.WorldState.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SimulationTest {
    @Test
    void tenResidentsStartWithoutBuildingsOrAssignedProfessions() {
        WorldState state = Simulation.create(42, 10).state();
        assertEquals(10, state.agents().size());
        assertEquals(10, state.agents().stream().map(AgentState::id).distinct().count());
        assertTrue(state.agents().stream().allMatch(agent -> agent.task() == Task.IDLE));
        assertTrue(state.settlement().buildings().isEmpty());
        assertNull(state.settlement().construction());
        assertEquals(Inventory.EMPTY, state.settlement().stock());
        assertTrue(state.resourceNodes().stream().allMatch(node -> node.amount() > 0));
        assertEquals(0, state.tick());
    }

    @ParameterizedTest
    @ValueSource(longs = {42, 1, 73})
    void tenResidentsAutonomouslyBuildAndSurviveTenThousandTicks(long seed) {
        Simulation simulation = Simulation.create(seed, 10);
        simulation.advance(10_000);
        WorldState state = simulation.state();
        assertEquals(10, state.agents().stream().filter(agent -> agent.health() > 0).count());
        assertTrue(state.agents().stream().allMatch(agent -> agent.health() == 100));
        assertTrue(state.agents().stream().allMatch(agent -> agent.hunger() < 75 && agent.thirst() < 75));
        assertEquals(12, state.settlement().housingCapacity());
        assertEquals(3, state.settlement().buildings().stream().filter(building -> building.type() == BuildingType.HOUSE).count());
        assertEquals(1, state.settlement().buildings().stream().filter(building -> building.type() == BuildingType.FARM).count());
        assertTrue(state.ledger().foodProduced() > state.ledger().initialFood(), "Food production must sustain life beyond initial forage");
        assertTrue(state.settlement().stock().food() > 0);
        assertTrue(state.settlement().stock().water() > 0);
        assertEquals(72, state.ledger().woodUsedForConstruction());
        assertTrue(state.history().size() < 10_000, "Idle reconsideration must not flood the decision history");
        assertConservation(state);
        assertDoesNotThrow(() -> Simulation.restore(state));
    }

    @Test
    void materialsBalanceAtEveryStepIncludingConstructionEscrow() {
        Simulation simulation = Simulation.create(42, 10);
        boolean sawReservedMaterials = false;
        boolean sawPartialLabor = false;
        for (int i = 0; i < 1_200; i++) {
            simulation.tick();
            WorldState state = simulation.state();
            assertConservation(state);
            assertDoesNotThrow(() -> Simulation.restore(state));
            if (state.settlement().construction() != null) {
                sawReservedMaterials = true;
                sawPartialLabor |= state.settlement().construction().laborDone() > 0;
            }
        }
        assertTrue(sawReservedMaterials);
        assertTrue(sawPartialLabor);
    }

    @Test
    void sameSeedAndStepsProduceExactlyTheSameWorld() {
        Simulation first = Simulation.create(193, 10);
        Simulation second = Simulation.create(193, 10);
        first.advance(2_500);
        second.advance(2_500);
        assertEquals(first.state(), second.state());
        assertNotEquals(Simulation.create(194, 10).state(), Simulation.create(193, 10).state());
    }

    @ParameterizedTest
    @ValueSource(ints = {17, 91, 500, 1337})
    void restoredWorkAndNeedsContinueExactly(int checkpoint) {
        Simulation original = Simulation.create(42, 10);
        original.advance(checkpoint);
        Simulation restored = Simulation.restore(original.state());
        original.advance(2_000);
        restored.advance(2_000);
        assertEquals(original.state(), restored.state());
    }

    @Test
    void sharedConstructionCompletesOnceAcrossSnapshotBoundary() {
        Simulation original = Simulation.create(42, 10);
        for (int i = 0; i < 1_000; i++) {
            original.tick();
            ConstructionState project = original.state().settlement().construction();
            if (project != null && project.laborDone() > 0) break;
        }
        WorldState checkpoint = original.state();
        assertNotNull(checkpoint.settlement().construction());
        String projectId = checkpoint.settlement().construction().id();
        assertTrue(checkpoint.settlement().construction().laborDone() > 0);
        Simulation restored = Simulation.restore(checkpoint);
        original.advance(800);
        restored.advance(800);
        WorldState completed = restored.state();
        assertEquals(original.state(), completed);
        assertEquals(1, completed.settlement().buildings().stream().filter(building -> building.id().equals(projectId)).count());
        assertEquals(completed.settlement().buildings().size(), completed.history().stream()
                .filter(event -> event.type().equals("BUILDING_COMPLETED")).count());
        assertConservation(completed);
    }

    @Test
    void snapshotsAndTheirNestedCollectionsAreImmutable() {
        Simulation simulation = Simulation.create(42, 10);
        WorldState old = simulation.state();
        AgentState firstResident = old.agents().getFirst();
        assertThrows(UnsupportedOperationException.class, () -> old.agents().clear());
        assertThrows(UnsupportedOperationException.class, () -> old.resourceNodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> old.history().clear());
        assertThrows(UnsupportedOperationException.class, () -> old.settlement().buildings().clear());
        simulation.advance(500);
        assertEquals(0, old.tick());
        assertEquals(firstResident, old.agents().getFirst());
        assertTrue(old.settlement().buildings().isEmpty());
    }

    @Test
    void zeroWoodCannotPayForAnyConstruction() {
        WorldState initial = Simulation.create(42, 10).state();
        List<ResourceNode> nodes = initial.resourceNodes().stream().map(node -> node.type() == Resource.WOOD
                ? new ResourceNode(node.id(), node.type(), node.position(), 0) : node).toList();
        ResourceLedger ledger = new ResourceLedger(0, initial.ledger().initialFood(), initial.ledger().initialWater(),
                0, 0, 0, 0, 0, 0, 0, 0);
        Simulation simulation = Simulation.restore(copy(initial, initial.agents(), initial.settlement(), nodes,
                initial.blockedCells(), ledger));
        simulation.advance(1_000);
        WorldState state = simulation.state();
        assertTrue(state.settlement().buildings().isEmpty());
        assertNull(state.settlement().construction());
        assertEquals(0, state.ledger().woodUsedForConstruction());
        assertEquals(0, state.ledger().foodProduced());
        assertConservation(state);
    }

    @Test
    void exhaustedWorldDoesNotInventSuppliesAndUnmetNeedsHaveConsequences() {
        WorldState initial = Simulation.create(42, 10).state();
        List<ResourceNode> nodes = initial.resourceNodes().stream()
                .map(node -> new ResourceNode(node.id(), node.type(), node.position(), 0)).toList();
        Simulation simulation = Simulation.restore(copy(initial, initial.agents(), initial.settlement(), nodes,
                initial.blockedCells(), new ResourceLedger(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)));
        simulation.advance(1_500);
        WorldState state = simulation.state();
        assertTrue(state.agents().stream().allMatch(agent -> agent.health() == 0));
        assertTrue(state.agents().stream().allMatch(agent -> agent.task() == Task.IDLE));
        assertTrue(state.settlement().buildings().isEmpty());
        assertEquals(Inventory.EMPTY, state.settlement().stock());
        assertEquals(0, state.ledger().foodProduced());
        assertConservation(state);
        assertDoesNotThrow(() -> Simulation.restore(state));
    }

    @Test
    void completedFarmStillRequiresWaterInput() {
        WorldState initial = Simulation.create(42, 10).state();
        List<ResourceNode> nodes = new ArrayList<>();
        boolean woodPaid = false;
        for (ResourceNode node : initial.resourceNodes()) {
            int amount = node.amount();
            if (node.type() == Resource.WATER || node.type() == Resource.FOOD) amount = 0;
            if (node.type() == Resource.WOOD && !woodPaid) { amount -= 12; woodPaid = true; }
            nodes.add(new ResourceNode(node.id(), node.type(), node.position(), amount));
        }
        SettlementState settlement = new SettlementState(initial.settlement().id(), "Dry farm",
                initial.settlement().position(), Inventory.EMPTY,
                List.of(new BuildingState("building-1", BuildingType.FARM, new Position(12, 8), 0)), null);
        ResourceLedger ledger = new ResourceLedger(initial.ledger().initialWood(), 0, 0, 12, 0, 0, 12, 0, 0, 0, 0);
        Simulation simulation = Simulation.restore(copy(initial, initial.agents(), settlement, nodes,
                initial.blockedCells(), ledger));
        simulation.advance(600);
        assertEquals(0, simulation.state().ledger().foodProduced());
        assertEquals(0, simulation.state().ledger().waterUsedForFarming());
        assertConservation(simulation.state());
    }

    @Test
    void unreachableTaskIsCancelledWithinBoundAndOtherSourcesRemainUsable() {
        WorldState initial = Simulation.create(42, 1).state();
        ResourceNode target = initial.resourceNodes().stream().filter(node -> node.type() == Resource.WOOD).findFirst().orElseThrow();
        Position site = target.position();
        List<Position> blocked = new ArrayList<>(initial.blockedCells());
        for (Position obstacle : List.of(new Position(site.x() - 1, site.z()), new Position(site.x() + 1, site.z()),
                new Position(site.x(), site.z() - 1), new Position(site.x(), site.z() + 1))) {
            if (!blocked.contains(obstacle)) blocked.add(obstacle);
        }
        AgentState worker = withTask(initial.agents().getFirst(), Task.GATHER_WOOD, target.id(), 0);
        Simulation simulation = Simulation.restore(copy(initial, List.of(worker), initial.settlement(), initial.resourceNodes(),
                blocked, initial.ledger()));
        simulation.advance(Simulation.MAX_STALLED_TICKS);
        WorldState cancelled = simulation.state();
        assertEquals(Task.IDLE, cancelled.agents().getFirst().task());
        assertTrue(cancelled.history().stream().anyMatch(event -> event.type().equals("TASK_CANCELLED")
                && event.details().contains("No reachable route")));
        simulation.advance(60);
        assertTrue(simulation.state().ledger().woodHarvested() > 0, "A reachable alternative source must be usable");
        assertEquals(target.amount(), simulation.state().resourceNodes().stream()
                .filter(node -> node.id().equals(target.id())).findFirst().orElseThrow().amount());
        assertConservation(simulation.state());
    }

    @Test
    void navigationRoutesAroundWallAndHarvestsOnlyAfterArrivalAndLabor() {
        WorldState initial = Simulation.create(42, 1).state();
        Position start = new Position(0, 2);
        AgentState previous = initial.agents().getFirst();
        AgentState worker = new AgentState(previous.id(), previous.name(), start, 10, 10, 0, 100,
                Task.GATHER_WOOD, "wood-test", 0, 0, Inventory.EMPTY, 1, "Test route");
        List<Position> wall = List.of(new Position(2, 0), new Position(2, 1), new Position(2, 2), new Position(2, 3));
        WorldState state = new WorldState(WorldState.SCHEMA_VERSION, 42, 0, initial.nextEventId(), 5, 5,
                wall, List.of(worker), new SettlementState("settlement-1", "Route", start, Inventory.EMPTY, List.of(), null),
                List.of(new ResourceNode("wood-test", Resource.WOOD, new Position(4, 2), 100)),
                new ResourceLedger(100, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), initial.history());
        Simulation simulation = Simulation.restore(state);
        Set<Position> visited = new HashSet<>();
        Position last = start;
        for (int i = 0; i < 12; i++) {
            simulation.tick();
            Position current = simulation.state().agents().getFirst().position();
            assertFalse(wall.contains(current));
            assertTrue(Math.abs(last.x() - current.x()) + Math.abs(last.z() - current.z()) <= 1);
            visited.add(current);
            if (i < 11) assertEquals(0, simulation.state().ledger().woodHarvested());
            last = current;
        }
        assertTrue(visited.contains(new Position(2, 4)), "Must walk through the gap instead of teleporting across a wall");
        assertEquals(4, simulation.state().ledger().woodHarvested());
        assertEquals(4, simulation.state().agents().getFirst().carrying().wood());
        assertConservation(simulation.state());
    }

    @Test
    void malformedBalancesAndProgressAreRejectedOnRestore() {
        WorldState initial = Simulation.create(42, 10).state();
        SettlementState settlement = initial.settlement();
        for (int forgedWood : new int[]{-1, 1}) {
            SettlementState invalid = new SettlementState(settlement.id(), settlement.name(), settlement.position(),
                    new Inventory(forgedWood, 0, 0), List.of(), null);
            assertThrows(IllegalArgumentException.class, () -> Simulation.restore(copy(initial, initial.agents(), invalid,
                    initial.resourceNodes(), initial.blockedCells(), initial.ledger())));
        }
        List<AgentState> duplicate = new ArrayList<>(initial.agents());
        duplicate.set(1, duplicate.getFirst());
        assertThrows(IllegalArgumentException.class, () -> Simulation.restore(copy(initial, duplicate, settlement,
                initial.resourceNodes(), initial.blockedCells(), initial.ledger())));
        List<AgentState> progress = new ArrayList<>(initial.agents());
        progress.set(0, withTask(progress.getFirst(), Task.GATHER_WOOD, "wood-1", 4));
        assertThrows(IllegalArgumentException.class, () -> Simulation.restore(copy(initial, progress, settlement,
                initial.resourceNodes(), initial.blockedCells(), initial.ledger())));
        SettlementState unpaid = new SettlementState(settlement.id(), settlement.name(), settlement.position(), Inventory.EMPTY,
                List.of(new BuildingState("house-free", BuildingType.HOUSE, new Position(12, 8), 0)), null);
        assertThrows(IllegalArgumentException.class, () -> Simulation.restore(copy(initial, initial.agents(), unpaid,
                initial.resourceNodes(), initial.blockedCells(), initial.ledger())));
    }

    @Test
    void invalidSchemaTargetClockAndHistoryAreRejected() {
        WorldState initial = Simulation.create(42, 10).state();
        assertThrows(IllegalArgumentException.class, () -> Simulation.restore(new WorldState(99, initial.seed(), 0, 2,
                initial.width(), initial.height(), initial.blockedCells(), initial.agents(), initial.settlement(),
                initial.resourceNodes(), initial.ledger(), initial.history())));
        assertThrows(IllegalArgumentException.class, () -> Simulation.restore(new WorldState(1, initial.seed(), -1, 2,
                initial.width(), initial.height(), initial.blockedCells(), initial.agents(), initial.settlement(),
                initial.resourceNodes(), initial.ledger(), initial.history())));
        assertThrows(IllegalArgumentException.class, () -> Simulation.restore(new WorldState(1, initial.seed(), 0, 44,
                initial.width(), initial.height(), initial.blockedCells(), initial.agents(), initial.settlement(),
                initial.resourceNodes(), initial.ledger(), initial.history())));
        List<AgentState> missingTarget = new ArrayList<>(initial.agents());
        missingTarget.set(0, withTask(missingTarget.getFirst(), Task.GATHER_WOOD, "missing-node", 0));
        assertThrows(IllegalArgumentException.class, () -> Simulation.restore(copy(initial, missingTarget, initial.settlement(),
                initial.resourceNodes(), initial.blockedCells(), initial.ledger())));
    }

    @Test
    void invalidPopulationAndNegativeAdvanceAreRejectedWithoutMutation() {
        assertThrows(IllegalArgumentException.class, () -> Simulation.create(1, 0));
        assertThrows(IllegalArgumentException.class, () -> Simulation.create(1, 101));
        Simulation simulation = Simulation.create(42, 10);
        WorldState before = simulation.state();
        assertThrows(IllegalArgumentException.class, () -> simulation.advance(-1));
        assertEquals(before, simulation.state());
        simulation.advance(0);
        assertEquals(before, simulation.state());
    }

    private static AgentState withTask(AgentState agent, Task task, String target, int progress) {
        return new AgentState(agent.id(), agent.name(), agent.position(), agent.hunger(), agent.thirst(), agent.fatigue(),
                agent.health(), task, target, progress, 0, agent.carrying(), agent.decisions(), "Test task");
    }

    private static WorldState copy(WorldState original, List<AgentState> agents, SettlementState settlement,
                                   List<ResourceNode> nodes, List<Position> blocked, ResourceLedger ledger) {
        return new WorldState(original.schemaVersion(), original.seed(), original.tick(), original.nextEventId(),
                original.width(), original.height(), blocked, agents, settlement, nodes, ledger, original.history());
    }

    private static void assertConservation(WorldState state) {
        long wood = state.settlement().stock().wood();
        long food = state.settlement().stock().food();
        long water = state.settlement().stock().water();
        for (AgentState agent : state.agents()) {
            wood += agent.carrying().wood(); food += agent.carrying().food(); water += agent.carrying().water();
            assertTrue(agent.carrying().wood() >= 0 && agent.carrying().food() >= 0 && agent.carrying().water() >= 0);
        }
        for (ResourceNode node : state.resourceNodes()) {
            assertTrue(node.amount() >= 0);
            switch (node.type()) { case WOOD -> wood += node.amount(); case FOOD -> food += node.amount(); case WATER -> water += node.amount(); }
        }
        if (state.settlement().construction() != null) wood += state.settlement().construction().woodReserved();
        ResourceLedger ledger = state.ledger();
        assertEquals(ledger.initialWood(), wood + ledger.woodUsedForConstruction());
        assertEquals(ledger.initialFood() + ledger.foodProduced(), food + ledger.foodConsumed());
        assertEquals(ledger.initialWater(), water + ledger.waterConsumed() + ledger.waterUsedForFarming());
        assertEquals(ledger.foodProduced(), 3 * ledger.waterUsedForFarming());
        assertEquals(ledger.woodUsedForConstruction(), state.settlement().buildings().stream()
                .mapToLong(building -> building.type().woodCost()).sum());
    }
}
