package dev.genesis.core.mechanics;

import java.util.Collection;
import java.util.Objects;

/**
 * Instantaneous power budget in Genesis work units, independent of Minecraft and wall-clock time.
 * The caller supplies only connected, currently available sources and active machine loads.
 * There is no stored energy: an overloaded network delivers no work until its budget recovers.
 */
public final class MechanicalPower {
    private MechanicalPower() { }

    public record Balance(long capacity, long load) {
        public Balance {
            nonnegative(capacity, "capacity");
            nonnegative(load, "load");
        }

        /** An idle network does not deliver work, even if a source is available. */
        public boolean powered() { return load > 0 && capacity >= load; }

        public boolean overloaded() { return load > capacity; }

        /** Unused source capacity cannot become work or carry forward to a later tick. */
        public long delivered() { return powered() ? load : 0; }
    }

    public static Balance evaluate(long capacity, long load) {
        return new Balance(capacity, load);
    }

    /** Each physical source and consumer must appear once; disconnected networks are evaluated separately. */
    public static Balance evaluate(Collection<Long> sourceCapacities, Collection<Long> machineLoads) {
        return evaluate(total(sourceCapacities, "source capacity"), total(machineLoads, "machine load"));
    }

    private static long total(Collection<Long> values, String name) {
        Objects.requireNonNull(values, name + " collection");
        long total = 0;
        for (Long value : values) {
            Objects.requireNonNull(value, name);
            nonnegative(value, name);
            total = Math.addExact(total, value);
        }
        return total;
    }

    private static void nonnegative(long value, String name) {
        if (value < 0) throw new IllegalArgumentException(name + " must not be negative");
    }
}
