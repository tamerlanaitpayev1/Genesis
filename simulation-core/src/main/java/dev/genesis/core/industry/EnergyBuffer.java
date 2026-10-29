package dev.genesis.core.industry;

import java.util.Optional;

/** Immutable bounded energy account. Rejected operations do not consume a fuel item or produce work. */
public record EnergyBuffer(int stored) {
    public EnergyBuffer {
        if (stored < 0 || stored > IndustrialRecipes.MAX_BUFFER) throw new IllegalArgumentException("Energy buffer out of bounds");
    }

    /** The adapter must reserve a fuel remainder and journal this result together with its exact inventory change. */
    public Optional<EnergyBuffer> charge(int energy) {
        requirePositive(energy);
        long after = (long) stored + energy;
        return after > IndustrialRecipes.MAX_BUFFER ? Optional.empty() : Optional.of(new EnergyBuffer((int) after));
    }

    /** Call only after reserving the complete output; the adapter commits energy and inventory together. */
    public Optional<EnergyBuffer> spend(int energy) {
        requirePositive(energy);
        return energy > stored ? Optional.empty() : Optional.of(new EnergyBuffer(stored - energy));
    }

    private static void requirePositive(int energy) {
        if (energy <= 0) throw new IllegalArgumentException("An energy operation must be positive");
    }
}
