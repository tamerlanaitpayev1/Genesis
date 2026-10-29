package dev.genesis.core.mechanics;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Bounded horizontal connectivity and instantaneous power; the adapter proves actual blocks and water. */
public final class MechanicalNetwork {
    public static final int MAX_NODES = 128;
    public static final int WATER_CAPACITY = 8;
    public static final int SAWMILL_LOAD = 4;

    public record Cell(int x, int y, int z) implements Comparable<Cell> {
        @Override public int compareTo(Cell other) {
            int compared = Integer.compare(x, other.x);
            if (compared == 0) compared = Integer.compare(y, other.y);
            if (compared == 0) compared = Integer.compare(z, other.z);
            return compared;
        }
    }

    public enum Kind {
        SHAFT_X, SHAFT_Z, GEARBOX, SAWMILL;

        private boolean opens(Direction direction) {
            return switch (this) {
                case SHAFT_X -> direction.dx != 0;
                case SHAFT_Z -> direction.dz != 0;
                case GEARBOX, SAWMILL -> true;
            };
        }
    }

    /** Water cells are observations supplied by the adapter; shared cells provide capacity once. */
    public record Node(Kind kind, Set<Cell> waterSources) {
        public Node {
            Objects.requireNonNull(kind, "kind");
            waterSources = immutableCells(waterSources, "water sources");
        }
    }

    /** Only the root component is represented. Unknown boundaries disable work, not diagnostic counts. */
    public record Report(Set<Cell> connected, Set<Cell> sourceCells, Set<Cell> machines,
                         boolean assembled, boolean complete) {
        public Report {
            connected = immutableCells(connected, "connected cells");
            sourceCells = immutableCells(sourceCells, "source cells");
            machines = immutableCells(machines, "machines");
            if (!connected.containsAll(machines)) throw new IllegalArgumentException("Machines must belong to the connected component");
        }

        public long capacity() { return Math.multiplyExact((long) sourceCells.size(), WATER_CAPACITY); }
        public long load() { return Math.multiplyExact((long) machines.size(), SAWMILL_LOAD); }
        public boolean powered() { return assembled && complete && balance().powered(); }
        public boolean overloaded() { return balance().overloaded(); }
        private MechanicalPower.Balance balance() { return MechanicalPower.evaluate(capacity(), load()); }
    }

    private enum Direction {
        EAST(1, 0), WEST(-1, 0), SOUTH(0, 1), NORTH(0, -1);
        private final int dx;
        private final int dz;

        Direction(int dx, int dz) { this.dx = dx; this.dz = dz; }

        private Direction opposite() {
            return switch (this) {
                case EAST -> WEST;
                case WEST -> EAST;
                case SOUTH -> NORTH;
                case NORTH -> SOUTH;
            };
        }

        private Cell neighbor(Cell cell) {
            long x = (long) cell.x + dx;
            long z = (long) cell.z + dz;
            if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) return null;
            return new Cell((int) x, cell.y, (int) z);
        }
    }

    private MechanicalNetwork() { }

    public static Report assess(Map<Cell, Node> nodes, Cell root, boolean complete) {
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(root, "root");
        if (nodes.size() > MAX_NODES) throw new IllegalArgumentException("Mechanical network exceeds " + MAX_NODES + " nodes");
        Map<Cell, Node> observed = new TreeMap<>();
        nodes.forEach((cell, node) -> observed.put(Objects.requireNonNull(cell, "node cell"), Objects.requireNonNull(node, "node")));
        Node rootNode = observed.get(root);
        if (rootNode == null) return new Report(Set.of(), Set.of(), Set.of(), false, complete);

        Set<Cell> connected = new TreeSet<>();
        Set<Cell> sources = new TreeSet<>();
        Set<Cell> machines = new TreeSet<>();
        var pending = new ArrayDeque<Cell>();
        connected.add(root);
        pending.add(root);
        boolean transmission = false;
        while (!pending.isEmpty()) {
            Cell current = pending.removeFirst();
            Node node = observed.get(current);
            sources.addAll(node.waterSources());
            if (node.kind() == Kind.SAWMILL) machines.add(current);
            else transmission = true;
            for (Direction direction : Direction.values()) {
                if (!node.kind().opens(direction)) continue;
                Cell neighbor = direction.neighbor(current);
                if (neighbor == null) continue;
                Node other = observed.get(neighbor);
                if (other != null && other.kind().opens(direction.opposite()) && connected.add(neighbor)) pending.addLast(neighbor);
            }
        }
        return new Report(connected, sources, machines, rootNode.kind() == Kind.SAWMILL && transmission, complete);
    }

    private static Set<Cell> immutableCells(Set<Cell> cells, String name) {
        Objects.requireNonNull(cells, name);
        Set<Cell> result = new TreeSet<>();
        for (Cell cell : cells) result.add(Objects.requireNonNull(cell, name + " element"));
        return Collections.unmodifiableSet(result);
    }
}
