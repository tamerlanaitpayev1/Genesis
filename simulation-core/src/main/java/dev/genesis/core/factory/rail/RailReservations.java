package dev.genesis.core.factory.rail;

import java.util.*;
import static dev.genesis.core.factory.rail.RailTopology.Cell;

/** All-or-nothing exclusive reservations. A failed request never leaves a partially claimed route. */
public final class RailReservations {
    public static final int MAX_TRAINS = 32;
    private final Map<Cell, UUID> owners = new HashMap<>();
    private final Map<UUID, Set<Cell>> routes = new HashMap<>();
    public boolean reserve(UUID train, List<Cell> path) {
        Objects.requireNonNull(train); Objects.requireNonNull(path);
        if (path.isEmpty() || path.size() > RailRouteSearch.MAX_CELLS || path.stream().anyMatch(Objects::isNull)
                || new HashSet<>(path).size() != path.size()) throw new IllegalArgumentException("Invalid reservation path");
        if (!routes.containsKey(train) && routes.size() >= MAX_TRAINS) return false;
        for (Cell cell : path) if (owners.containsKey(cell) && !owners.get(cell).equals(train)) return false;
        release(train);
        Set<Cell> cells = Set.copyOf(path); routes.put(train, cells); cells.forEach(cell -> owners.put(cell, train));
        return true;
    }
    public boolean owns(UUID train, Cell cell) { return train.equals(owners.get(cell)); }
    public boolean freeFor(UUID train, Cell cell) { return !owners.containsKey(cell) || train.equals(owners.get(cell)); }
    public void release(UUID train) {
        Set<Cell> previous = routes.remove(train); if (previous != null) previous.forEach(cell -> owners.remove(cell, train));
    }
    public int trainCount() { return routes.size(); }
    public int cellCount() { return owners.size(); }
}
