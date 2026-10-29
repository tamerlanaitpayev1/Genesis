package dev.genesis.core.factory.thermal;

import java.util.Objects;
import java.util.Optional;

/** Immutable all-or-none plans in fictional game units. No world access, elapsed-time grants or losses. */
public final class ThermalPlanner {
    public static final int HEAT_PER_FUEL_CELL = 64_000;
    public static final int ENERGY_PER_STEAM = 6;
    public static final int FLUID_QUANTUM = 100;
    public static final int MAX_FLUID_CAPACITY = 16_000;
    public static final int MAX_TRANSFER = 2_000;
    public static final int MAX_CONVERSION = 400;

    private ThermalPlanner() { }

    /** Transfer toward equal fractional fill, without overshooting it or inventing rounding heat. */
    public static Optional<Transfer> transfer(HeatBuffer source, HeatBuffer target, int maximum) {
        Objects.requireNonNull(source); Objects.requireNonNull(target);
        bounded(maximum, HeatBuffer.MAX_CAPACITY, "transfer limit");
        long difference = (long) source.stored() * target.capacity() - (long) target.stored() * source.capacity();
        if (difference <= 0) return Optional.empty();
        int equilibrium = Math.toIntExact(difference / ((long) source.capacity() + target.capacity()));
        int amount = Math.min(maximum, Math.min(equilibrium, Math.min(source.stored(), target.room())));
        if (amount == 0) return Optional.empty();
        return Optional.of(new Transfer(source, target, new HeatBuffer(source.capacity(), source.stored() - amount),
                new HeatBuffer(target.capacity(), target.stored() + amount), amount));
    }

    /** One paid game fuel cell always leaves exactly one recoverable spent cell. */
    public static Optional<Burn> burn(HeatBuffer heat, int fuelCells, int spentCells, int spentCapacity) {
        Objects.requireNonNull(heat); count(fuelCells, "fuel cells"); count(spentCells, "spent cells");
        count(spentCapacity, "spent capacity");
        if (spentCells > spentCapacity) throw new IllegalArgumentException("Spent inventory exceeds capacity");
        if (fuelCells == 0 || spentCells == spentCapacity || heat.room() < HEAT_PER_FUEL_CELL) return Optional.empty();
        return Optional.of(new Burn(heat, new HeatBuffer(heat.capacity(), heat.stored() + HEAT_PER_FUEL_CELL),
                fuelCells, fuelCells - 1, spentCells, Math.addExact(spentCells, 1)));
    }

    /** Water and steam share capacity; conversion preserves their combined volume exactly. */
    public static Optional<Exchange> exchange(HeatBuffer heat, int water, int steam, int fluidCapacity, int maximum) {
        Objects.requireNonNull(heat); fluids(water, steam, fluidCapacity); bounded(maximum, MAX_FLUID_CAPACITY, "conversion limit");
        int amount = Math.min(maximum, Math.min(water, heat.stored() / ENERGY_PER_STEAM));
        amount -= amount % FLUID_QUANTUM;
        if (amount == 0) return Optional.empty();
        return Optional.of(new Exchange(heat, new HeatBuffer(heat.capacity(), heat.stored() - amount * ENERGY_PER_STEAM),
                water, water - amount, steam, Math.addExact(steam, amount), amount));
    }

    /** Turbine output has the same game energy per steam unit as the existing steam engine. */
    public static Optional<Generation> generate(int steam, int energy, int energyCapacity, int maximum) {
        bounded(steam, MAX_FLUID_CAPACITY, "steam"); bounded(energyCapacity, HeatBuffer.MAX_CAPACITY, "energy capacity");
        bounded(energy, energyCapacity, "energy"); bounded(maximum, MAX_FLUID_CAPACITY, "generation limit");
        int amount = Math.min(maximum, Math.min(steam, (energyCapacity - energy) / ENERGY_PER_STEAM));
        amount -= amount % FLUID_QUANTUM;
        if (amount == 0) return Optional.empty();
        return Optional.of(new Generation(steam, steam - amount, energy, energy + amount * ENERGY_PER_STEAM, amount));
    }

    public record Transfer(HeatBuffer sourceBefore, HeatBuffer targetBefore, HeatBuffer sourceAfter,
                           HeatBuffer targetAfter, int amount) {
        public Transfer {
            sameCapacity(sourceBefore, sourceAfter); sameCapacity(targetBefore, targetAfter);
            if (amount <= 0 || sourceBefore.stored() - sourceAfter.stored() != amount
                    || targetAfter.stored() - targetBefore.stored() != amount)
                throw new IllegalArgumentException("Heat transfer does not conserve its input");
        }
    }

    public record Burn(HeatBuffer before, HeatBuffer after, int fuelBefore, int fuelAfter, int spentBefore, int spentAfter) {
        public Burn {
            sameCapacity(before, after); count(fuelBefore, "fuel"); count(fuelAfter, "fuel"); count(spentBefore, "spent"); count(spentAfter, "spent");
            if (fuelBefore - fuelAfter != 1 || (long) spentAfter - spentBefore != 1 || after.stored() - before.stored() != HEAT_PER_FUEL_CELL)
                throw new IllegalArgumentException("Reactor plan is not fully paid");
        }
    }

    public record Exchange(HeatBuffer before, HeatBuffer after, int waterBefore, int waterAfter,
                           int steamBefore, int steamAfter, int converted) {
        public Exchange {
            sameCapacity(before, after); fluids(waterBefore, steamBefore, MAX_FLUID_CAPACITY); fluids(waterAfter, steamAfter, MAX_FLUID_CAPACITY);
            if (converted <= 0 || converted % FLUID_QUANTUM != 0 || waterBefore - waterAfter != converted
                    || steamAfter - steamBefore != converted || before.stored() - after.stored() != (long) converted * ENERGY_PER_STEAM)
                throw new IllegalArgumentException("Heat exchange does not conserve paid heat and fluid");
        }
    }

    public record Generation(int steamBefore, int steamAfter, int energyBefore, int energyAfter, int consumed) {
        public Generation {
            bounded(steamBefore, MAX_FLUID_CAPACITY, "steam"); bounded(steamAfter, MAX_FLUID_CAPACITY, "steam");
            bounded(energyBefore, HeatBuffer.MAX_CAPACITY, "energy"); bounded(energyAfter, HeatBuffer.MAX_CAPACITY, "energy");
            if (consumed <= 0 || consumed % FLUID_QUANTUM != 0 || steamBefore - steamAfter != consumed
                    || (long) energyAfter - energyBefore != (long) consumed * ENERGY_PER_STEAM)
                throw new IllegalArgumentException("Turbine generated unpaid energy");
        }
    }

    private static void sameCapacity(HeatBuffer before, HeatBuffer after) {
        Objects.requireNonNull(before); Objects.requireNonNull(after);
        if (before.capacity() != after.capacity()) throw new IllegalArgumentException("A plan cannot change heat capacity");
    }
    private static void fluids(int water, int steam, int capacity) {
        bounded(capacity, MAX_FLUID_CAPACITY, "fluid capacity"); bounded(water, capacity, "water"); bounded(steam, capacity, "steam");
        if ((long) water + steam > capacity) throw new IllegalArgumentException("Fluid volume exceeds shared capacity");
    }
    private static void bounded(int value, int maximum, String name) { if (value < 0 || value > maximum) throw new IllegalArgumentException("Invalid " + name); }
    private static void count(int value, String name) { if (value < 0) throw new IllegalArgumentException("Negative " + name); }
}
