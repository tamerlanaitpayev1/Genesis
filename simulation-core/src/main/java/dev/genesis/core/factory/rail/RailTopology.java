package dev.genesis.core.factory.rail;

import java.util.List;

/** Reciprocal endpoints of the ten ordinary Minecraft rail shapes, without Minecraft classes. */
public final class RailTopology {
    private RailTopology() { }
    public record Cell(int x, int y, int z) {
        public Cell offset(int heading, int dy) {
            checkHeading(heading);
            return new Cell(x + (heading == 1 ? 1 : heading == 3 ? -1 : 0), y + dy,
                    z + (heading == 2 ? 1 : heading == 0 ? -1 : 0));
        }
    }
    public record Port(int heading, int rise) { }
    public enum Shape {
        NORTH_SOUTH(0, 0, 2, 0), EAST_WEST(1, 0, 3, 0),
        ASCENDING_EAST(1, 1, 3, 0), ASCENDING_WEST(1, 0, 3, 1),
        ASCENDING_NORTH(0, 1, 2, 0), ASCENDING_SOUTH(0, 0, 2, 1),
        SOUTH_EAST(2, 0, 1, 0), SOUTH_WEST(2, 0, 3, 0),
        NORTH_WEST(0, 0, 3, 0), NORTH_EAST(0, 0, 1, 0);
        private final List<Port> ports;
        Shape(int a, int ar, int b, int br) { ports = List.of(new Port(a, ar), new Port(b, br)); }
        public List<Port> ports() { return ports; }
    }
    public static boolean connected(Cell from, Shape first, Cell to, Shape second) {
        if (from == null || to == null || first == null || second == null) return false;
        for (Port a : first.ports()) for (Port b : second.ports())
            if (b.heading() == (a.heading() + 2) % 4 && from.offset(a.heading(), a.rise() - b.rise()).equals(to)) return true;
        return false;
    }
    public static int fuelForEdges(int edges) {
        if (edges < 0 || edges > 255) throw new IllegalArgumentException("Rail leg must contain at most 256 cells");
        return Math.max(1, (edges + 63) / 64);
    }
    private static void checkHeading(int value) {
        if (value < 0 || value > 3) throw new IllegalArgumentException("Cardinal heading must be 0..3");
    }
}
