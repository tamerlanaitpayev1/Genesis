package dev.genesis.core.factory.environment;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.genesis.core.factory.environment.PollutionGrid.*;

class PollutionGridTest {
    @Test void diffusionIsOrderIndependentAndEveryUnitHasAnAccount() {
        Tile origin = new Tile(0, 0);
        var state = emit(State.empty(), origin, 160);
        var neighbors = List.of(new Tile(1, 0), new Tile(0, 1), new Tile(-1, 0), new Tile(0, -1));
        var reverse = new ArrayList<>(neighbors); Collections.reverse(reverse);
        assertEquals(diffuse(state, origin, neighbors), diffuse(state, origin, reverse));
        state = diffuse(state, origin, neighbors);
        assertEquals(120, state.at(origin)); assertEquals(160, state.airborne());
        state = absorb(state, origin, 200);
        assertEquals(0, state.at(origin)); assertEquals(120, state.absorbed()); assertEquals(40, state.airborne());
        assertThrows(UnsupportedOperationException.class, () -> State.empty().tiles().put(origin, 1));
    }
    @Test void finiteCapacityAccountsForEscapedEmissionAndNeverErasesDiffusionMass() {
        var tiles = new TreeMap<Tile, Integer>();
        for (int i = 0; i < MAX_TILES; i++) tiles.put(new Tile(i, 0), 100);
        var state = new State(tiles, MAX_TILES * 100L, 0, 0);
        var full = emit(state, new Tile(0, 1), 29);
        assertEquals(29, full.escaped()); assertEquals(MAX_TILES, full.tiles().size());
        assertEquals(full, diffuse(full, new Tile(0, 0), List.of(new Tile(0, 1))));
        var saturated = emit(State.empty(), new Tile(-1, -1), MAX_CONCENTRATION);
        saturated = emit(saturated, new Tile(-1, -1), 7);
        assertEquals(7, saturated.escaped()); assertEquals(MAX_CONCENTRATION, saturated.airborne());
    }
    @Test void rejectsCorruptAccountingCoordinatesAndUnboundedNeighborhoods() {
        assertThrows(IllegalArgumentException.class, () -> new State(Map.of(new Tile(0, 0), 1), 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new State(Map.of(new Tile(0, 0), 0), 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Tile(Integer.MIN_VALUE, 0));
        assertThrows(IllegalArgumentException.class, () -> emit(State.empty(), new Tile(0, 0), -1));
        assertThrows(IllegalArgumentException.class, () -> diffuse(State.empty(), new Tile(0, 0), List.of(new Tile(2, 0))));
        var max = new State(Map.of(), Long.MAX_VALUE, Long.MAX_VALUE, 0);
        assertThrows(ArithmeticException.class, () -> emit(max, new Tile(0, 0), 1));
    }
    @Test void continuousAndSnapshotRebuiltSimulationAgreeWithoutHiddenCursor() {
        State continuous = State.empty(), resumed = State.empty(); Tile origin = new Tile(0, 0);
        for (int step = 0; step < 100; step++) {
            continuous = absorb(diffuse(emit(continuous, origin, 9), origin, List.of(new Tile(1, 0))), origin, 2);
            resumed = new State(resumed.tiles(), resumed.emitted(), resumed.absorbed(), resumed.escaped());
            resumed = absorb(diffuse(emit(resumed, origin, 9), origin, List.of(new Tile(1, 0))), origin, 2);
        }
        assertEquals(continuous, resumed); assertEquals(900, continuous.emitted()); assertEquals(200, continuous.absorbed());
    }
}
