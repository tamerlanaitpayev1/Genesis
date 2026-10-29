package dev.genesis.core.physics;

import dev.genesis.core.physics.StructuralSupport.Cell;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** A finite game model of dead weight flowing along a deterministic forest of nearest ground paths. */
public final class StructuralLoad {
    public static final int MAX_NODES = 128;

    public enum Material {
        TIMBER(2, 12), PLANK(1, 6), STONE(4, 24), METAL(8, 96);
        private final int mass, capacity;
        Material(int mass, int capacity) { this.mass = mass; this.capacity = capacity; }
        public int mass() { return mass; }
        public int capacity() { return capacity; }
    }

    /** Loads include each node's own mass. An overloaded support destabilizes its dependent branch. */
    public record Report(Set<Cell> grounded, Set<Cell> unsupported, Set<Cell> overloaded, Set<Cell> unstable,
                         Map<Cell, Integer> loads, Map<Cell, Cell> parents) {
        public Report {
            grounded = immutable(grounded); unsupported = immutable(unsupported);
            overloaded = immutable(overloaded); unstable = immutable(unstable);
            loads = Collections.unmodifiableMap(new TreeMap<>(loads));
            parents = Collections.unmodifiableMap(new TreeMap<>(parents));
        }
        public boolean stable() { return unstable.isEmpty(); }
    }

    private StructuralLoad() { }

    public static Report assess(Map<Cell, Material> input, Set<Cell> groundAnchors) {
        Objects.requireNonNull(input, "cells"); Objects.requireNonNull(groundAnchors, "ground anchors");
        if (input.size() > MAX_NODES) throw new IllegalArgumentException("Structural load exceeds " + MAX_NODES + " nodes");
        Map<Cell, Material> cells = new TreeMap<>();
        input.forEach((cell, material) -> cells.put(Objects.requireNonNull(cell), Objects.requireNonNull(material)));
        Set<Cell> seen = new TreeSet<>();
        for (Cell anchor : groundAnchors) {
            Objects.requireNonNull(anchor, "anchor");
            if (!cells.containsKey(anchor)) throw new IllegalArgumentException("Unknown structural anchor");
            seen.add(anchor);
        }
        var pending = new ArrayDeque<Cell>(seen);
        List<Cell> ordered = new ArrayList<>();
        Map<Cell, Cell> parents = new TreeMap<>();
        while (!pending.isEmpty()) {
            Cell current = pending.removeFirst(); ordered.add(current);
            for (Cell neighbor : neighbors(current)) {
                if (cells.containsKey(neighbor) && seen.add(neighbor)) {
                    parents.put(neighbor, current); pending.addLast(neighbor);
                }
            }
        }
        Map<Cell, Integer> loads = new TreeMap<>();
        cells.forEach((cell, material) -> loads.put(cell, material.mass()));
        for (int i = ordered.size() - 1; i >= 0; i--) {
            Cell current = ordered.get(i), parent = parents.get(current);
            if (parent != null) loads.merge(parent, loads.get(current), Math::addExact);
        }
        Set<Cell> unsupported = new TreeSet<>(cells.keySet()); unsupported.removeAll(seen);
        Set<Cell> overloaded = new TreeSet<>(), unstable = new TreeSet<>(unsupported);
        for (Cell cell : ordered) {
            if (loads.get(cell) > cells.get(cell).capacity()) overloaded.add(cell);
            Cell parent = parents.get(cell);
            if (overloaded.contains(cell) || parent != null && unstable.contains(parent)) unstable.add(cell);
        }
        return new Report(seen, unsupported, overloaded, unstable, loads, parents);
    }

    private static List<Cell> neighbors(Cell cell) {
        var result = new ArrayList<Cell>(6);
        if (cell.x() > Integer.MIN_VALUE) result.add(new Cell(cell.x() - 1, cell.y(), cell.z()));
        if (cell.y() > Integer.MIN_VALUE) result.add(new Cell(cell.x(), cell.y() - 1, cell.z()));
        if (cell.z() > Integer.MIN_VALUE) result.add(new Cell(cell.x(), cell.y(), cell.z() - 1));
        if (cell.z() < Integer.MAX_VALUE) result.add(new Cell(cell.x(), cell.y(), cell.z() + 1));
        if (cell.y() < Integer.MAX_VALUE) result.add(new Cell(cell.x(), cell.y() + 1, cell.z()));
        if (cell.x() < Integer.MAX_VALUE) result.add(new Cell(cell.x() + 1, cell.y(), cell.z()));
        return result;
    }

    private static Set<Cell> immutable(Set<Cell> cells) { return Collections.unmodifiableSet(new TreeSet<>(cells)); }
}
