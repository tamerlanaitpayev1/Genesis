package dev.genesis.core.factory.transport;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

class BeltLanesTest {
    @Test
    void onlyTailsAcceptCargoAndEveryLegacySlotRemainsRecoverable() {
        assertArrayEquals(new int[]{0, 2, 4, 6}, BeltLanes.laneSlots(0));
        assertArrayEquals(new int[]{1, 3, 5, 7}, BeltLanes.laneSlots(1));
        assertArrayEquals(new int[]{6, 7}, BeltLanes.insertionSlots());
        var active = new HashSet<Integer>();
        for (int lane = 0; lane < 2; lane++) {
            int[] cells = BeltLanes.laneSlots(lane);
            assertEquals(BeltLanes.headSlot(lane), cells[0]);
            assertEquals(BeltLanes.tailSlot(lane), cells[cells.length - 1]);
            for (int cell : cells) {
                assertTrue(active.add(cell), "Two lanes shared an inventory cell");
                assertEquals(lane, BeltLanes.laneOfSlot(cell));
            }
        }
        assertEquals(8, active.size());
        int[] extraction = BeltLanes.extractionSlots();
        assertEquals(27, extraction.length);
        for (int slot = 0; slot < 27; slot++) {
            assertEquals(slot, extraction[slot], "Saved contents became inaccessible");
            if (slot >= 8) assertEquals(-1, BeltLanes.laneOfSlot(slot), "Overflow was silently reassigned to a lane");
        }
        assertEquals(8, BeltLanes.SLOT_CAPACITY);
    }

    @Test
    void callersCannotMutateFutureLayoutResults() {
        int[] lane = BeltLanes.laneSlots(0), inputs = BeltLanes.insertionSlots(), outputs = BeltLanes.extractionSlots();
        Arrays.fill(lane, 26); Arrays.fill(inputs, 8); Arrays.fill(outputs, 0);
        assertArrayEquals(new int[]{0, 2, 4, 6}, BeltLanes.laneSlots(0));
        assertArrayEquals(new int[]{6, 7}, BeltLanes.insertionSlots());
        assertEquals(26, BeltLanes.extractionSlots()[26]);
    }

    @Test
    void straightLanesStaySeparateAndOpposedBeltsNeverAcceptCargo() {
        for (int heading = 0; heading < 4; heading++) for (int lane = 0; lane < 2; lane++) {
            for (int mask = 0; mask < 16; mask++) {
                assertEquals(OptionalInt.of(lane), BeltLanes.destinationLane(lane, heading, heading, mask));
                assertTrue(BeltLanes.destinationLane(lane, (heading + 2) % 4, heading, mask).isEmpty());
            }
        }
    }

    @Test
    void northFacingTurnsPreserveLanesButJunctionsLoadOnlyTheirNearSide() {
        int north = 0, east = 1, south = 2, west = 3;
        for (int lane = 0; lane < 2; lane++) {
            assertEquals(OptionalInt.of(lane), BeltLanes.destinationLane(lane, east, north, 1 << west));
            assertEquals(OptionalInt.of(lane), BeltLanes.destinationLane(lane, west, north, 1 << east));
            assertEquals(OptionalInt.of(0), BeltLanes.destinationLane(lane, east, north, (1 << west) | (1 << south)));
            assertEquals(OptionalInt.of(1), BeltLanes.destinationLane(lane, west, north, (1 << east) | (1 << south)));
            // Two lateral upstreams are a merge, even without an aligned rear belt.
            assertEquals(OptionalInt.of(0), BeltLanes.destinationLane(lane, east, north, (1 << east) | (1 << west)));
            assertEquals(OptionalInt.of(1), BeltLanes.destinationLane(lane, west, north, (1 << east) | (1 << west)));
            // A missing observation cannot falsely prove that an input is a sole turn.
            assertEquals(OptionalInt.of(0), BeltLanes.destinationLane(lane, east, north, 0));
            assertEquals(OptionalInt.of(1), BeltLanes.destinationLane(lane, west, north, 0));
        }
        assertEquals(OptionalInt.of(0), BeltLanes.laneForSide(north, west));
        assertEquals(OptionalInt.of(1), BeltLanes.laneForSide(north, east));
        assertTrue(BeltLanes.laneForSide(north, north).isEmpty());
        assertTrue(BeltLanes.laneForSide(north, south).isEmpty());
    }

    @Test
    void rotatingTheWholeJunctionCannotChangeItsLanePolicy() {
        for (int lane = 0; lane < 2; lane++) for (int incoming = 0; incoming < 4; incoming++) {
            for (int target = 0; target < 4; target++) for (int mask = 0; mask < 16; mask++) {
                var expected = BeltLanes.destinationLane(lane, incoming, target, mask);
                for (int rotation = 0; rotation < 4; rotation++) {
                    int rotatedMask = 0;
                    for (int side = 0; side < 4; side++) {
                        if ((mask & (1 << side)) != 0) rotatedMask |= 1 << ((side + rotation) % 4);
                    }
                    assertEquals(expected, BeltLanes.destinationLane(lane, (incoming + rotation) % 4,
                            (target + rotation) % 4, rotatedMask), "Rotated junction changed the selected lane");
                }
            }
        }
        for (int heading = 0; heading < 4; heading++) {
            assertEquals(OptionalInt.of(0), BeltLanes.laneForSide(heading, (heading + 3) % 4));
            assertEquals(OptionalInt.of(1), BeltLanes.laneForSide(heading, (heading + 1) % 4));
            assertTrue(BeltLanes.laneForSide(heading, heading).isEmpty());
            assertTrue(BeltLanes.laneForSide(heading, (heading + 2) % 4).isEmpty());
        }
    }

    @Test
    void malformedDirectionsLanesSlotsAndMasksAreRejectedInsteadOfWrapped() {
        for (int lane : new int[]{-1, 2, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.laneSlots(lane));
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.headSlot(lane));
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.tailSlot(lane));
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.destinationLane(lane, 0, 0, 4));
        }
        for (int value : new int[]{-1, 4, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.laneForSide(value, 0));
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.laneForSide(0, value));
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.destinationLane(0, value, 0, 4));
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.destinationLane(0, 0, value, 4));
        }
        for (int slot : new int[]{-1, 27, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.laneOfSlot(slot));
        }
        for (int mask : new int[]{-1, 16, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> BeltLanes.destinationLane(0, 0, 0, mask));
        }
    }
}
