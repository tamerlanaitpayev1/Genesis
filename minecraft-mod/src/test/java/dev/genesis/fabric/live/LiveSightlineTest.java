package dev.genesis.fabric.live;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LiveSightlineTest {
    private record Chunk(int x, int z) { }

    @Test void loadedEndpointsDoNotPermitRayThroughAnUnloadedIntermediateChunk() {
        Set<Chunk> checked = new HashSet<>();
        assertFalse(LiveSightline.loaded(8, 8, 40, 40, (x, z) -> {
            checked.add(new Chunk(x, z));
            return x != 1 || z != 1;
        }));
        assertTrue(checked.contains(new Chunk(1, 1)), "The intermediate missing chunk was not inspected");
        assertFalse(LiveSightline.loaded(8, 8, 40, 40,
                (x, z) -> x == 0 && z == 0 || x == 2 && z == 2),
                "Knowing only the two endpoint chunks is insufficient");
    }

    @Test void conservativeBoundingRectangleChecksOffDiagonalCellsToo() {
        assertFalse(LiveSightline.loaded(8, 8, 40, 40, (x, z) -> x != 0 || z != 2));
        assertTrue(LiveSightline.loaded(8, 8, 40, 40, (x, z) -> true));
    }

    @Test void negativeCoordinatesUseFloorInsteadOfTruncationTowardZero() {
        Set<Chunk> checked = new HashSet<>();
        assertTrue(LiveSightline.loaded(-17.0, -17.0, -1.1, -1.1, (x, z) -> {
            checked.add(new Chunk(x, z)); return true;
        }));
        assertEquals(Set.of(new Chunk(-2, -2), new Chunk(-2, -1), new Chunk(-1, -2), new Chunk(-1, -1)), checked);
    }

    @Test void oneBlockMarginChecksBothSidesOfTheOriginAndChunkBoundary() {
        Set<Chunk> origin = new HashSet<>();
        assertTrue(LiveSightline.loaded(-0.1, -0.1, 0.1, 0.1, (x, z) -> {
            origin.add(new Chunk(x, z)); return true;
        }));
        assertEquals(Set.of(new Chunk(-1, -1), new Chunk(-1, 0), new Chunk(0, -1), new Chunk(0, 0)), origin);
        assertFalse(LiveSightline.loaded(15.5, 8, 15.5, 8, (x, z) -> x == 0),
                "A position beside a chunk boundary omitted its one-block safety margin");
    }

    @Test void malformedRemoteAndOversizedInputsAreRejectedBeforeQueryingLoadedChunks() {
        double[][] invalid = {
                {Double.NaN, 0, 0, 0}, {0, Double.NaN, 0, 0}, {0, 0, Double.NaN, 0}, {0, 0, 0, Double.NaN},
                {Double.POSITIVE_INFINITY, 0, 0, 0}, {0, 0, 0, Double.NEGATIVE_INFINITY},
                {30_000_000, 0, 29_999_999, 0}, {-30_000_001, 0, -30_000_000, 0},
                {0, 29_999_999, 0, 30_000_000}, {0, -30_000_000, 0, -30_000_001},
                {0, 0, 64.0001, 0}, {0, 0, -64.0001, 0}, {0, 0, 0, 64.0001}, {0, 0, 0, -64.0001}
        };
        AtomicInteger calls = new AtomicInteger();
        for (double[] ray : invalid)
            assertFalse(LiveSightline.loaded(ray[0], ray[1], ray[2], ray[3], (x, z) -> {
                calls.incrementAndGet(); return true;
            }), "Invalid sightline was accepted");
        assertEquals(0, calls.get(), "Rejected sightlines reached world queries");
    }

    @Test void maximalPermittedRectangleUsesAtMostThirtySixUniqueQueries() {
        AtomicInteger calls = new AtomicInteger();
        Set<Chunk> checked = new HashSet<>();
        assertTrue(LiveSightline.loaded(15.5, 15.5, 79.5, 79.5, (x, z) -> {
            calls.incrementAndGet(); checked.add(new Chunk(x, z)); return true;
        }));
        assertEquals(36, calls.get());
        assertEquals(calls.get(), checked.size(), "A chunk was queried repeatedly");
    }

    @Test void loadedLocalPointAndReversedSegmentAreAcceptedWithSameBoundedQueries() {
        AtomicInteger calls = new AtomicInteger();
        assertTrue(LiveSightline.loaded(8, 8, 8, 8, (x, z) -> {
            calls.incrementAndGet(); return x == 0 && z == 0;
        }));
        assertEquals(1, calls.get());
        Set<Chunk> forward = new HashSet<>(), backward = new HashSet<>();
        assertTrue(LiveSightline.loaded(-7, 12, 31, -15, (x, z) -> { forward.add(new Chunk(x, z)); return true; }));
        assertTrue(LiveSightline.loaded(31, -15, -7, 12, (x, z) -> { backward.add(new Chunk(x, z)); return true; }));
        assertEquals(forward, backward);
        assertTrue(forward.size() <= 36);
    }
}
