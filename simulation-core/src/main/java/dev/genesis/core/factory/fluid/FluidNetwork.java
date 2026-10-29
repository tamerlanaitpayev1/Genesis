package dev.genesis.core.factory.fluid;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;

/** A fresh bounded component; unknown boundaries and mixed liquids never authorize a transfer. */
public final class FluidNetwork {
    public static final int MAX_NODES = 128;
    public static final int MAX_OBSERVATIONS = 1 + 6 * MAX_NODES;

    private FluidNetwork() { }

    public record Cell(int x, int y, int z) implements Comparable<Cell> {
        @Override public int compareTo(Cell other) {
            int result = Integer.compare(x, other.x);
            if (result == 0) result = Integer.compare(y, other.y);
            if (result == 0) result = Integer.compare(z, other.z);
            return result;
        }
    }

    public enum Face {
        DOWN(0, -1, 0), UP(0, 1, 0), NORTH(0, 0, -1), SOUTH(0, 0, 1), WEST(-1, 0, 0), EAST(1, 0, 0);
        private final int dx, dy, dz;
        Face(int dx, int dy, int dz) { this.dx = dx; this.dy = dy; this.dz = dz; }
        public Face opposite() {
            return switch (this) {
                case DOWN -> UP; case UP -> DOWN; case NORTH -> SOUTH;
                case SOUTH -> NORTH; case WEST -> EAST; case EAST -> WEST;
            };
        }
        public Optional<Cell> neighbor(Cell cell) {
            Objects.requireNonNull(cell, "cell");
            long x = (long) cell.x + dx, y = (long) cell.y + dy, z = (long) cell.z + dz;
            if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || y < Integer.MIN_VALUE || y > Integer.MAX_VALUE
                    || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) return Optional.empty();
            return Optional.of(new Cell((int) x, (int) y, (int) z));
        }
    }

    public record Node(String blockId, Set<Face> ports, FluidTank tank) {
        public Node {
            Objects.requireNonNull(blockId, "block id");
            if (!blockId.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) throw new IllegalArgumentException("Invalid block id");
            Objects.requireNonNull(ports, "ports");
            EnumSet<Face> copy = EnumSet.noneOf(Face.class);
            for (Face port : ports) copy.add(Objects.requireNonNull(port, "port"));
            ports = Collections.unmodifiableSet(copy);
            Objects.requireNonNull(tank, "tank");
        }
    }

    /** Undirected edges have canonical coordinate order, so loops cannot duplicate connections. */
    public record Edge(Cell first, Cell second) implements Comparable<Edge> {
        public Edge {
            Objects.requireNonNull(first, "first cell");
            Objects.requireNonNull(second, "second cell");
            if (first.equals(second)) throw new IllegalArgumentException("A pipe cannot connect to itself");
            if (first.compareTo(second) > 0) { Cell swap = first; first = second; second = swap; }
        }
        @Override public int compareTo(Edge other) {
            int result = first.compareTo(other.first);
            return result == 0 ? second.compareTo(other.second) : result;
        }
    }

    public record Snapshot(Map<Cell, Node> nodes, List<Edge> edges, boolean complete) {
        public Snapshot {
            Objects.requireNonNull(nodes, "nodes");
            if (nodes.size() > MAX_NODES) throw new IllegalArgumentException("Fluid component exceeds node limit");
            TreeMap<Cell, Node> copy = new TreeMap<>();
            nodes.forEach((cell, node) -> copy.put(Objects.requireNonNull(cell, "cell"), Objects.requireNonNull(node, "node")));
            nodes = Collections.unmodifiableMap(copy);
            TreeSet<Edge> edgeCopy = new TreeSet<>(Objects.requireNonNull(edges, "edges"));
            for (Edge edge : edgeCopy) {
                if (!nodes.containsKey(edge.first) || !nodes.containsKey(edge.second)) {
                    throw new IllegalArgumentException("Edge endpoint is outside the fluid component");
                }
            }
            edges = List.copyOf(edgeCopy);
        }

        /** Empty connected tanks can accept the common type; different stored types block the whole component. */
        public boolean compatible() {
            FluidType common = null;
            for (Node node : nodes.values()) {
                if (node.tank.isEmpty()) continue;
                FluidType type = node.tank.content().orElseThrow().type();
                if (common != null && common != type) return false;
                common = type;
            }
            return true;
        }

        public boolean usable() { return complete && !nodes.isEmpty() && compatible(); }

        /** No volume is created by repeated paths: a plan touches these two distinct endpoints only. */
        public Optional<FluidTransfer.Plan> transfer(Cell source, Cell target, int maximum) {
            Objects.requireNonNull(source, "source cell");
            Objects.requireNonNull(target, "target cell");
            if (maximum < 0) throw new IllegalArgumentException("Transfer limit cannot be negative");
            if (!usable() || source.equals(target) || !nodes.containsKey(source) || !nodes.containsKey(target)) {
                return Optional.empty();
            }
            FluidTransfer.Plan plan = FluidTransfer.plan(nodes.get(source).tank, nodes.get(target).tank, maximum);
            return plan.changed() ? Optional.of(plan) : Optional.empty();
        }
    }

    /**
     * available is checked before every resolver call. A null resolved node is a known closed boundary.
     * The resolver sees at most 769 distinct cells, and each cell only once; it must not mutate the world.
     */
    public static Snapshot inspect(Cell origin, Predicate<Cell> available, Function<Cell, Node> resolver) {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(available, "available");
        Objects.requireNonNull(resolver, "resolver");
        if (!available.test(origin)) return new Snapshot(Map.of(), List.of(), false);
        Node root = resolver.apply(origin);
        if (root == null) return new Snapshot(Map.of(), List.of(), true);

        Map<Cell, Node> connected = new TreeMap<>();
        Map<Cell, Node> observed = new HashMap<>();
        Set<Cell> unknown = new HashSet<>();
        Set<Edge> edges = new TreeSet<>();
        ArrayDeque<Cell> queue = new ArrayDeque<>();
        connected.put(origin, root);
        observed.put(origin, root);
        queue.add(origin);
        boolean complete = true;
        while (!queue.isEmpty()) {
            Cell cell = queue.removeFirst();
            Node current = connected.get(cell);
            for (Face face : current.ports) {
                Optional<Cell> offset = face.neighbor(cell);
                if (offset.isEmpty()) continue;
                Cell next = offset.get();
                if (unknown.contains(next)) { complete = false; continue; }
                if (!observed.containsKey(next)) {
                    if (!available.test(next)) { unknown.add(next); complete = false; continue; }
                    observed.put(next, resolver.apply(next));
                }
                Node neighbor = observed.get(next);
                if (neighbor == null || !neighbor.ports.contains(face.opposite())) continue;
                if (!connected.containsKey(next)) {
                    if (connected.size() == MAX_NODES) return new Snapshot(connected, new ArrayList<>(edges), false);
                    connected.put(next, neighbor);
                    queue.addLast(next);
                }
                edges.add(new Edge(cell, next));
            }
        }
        return new Snapshot(connected, new ArrayList<>(edges), complete);
    }
}
