package dev.genesis.core.runtime;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/** A bounded, deduplicated, fair queue. Each callback executes one bounded unit of work. */
public final class BoundedWorkQueue<K> {
    private final int capacity;
    private final ArrayDeque<K> queue = new ArrayDeque<>();
    private final Set<K> queued = new HashSet<>();

    public BoundedWorkQueue(int capacity) {
        if (capacity < 1 || capacity > 1_000_000) throw new IllegalArgumentException("Invalid queue capacity");
        this.capacity = capacity;
    }

    /** Returns false only for a new key that would exceed capacity. Existing keys keep their place. */
    public boolean offer(K key) {
        Objects.requireNonNull(key, "key");
        if (queued.contains(key)) return true;
        if (queue.size() >= capacity) return false;
        queue.addLast(key);
        queued.add(key);
        return true;
    }

    /**
     * True means the key is finished; false rotates it to the back. Exceptions preserve the key.
     * A callback must not recursively modify this queue or perform an unbounded scan.
     */
    public int drain(int units, Predicate<K> completeOneUnit) {
        if (units < 0) throw new IllegalArgumentException("Negative work limit");
        Objects.requireNonNull(completeOneUnit, "completeOneUnit");
        int processed = 0;
        while (processed < units && !queue.isEmpty()) {
            K key = queue.removeFirst();
            boolean finished = false;
            try {
                finished = completeOneUnit.test(key);
            } finally {
                if (finished) queued.remove(key);
                else queue.addLast(key);
            }
            processed++;
        }
        return processed;
    }

    public int size() { return queue.size(); }
    public boolean remove(K key) {
        if (!queued.remove(key)) return false;
        queue.remove(key);
        return true;
    }
    public void clear() { queue.clear(); queued.clear(); }
}
