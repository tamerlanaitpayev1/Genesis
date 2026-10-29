package dev.genesis.core.factory.fluid;

import java.util.Objects;

/** A nonempty quantity. Empty tanks have no type and cannot retain stale fluid identity. */
public record FluidStack(FluidType type, int amount) {
    public FluidStack {
        Objects.requireNonNull(type, "fluid type");
        if (amount <= 0) throw new IllegalArgumentException("Fluid amount must be positive");
    }
}
