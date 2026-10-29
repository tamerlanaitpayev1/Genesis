package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV3;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Small declared fixtures only. No training/evaluation seeds, native simulation, or full Minecraft physics claim. */
class SyntheticStepWorldTest {
    private static final Position START = new Position(0, 64, 0);
    private static Set<Position> rectangle(int maxX, int maxZ) {
        var result = new HashSet<Position>();
        for (int x = 0; x <= maxX; x++) for (int z = 0; z <= maxZ; z++) result.add(new Position(x, 64, z));
        return Set.copyOf(result);
    }
    private static Function<Position, String> blocks(Map<Position, String> overrides) {
        return p -> overrides.getOrDefault(p, p.y() == 63 ? "minecraft:dirt" : "minecraft:air");
    }

    @Test void actualOfferedBarrelStepUpAndDownMoveTheBodyAndPayBothEdgesWithoutCreatingResources() {
        var world = new SyntheticStepWorld(17, 0); var before = world.observe(false);
        var top = new Position(world.barrel.x(), 65, world.barrel.z());
        var up = CandidatePolicyV3.candidates(before).stream().filter(action -> action.kind() == Kind.MOVE && top.equals(action.target()))
                .findFirst().orElseThrow();
        world.execute(before, up, "step-fixture");
        assertEquals("COMPLETED", world.lastOutcome().result()); assertEquals("MOVE_COMPLETED", world.lastReason());
        assertEquals(before.position(), world.lastOutcome().before().body().position()); assertEquals(top, world.lastOutcome().after().position());
        assertEquals(before.tick() + 12, world.lastOutcome().after().tick());
        assertEquals(1, world.metrics().get("completedMoves"));
        assertTrue(world.lastResourceDeltas().values().stream().allMatch(Map::isEmpty));
        var raised = world.observe(false);
        var down = CandidatePolicyV3.candidates(raised).stream().filter(action -> action.kind() == Kind.MOVE && world.origin.equals(action.target()))
                .findFirst().orElseThrow();
        world.execute(raised, down, "step-fixture");
        assertEquals("COMPLETED", world.lastOutcome().result()); assertEquals(world.origin, world.lastOutcome().after().position());
        assertEquals(before.tick() + 24, world.lastOutcome().after().tick());
        assertEquals(2, world.metrics().get("completedMoves")); assertEquals(1, world.metrics().get("repeatMoveEndpoints"));
        assertEquals(Map.of(SyntheticStepWorld.PICK, 1), world.metrics().get("cargo"));
        assertEquals(Map.of(), world.metrics().get("produced")); assertEquals(Map.of(), world.metrics().get("consumed"));
        assertTrue(world.lastResourceDeltas().values().stream().allMatch(Map::isEmpty));
        var ended = world.observe(false);
        assertEquals(2, ended.memory().episodes().size()); assertEquals(2, ended.spatialMemory().cells().size());
        assertTrue(ended.spatialMemory().cells().stream().allMatch(cell -> cell.visitCount() == 1));
        assertEquals(2, ended.spatialMemory().lastProcessedSequence()); world.assertBalance();
    }

