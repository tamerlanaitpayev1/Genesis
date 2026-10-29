package dev.genesis.core.factory.rail;

/** Station waits observe native cargo; they never move or manufacture it. */
public record RailWait(Kind kind, int threshold, String item) {
    public enum Kind { TIME, EMPTY, FULL, ITEM_COUNT, INACTIVITY }
    public RailWait {
        if (kind == null || threshold < 0 || threshold > 1_000_000 || item == null || item.length() > 160)
            throw new IllegalArgumentException("Invalid station wait");
        if (kind == Kind.ITEM_COUNT && !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IllegalArgumentException("Item-count wait needs an item identifier");
    }
    public record Cargo(int count, int matching, boolean full, long lastChangedTick) {
        public Cargo { if (count < 0 || matching < 0 || matching > count || lastChangedTick < 0) throw new IllegalArgumentException("Invalid cargo observation"); }
    }
    public boolean ready(long now, long arrivedAt, Cargo cargo) {
        if (now < 0 || arrivedAt < 0 || now < arrivedAt || now < cargo.lastChangedTick()) return false;
        return switch (kind) {
            case TIME -> now - arrivedAt >= threshold;
            case EMPTY -> cargo.count() == 0;
            case FULL -> cargo.full();
            case ITEM_COUNT -> cargo.matching() >= threshold;
            case INACTIVITY -> now - Math.max(arrivedAt, cargo.lastChangedTick()) >= threshold;
        };
    }
}
