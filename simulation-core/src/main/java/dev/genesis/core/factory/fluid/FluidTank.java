package dev.genesis.core.factory.fluid;

import java.util.Objects;
import java.util.Optional;

/** Immutable single-fluid storage. Capacity is a hard bound, including during planning. */
public record FluidTank(int capacity, Optional<FluidStack> content) {
    public FluidTank {
        if (capacity <= 0) throw new IllegalArgumentException("Tank capacity must be positive");
        Objects.requireNonNull(content, "tank content");
        if (content.isPresent() && content.get().amount() > capacity) {
            throw new IllegalArgumentException("Fluid exceeds tank capacity");
        }
    }

    public static FluidTank empty(int capacity) { return new FluidTank(capacity, Optional.empty()); }

    public static FluidTank of(int capacity, FluidType type, int amount) {
        Objects.requireNonNull(type, "fluid type");
        if (amount < 0) throw new IllegalArgumentException("Fluid amount cannot be negative");
        return amount == 0 ? empty(capacity) : new FluidTank(capacity, Optional.of(new FluidStack(type, amount)));
    }

    public int amount() { return content.map(FluidStack::amount).orElse(0); }
    public int remaining() { return capacity - amount(); }
    public boolean isEmpty() { return content.isEmpty(); }
    public boolean accepts(FluidType type) {
        Objects.requireNonNull(type, "fluid type");
        return content.isEmpty() || content.get().type() == type;
    }
}