    @Test void ascentRequiresDestinationHeadAndRaisedHeadAboveTheSource() {
        var columns = rectangle(1, 0); var top = new Position(1, 65, 0);
        var cells = new HashMap<Position, String>(); cells.put(new Position(1, 64, 0), "minecraft:barrel");
        assertEquals(1, SyntheticStepWorld.routeDistance(START, top, columns, blocks(cells)));
        assertTrue(SyntheticStepWorld.stepAllowed(START, top, columns, blocks(cells)));
        cells.put(new Position(1, 66, 0), "minecraft:bedrock");
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, top, columns, blocks(cells)));
        cells.remove(new Position(1, 66, 0)); cells.put(new Position(0, 66, 0), "minecraft:bedrock");
        assertFalse(SyntheticStepWorld.stepAllowed(START, top, columns, blocks(cells)));
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, top, columns, blocks(cells)));
    }

    @Test void descentChecksUpperSweepAndNeverFallsOrTeleportsPastOneBlock() {
        var columns = rectangle(2, 0); var high = new Position(0, 65, 0); var low = new Position(1, 64, 0);
        var cells = new HashMap<Position, String>(); cells.put(START, "minecraft:barrel");
        assertEquals(1, SyntheticStepWorld.routeDistance(high, low, columns, blocks(cells)));
        cells.put(new Position(1, 66, 0), "minecraft:bedrock");
        assertFalse(SyntheticStepWorld.stepAllowed(high, low, columns, blocks(cells)));
        assertEquals(-1, SyntheticStepWorld.routeDistance(high, low, columns, blocks(cells)));
        cells.remove(new Position(1, 66, 0));
        assertFalse(SyntheticStepWorld.stepAllowed(high, new Position(2, 64, 0), columns, blocks(cells)));
        assertFalse(SyntheticStepWorld.stepAllowed(high, new Position(1, 63, 0), columns, blocks(cells)));
        assertFalse(SyntheticStepWorld.stepAllowed(low, new Position(1, 65, 0), columns, blocks(cells)));
        assertEquals(-1, SyntheticStepWorld.routeDistance(high, new Position(1, 63, 0), columns, blocks(cells)));
    }

    @Test void diagonalCornersAndVerticalDiagonalsCannotCutThroughBlockingColumns() {
        var columns = rectangle(1, 1); var diagonal = new Position(1, 64, 1);
        var cells = new HashMap<Position, String>();
        assertEquals(1, SyntheticStepWorld.routeDistance(START, diagonal, columns, blocks(cells)));
        cells.put(new Position(1, 64, 0), "minecraft:barrel");
        assertFalse(SyntheticStepWorld.stepAllowed(START, diagonal, columns, blocks(cells)));
        assertEquals(2, SyntheticStepWorld.routeDistance(START, diagonal, columns, blocks(cells)));
        cells.put(new Position(1, 65, 0), "minecraft:bedrock");
        cells.put(new Position(0, 64, 1), "minecraft:bedrock"); cells.put(new Position(0, 65, 1), "minecraft:bedrock");
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, diagonal, columns, blocks(cells)));
        var raised = new HashMap<Position, String>(); raised.put(diagonal, "minecraft:barrel");
        var raisedDiagonal = new Position(1, 65, 1);
        assertFalse(SyntheticStepWorld.stepAllowed(START, raisedDiagonal, columns, blocks(raised)));
        assertEquals(2, SyntheticStepWorld.routeDistance(START, raisedDiagonal, columns, blocks(raised)));
    }

    @Test void twoBlockWallFiniteBoundsMissingSupportAndUnsafeBodiesRemainUnreachable() {
        var columns = rectangle(2, 0); var far = new Position(2, 64, 0);
        var wall = Map.of(new Position(1, 64, 0), "minecraft:bedrock", new Position(1, 65, 0), "minecraft:bedrock");
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, far, columns, blocks(wall)));
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, far, Set.of(START, far), blocks(Map.of())));
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, new Position(3, 64, 0), columns, blocks(Map.of())));
        for (String body : Set.of("minecraft:water", "minecraft:lava", "minecraft:fire", "minecraft:sweet_berry_bush"))
            assertEquals(-1, SyntheticStepWorld.routeDistance(START, far, columns, blocks(Map.of(far, body))));
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, far, columns, blocks(Map.of(new Position(2, 63, 0), "minecraft:air"))));
        assertEquals(-1, SyntheticStepWorld.routeDistance(START, far, columns, blocks(Map.of(new Position(2, 63, 0), "minecraft:oak_slab"))));
        assertThrows(IllegalArgumentException.class, () -> SyntheticStepWorld.routeDistance(START, far, rectangle(225, 0), blocks(Map.of())));
    }

    @Test void fullyFlatDistancesKeepTheOriginalEightNeighborStepLengths() {
        var columns = rectangle(4, 4);
        for (int x = 0; x <= 4; x++) for (int z = 0; z <= 4; z++) {
            var target = new Position(x, 64, z);
            assertEquals(Math.max(x, z), SyntheticStepWorld.routeDistance(START, target, columns, blocks(Map.of())));
        }
    }

    @Test void stationaryActionsPreserveGrassWorldObservationsRewardsNeedsAndLedgersForBothSensors() {
        for (int family = 0; family < 3; family++) {
            var old = new SyntheticGrassWorld(23, family); var steps = new SyntheticStepWorld(23, family); var random = new Random(17 + family);
            for (int index = 0; index < 20; index++) {
                boolean oldSensor = index % 2 == 0; var before = old.observe(oldSensor); var actual = steps.observe(oldSensor);
                assertEquals(before, actual);
                var choices = CandidatePolicyV3.candidates(before).stream().filter(action -> action.kind() != Kind.MOVE && action.kind() != Kind.HARVEST).toList();
                var action = choices.get(random.nextInt(choices.size()));
                double expected = old.execute(before, action, "stationary-parity"); double reward = steps.execute(actual, action, "stationary-parity");
                assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(reward));
                assertEquals(old.metrics(), steps.metrics()); assertEquals(old.observe(oldSensor), steps.observe(oldSensor));
                assertEquals(old.lastOutcome(), steps.lastOutcome()); assertEquals(old.lastResourceDeltas(), steps.lastResourceDeltas());
                old.assertBalance(); steps.assertBalance();
            }
        }
    }
}
