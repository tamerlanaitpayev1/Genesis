package dev.genesis.core.factory.power;

import java.util.Map;
import java.util.Optional;

/**
 * Nominal connection classes for the game, not a continuous current or voltage solver.
 * Existing devices retain their energy quantities and belong to the low-voltage network.
 * A converter moves stored energy in paid batches; changing voltage never multiplies it.
 */
public final class VoltageRules {
    public enum Tier {
        LOW(32), MEDIUM(128), HIGH(512);
        private final int volts;
        Tier(int volts) { this.volts = volts; }
        public int volts() { return volts; }
    }

    public record Converter(Tier input, Tier output, int inputEnergy, int ticks) {
        public Converter {
            if (input == null || output == null || Math.abs(input.ordinal() - output.ordinal()) != 1
                    || inputEnergy < 50 || inputEnergy > 128_000 || inputEnergy % 50 != 0
                    || ticks < 1 || ticks > 1200)
                throw new IllegalArgumentException("Invalid bounded voltage conversion");
        }
        /** Exact two percent conversion loss; all supported batch sizes are divisible by fifty. */
        public int outputEnergy() { return inputEnergy * 98 / 100; }
        public int lossEnergy() { return inputEnergy - outputEnergy(); }
    }

    private static final Map<String, Converter> CONVERTERS = Map.of(
            "lv_mv_transformer", new Converter(Tier.LOW, Tier.MEDIUM, 1000, 20),
            "mv_lv_transformer", new Converter(Tier.MEDIUM, Tier.LOW, 1000, 20),
            "mv_hv_transformer", new Converter(Tier.MEDIUM, Tier.HIGH, 4000, 20),
            "hv_mv_transformer", new Converter(Tier.HIGH, Tier.MEDIUM, 4000, 20));

    private VoltageRules() { }

    /** Call only for conductors. Transformer input/output ports have their own distinct tiers. */
    public static Tier conductorTier(String bareKind) {
        return "mv_cable".equals(bareKind) ? Tier.MEDIUM : "hv_cable".equals(bareKind) ? Tier.HIGH : Tier.LOW;
    }

    public static boolean isTransformer(String bareKind) {
        return bareKind != null && CONVERTERS.containsKey(bareKind);
    }

    public static Optional<Converter> converter(String bareKind) {
        return bareKind == null ? Optional.empty() : Optional.ofNullable(CONVERTERS.get(bareKind));
    }
}
