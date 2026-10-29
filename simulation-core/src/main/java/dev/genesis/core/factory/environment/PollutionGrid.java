package dev.genesis.core.factory.environment;

import java.util.*;

/** Bounded integer pollution ledger. Diffusion conserves mass; capacity loss is explicitly accounted. */
public final class PollutionGrid {
    public static final int MAX_TILES = 4096, MAX_CONCENTRATION = 1_000_000_000;
    public static final int MAX_COORDINATE = 1_875_000;
    private PollutionGrid() { }
    public record Tile(int x, int z) implements Comparable<Tile> {
        public Tile {
            if (Math.abs((long) x) > MAX_COORDINATE || Math.abs((long) z) > MAX_COORDINATE)
                throw new IllegalArgumentException("Pollution tile outside world bounds");
        }
        @Override public int compareTo(Tile other) { int order = Integer.compare(x, other.x); return order != 0 ? order : Integer.compare(z, other.z); }
    }
    public record State(Map<Tile, Integer> tiles, long emitted, long absorbed, long escaped) {
        public State {
            if (tiles == null || tiles.size() > MAX_TILES || emitted < 0 || absorbed < 0 || escaped < 0)
                throw new IllegalArgumentException("Invalid pollution ledger");
            var sorted = new TreeMap<Tile, Integer>(); long mass = 0;
            for (var entry : tiles.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null || entry.getValue() < 1 || entry.getValue() > MAX_CONCENTRATION)
                    throw new IllegalArgumentException("Invalid pollution concentration");
                mass = Math.addExact(mass, entry.getValue()); sorted.put(entry.getKey(), entry.getValue());
            }
            if (emitted != Math.addExact(Math.addExact(mass, absorbed), escaped))
                throw new IllegalArgumentException("Pollution mass does not balance");
            tiles = Collections.unmodifiableSortedMap(sorted);
        }
        public static State empty() { return new State(Map.of(), 0, 0, 0); }
        public int at(Tile tile) { return tiles.getOrDefault(tile, 0); }
        public long airborne() { return emitted - absorbed - escaped; }
    }
    public static State emit(State before, Tile tile, int amount) {
        Objects.requireNonNull(tile);
        if (amount < 0) throw new IllegalArgumentException("Negative emission");
        if (amount == 0) return before;
        int stored = before.at(tile);
        int accepted = stored == 0 && before.tiles.size() == MAX_TILES ? 0 : Math.min(MAX_CONCENTRATION - stored, amount);
        var tiles = new TreeMap<>(before.tiles);
        if (accepted > 0) tiles.put(tile, stored + accepted);
        return new State(tiles, Math.addExact(before.emitted, amount), before.absorbed,
                Math.addExact(before.escaped, amount - accepted));
    }
    public static State absorb(State before, Tile tile, int maximum) {
        if (maximum < 0) throw new IllegalArgumentException("Negative absorption");
        int removed = Math.min(before.at(tile), maximum);
        if (removed == 0) return before;
        var tiles = new TreeMap<>(before.tiles); put(tiles, tile, before.at(tile) - removed);
        return new State(tiles, before.emitted, Math.addExact(before.absorbed, removed), before.escaped);
    }
    /** At most four loaded cardinal neighbors. A full ledger retains mass at the source. */
    public static State diffuse(State before, Tile source, Collection<Tile> loadedNeighbors) {
        if (loadedNeighbors == null || loadedNeighbors.size() > 4) throw new IllegalArgumentException("Invalid diffusion neighborhood");
        var targets = new TreeSet<Tile>();
        for (Tile target : loadedNeighbors) {
            if (target == null || Math.abs((long) source.x - target.x) + Math.abs((long) source.z - target.z) != 1)
                throw new IllegalArgumentException("Diffusion must be cardinal and adjacent");
            targets.add(target);
        }
        int share = before.at(source) / 16;
        if (share == 0 || targets.isEmpty()) return before;
        var tiles = new TreeMap<>(before.tiles); int remaining = before.at(source);
        for (Tile target : targets) {
            int current = tiles.getOrDefault(target, 0);
            if (current == 0 && tiles.size() >= MAX_TILES) continue;
            // Do not diffuse uphill: neighboring equal concentrations are stable.
            int moved = Math.min(share, Math.max(0, (before.at(source) - current) / 2));
            moved = Math.min(moved, MAX_CONCENTRATION - current);
            if (moved == 0) continue;
            tiles.put(target, current + moved); remaining -= moved;
        }
        if (remaining == before.at(source)) return before;
        put(tiles, source, remaining); return new State(tiles, before.emitted, before.absorbed, before.escaped);
    }
    private static void put(Map<Tile, Integer> tiles, Tile tile, int amount) { if (amount == 0) tiles.remove(tile); else tiles.put(tile, amount); }
}
