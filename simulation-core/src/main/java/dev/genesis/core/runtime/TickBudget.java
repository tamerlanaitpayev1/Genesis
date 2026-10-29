package dev.genesis.core.runtime;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** Deterministic operation limits. An operation must claim capacity before it starts. */
public final class TickBudget {
    public enum Kind { SCAN_CELL, PATH_PROBE, MACHINE_OPERATION, STRUCTURE_NODE }

    private final EnumMap<Kind, Integer> limits = new EnumMap<>(Kind.class);
    private final EnumMap<Kind, Integer> used = new EnumMap<>(Kind.class);
    private final EnumMap<Kind, Long> denied = new EnumMap<>(Kind.class);
    private final TickBudget parent;
    private long generation;

    public TickBudget(Map<Kind, Integer> limits) {
        parent = null;
        for (Kind kind : Kind.values()) {
            Integer limit = limits.get(kind);
            if (limit == null || limit < 1 || limit > 1_000_000) {
                throw new IllegalArgumentException("Missing or invalid operation limit: " + kind);
            }
            this.limits.put(kind, limit);
        }
        reset();
    }

    private TickBudget(TickBudget parent, Map<Kind, Integer> caps) {
        this.parent = Objects.requireNonNull(parent); Objects.requireNonNull(caps);
        for (Kind kind : caps.keySet()) if (kind == null) throw new IllegalArgumentException("Null budget kind");
        for (Kind kind : Kind.values()) {
            int limit = parent.limits.get(kind);
            if (caps.containsKey(kind)) {
                Integer cap = caps.get(kind);
                if (cap == null || cap < 0 || cap > limit) throw new IllegalArgumentException("Child cap outside parent limit: " + kind);
                limit = cap;
            }
            limits.put(kind, limit);
        }
        generation = parent.currentGeneration(); clearCounters();
    }

    /** Reuse one child for a subsystem, including all its worlds. Unspecified kinds retain the parent limit.
     * Claims debit both budgets atomically; a child never reserves unused parent capacity up front. */
    public TickBudget child(Map<Kind, Integer> caps) { return new TickBudget(this, caps); }

    /** Reset exactly once per server tick; never reset midway through a scan. */
    public void reset() {
        if (parent != null) throw new IllegalStateException("Only the root tick budget can reset");
        generation++; clearCounters();
    }

    private void clearCounters() {
        for (Kind kind : Kind.values()) {
            used.put(kind, 0);
            denied.put(kind, 0L);
        }
    }

    public boolean tryAcquire(Kind kind) { return tryAcquire(kind, 1); }

    public boolean tryAcquire(Kind kind, int amount) {
        if (amount < 1) throw new IllegalArgumentException("Operation amount must be positive");
        Objects.requireNonNull(kind); refresh();
        int consumed = used.get(kind);
        if (amount > limits.get(kind) - consumed) {
            deny(kind, amount);
            return false;
        }
        if (parent != null && !parent.tryAcquire(kind, amount)) { denyLocal(kind, amount); return false; }
        used.put(kind, consumed + amount);
        return true;
    }

    private void denyLocal(Kind kind, int amount) { denied.put(kind, Math.min(Long.MAX_VALUE - amount, denied.get(kind)) + amount); }
    private void deny(Kind kind, int amount) {
        refresh(); denyLocal(kind, amount); if (parent != null) parent.deny(kind, amount);
    }
    private long currentGeneration() { return parent == null ? generation : parent.currentGeneration(); }
    private void refresh() {
        if (parent == null) return;
        long current = parent.currentGeneration();
        if (generation != current) { generation = current; clearCounters(); }
    }
    public int remaining(Kind kind) {
        refresh(); int left = limits.get(kind) - used.get(kind);
        return parent == null ? left : Math.min(left, parent.remaining(kind));
    }
    public Map<Kind, Integer> used() { refresh(); return Map.copyOf(used); }
    /** Denied operations are pressure counters, not the number of queued jobs. */
    public Map<Kind, Long> denied() { refresh(); return Map.copyOf(denied); }
}
