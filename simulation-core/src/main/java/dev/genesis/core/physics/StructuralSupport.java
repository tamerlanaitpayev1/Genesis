package dev.genesis.core.physics;

import java.util.Collections;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A bounded game rule for structural support, independent of Minecraft and world mutation.
 * This is a reach budget, not an elasticity, mass-load, bending or rigid-body solver.
 * Only six face neighbors connect. Support starts at explicit ground anchors, loses one
 * point per vertical step and four per horizontal step, and never gains strength in a cycle.
 */
public final class StructuralSupport {
    public static final int MAX_CELLS = 4096;
    public static final int VERTICAL_COST = 1;
    public static final int HORIZONTAL_COST = 4;

    /** Fixtures carry themselves when supported; they cannot transmit support to other cells. */
    public enum Material {
        TIMBER(12), PLANK(8), FIXTURE(0);

        private final int budget;

        Material(int budget) { this.budget = budget; }

        public int budget() { return budget; }
    }

    public record Cell(int x, int y, int z) implements Comparable<Cell> {
        @Override public int compareTo(Cell other) {
            int result = Integer.compare(x, other.x);
            if (result == 0) result = Integer.compare(y, other.y);
            if (result == 0) result = Integer.compare(z, other.z);
            return result;
        }
    }

    /** All collections are immutable and ordered by coordinate, regardless of input order. */
    public record Report(Set<Cell> supported, Set<Cell> unsupported, Map<Cell, Integer> remainingBudget) {
        public Report {
            supported = Collections.unmodifiableSet(new TreeSet<>(supported));
            unsupported = Collections.unmodifiableSet(new TreeSet<>(unsupported));
            remainingBudget = Collections.unmodifiableMap(new TreeMap<>(remainingBudget));
        }

        public boolean stable() { return unsupported.isEmpty(); }
    }

    private record Visit(Cell cell, int remaining) { }

    private StructuralSupport() { }

    /**
     * Assesses only the supplied real cells. The caller decides which cells touch real ground;
     * an absent planned cell must not be supplied here. Zero remaining budget still supports
     * the cell itself. At most 4096 cells and thirteen budget states per cell are possible.
     */
    public static Report assess(Map<Cell, Material> cells, Set<Cell> groundAnchors) {
        Objects.requireNonNull(cells, "cells");
        Objects.requireNonNull(groundAnchors, "groundAnchors");
        if (cells.size() > MAX_CELLS) throw new IllegalArgumentException("Structural support exceeds " + MAX_CELLS + " cells");
        Map<Cell, Material> snapshot = new TreeMap<>();
        cells.forEach((cell, material) -> snapshot.put(Objects.requireNonNull(cell, "cell"),
                Objects.requireNonNull(material, "material")));
        Set<Cell> anchors = new TreeSet<>();
        for (Cell anchor : groundAnchors) {
            Objects.requireNonNull(anchor, "ground anchor");
            if (!snapshot.containsKey(anchor)) throw new IllegalArgumentException("Ground anchor is not a structural cell: " + anchor);
            anchors.add(anchor);
        }
        Map<Cell, Integer> best = new TreeMap<>();
        PriorityQueue<Visit> pending = new PriorityQueue<>(Comparator.comparingInt(Visit::remaining).reversed()
                .thenComparing(Visit::cell));
        for (Cell anchor : anchors) {
            int budget = snapshot.get(anchor).budget();
            best.put(anchor, budget);
            pending.add(new Visit(anchor, budget));
        }
        while (!pending.isEmpty()) {
            Visit visit = pending.remove();
            if (best.get(visit.cell()) != visit.remaining()) continue;
            Cell cell = visit.cell();
            // Guard integer boundaries so opposite ends of the coordinate range never connect.
            if (cell.x() > Integer.MIN_VALUE) propagate(snapshot, best, pending, visit,
                    new Cell(cell.x() - 1, cell.y(), cell.z()), HORIZONTAL_COST);
            if (cell.x() < Integer.MAX_VALUE) propagate(snapshot, best, pending, visit,
                    new Cell(cell.x() + 1, cell.y(), cell.z()), HORIZONTAL_COST);
            if (cell.y() > Integer.MIN_VALUE) propagate(snapshot, best, pending, visit,
                    new Cell(cell.x(), cell.y() - 1, cell.z()), VERTICAL_COST);
            if (cell.y() < Integer.MAX_VALUE) propagate(snapshot, best, pending, visit,
                    new Cell(cell.x(), cell.y() + 1, cell.z()), VERTICAL_COST);
            if (cell.z() > Integer.MIN_VALUE) propagate(snapshot, best, pending, visit,
                    new Cell(cell.x(), cell.y(), cell.z() - 1), HORIZONTAL_COST);
            if (cell.z() < Integer.MAX_VALUE) propagate(snapshot, best, pending, visit,
                    new Cell(cell.x(), cell.y(), cell.z() + 1), HORIZONTAL_COST);
        }
        Set<Cell> unsupported = new TreeSet<>(snapshot.keySet());
        unsupported.removeAll(best.keySet());
        return new Report(best.keySet(), unsupported, best);
    }

    private static void propagate(Map<Cell, Material> cells, Map<Cell, Integer> best,
                                  PriorityQueue<Visit> pending, Visit from, Cell target, int cost) {
        Material material = cells.get(target);
        if (material == null || from.remaining() < cost) return;
        int remaining = Math.min(material.budget(), from.remaining() - cost);
        if (remaining <= best.getOrDefault(target, -1)) return;
        best.put(target, remaining);
        pending.add(new Visit(target, remaining));
    }
}
