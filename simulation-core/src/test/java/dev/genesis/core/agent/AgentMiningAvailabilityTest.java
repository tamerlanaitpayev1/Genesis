package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static dev.genesis.core.agent.AgentMiningAvailability.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentMiningAvailabilityTest {
    private static final Position HOME = new Position(0, 64, 0);
    @Test void onlyVisibleMineralsAreProbedNearestFirstAtMostEightWithStableTieBreaking() {
        var cells = new ArrayList<SeenBlock>();
        for (int i = -6; i <= 6; i++) cells.add(new SeenBlock(new Position(i, 63, 0), i % 2 == 0 ? "minecraft:coal_ore" : "minecraft:stone"));
        cells.add(new SeenBlock(new Position(0, 64, 1), "minecraft:air"));
        Collections.reverse(cells); var original = List.copyOf(cells); var probed = new ArrayList<Position>();
        var decorated = decorate(cells, HOME, cell -> { probed.add(cell.position()); return Status.AVAILABLE; });
        assertEquals(List.of(0, -1, 1, -2, 2, -3, 3, -4), probed.stream().map(Position::x).toList());
        assertEquals(8, probed.size()); assertEquals(8, decorated.stream().filter(c -> status(c) == Status.AVAILABLE).count());
        assertEquals(5, decorated.stream().filter(AgentMiningAvailability::target).filter(c -> status(c) == Status.UNKNOWN).count());
        assertEquals(original, cells); assertEquals(original.stream().map(SeenBlock::position).toList(), decorated.stream().map(SeenBlock::position).toList());
        assertSame(original.getFirst(), decorated.getFirst()); // Non-mineral air object is retained.
        assertThrows(UnsupportedOperationException.class, () -> decorated.clear());
        var reversed = new ArrayList<>(cells); Collections.reverse(reversed); var secondProbes = new ArrayList<Position>();
        decorate(reversed, HOME, c -> { secondProbes.add(c.position()); return Status.UNKNOWN; });
        assertEquals(probed, secondProbes);
    }
    @Test void unknownAndNonMineralMarkersDoNotInventAnUnavailableOre() {
        var p = new Position(1, 64, 0);
        for (String value : List.of("unknown", "future", "UNAVAILABLE"))
            assertEquals(Status.UNKNOWN, status(new SeenBlock(p, "minecraft:coal_ore", Map.of(PROPERTY, value))));
        assertThrows(IllegalArgumentException.class,
                () -> new SeenBlock(p, "minecraft:coal_ore", Map.of(PROPERTY, "")));
        assertEquals(Status.UNKNOWN, status(new SeenBlock(p, "minecraft:oak_log", Map.of(PROPERTY, "unavailable"))));
        assertEquals(Status.UNKNOWN, status(null));
        assertEquals(Status.UNAVAILABLE, status(new SeenBlock(p, "minecraft:coal_ore", Map.of(PROPERTY, "unavailable"))));
        assertEquals(Status.UNKNOWN, status(new SeenBlock(p, "minecraft:coal_ore")));
    }
    @Test void overwritesOnlyOwnMineralMarkerAndDoesNotProbeAnEmptyOrNonMineralView() {
        var old = new SeenBlock(HOME, "minecraft:coal_ore", Map.of("native", "kept", PROPERTY, "unavailable"));
        var result = decorate(List.of(old), HOME, c -> Status.UNKNOWN).getFirst();
        assertEquals(Map.of("native", "kept", PROPERTY, "unknown"), result.properties());
        var calls = new AtomicInteger();
        assertTrue(decorate(List.of(), HOME, c -> { calls.incrementAndGet(); return Status.AVAILABLE; }).isEmpty());
        var air = new SeenBlock(HOME, "minecraft:air");
        assertEquals(List.of(air), decorate(List.of(air), HOME, c -> { calls.incrementAndGet(); return Status.AVAILABLE; }));
        assertEquals(0, calls.get());
    }
    @Test void boundsDuplicatesNullsAndInterruptionRejectBeforeWorldProbes() {
        var calls = new AtomicInteger(); var cell = new SeenBlock(HOME, "minecraft:coal_ore");
        java.util.function.Function<SeenBlock, Status> probe = c -> { calls.incrementAndGet(); return Status.UNKNOWN; };
        assertThrows(IllegalArgumentException.class, () -> decorate(Collections.nCopies(65, cell), HOME, probe));
        assertThrows(IllegalArgumentException.class, () -> decorate(List.of(cell, cell), HOME, probe));
        assertThrows(IllegalArgumentException.class, () -> decorate(java.util.Arrays.asList(cell, null), HOME, probe));
        try { Thread.currentThread().interrupt(); assertThrows(CancellationException.class, () -> decorate(List.of(cell), HOME, probe)); }
        finally { Thread.interrupted(); }
        assertEquals(0, calls.get());
    }
}
