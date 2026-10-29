package dev.genesis.core.biology;

import java.util.Objects;

/**
 * Explicit inputs for an abstract reproductive-function model.
 * Values are dimensionless simulation indices, not clinical scores, diagnoses,
 * population estimates, or probabilities of pregnancy. No number of encounters is stored.
 */
public record ReproductiveHealth(
        double ovaBaseline, double spermBaseline, double gestationBaseline, Factors factors) {

    public ReproductiveHealth {
        unit(ovaBaseline, "ovaBaseline");
        unit(spermBaseline, "spermBaseline");
        unit(gestationBaseline, "gestationBaseline");
        Objects.requireNonNull(factors, "factors");
    }

    public static ReproductiveHealth unspecified() {
        return new ReproductiveHealth(0, 0, 0, Factors.none());
    }

    /** An explicit experimental input, not an inferred medical assessment. */
    public static ReproductiveHealth unaffected() {
        return new ReproductiveHealth(1, 1, 1, Factors.none());
    }

    public FunctionalIndices effectiveIndices(BiologicalProfile.ReproductiveCapabilities capabilities) {
        Objects.requireNonNull(capabilities, "capabilities");
        double multiplier = (1 - factors.congenitalBurden()) * (1 - factors.diseaseBurden())
                * (1 - factors.environmentalBurden()) * (1 - factors.substanceBurden())
                * (1 - factors.ageRelatedBurden());
        return new FunctionalIndices(
                capabilities.producesOva() ? ovaBaseline * multiplier : 0,
                capabilities.producesSperm() ? spermBaseline * multiplier : 0,
                capabilities.canGestate() ? gestationBaseline * multiplier : 0);
    }

    public ReproductiveHealth withFactors(Factors updated) {
        return new ReproductiveHealth(ovaBaseline, spermBaseline, gestationBaseline, updated);
    }

    /**
     * Independent, externally supplied burdens. The first slice does not diagnose a
     * disease, infer exposure, or advance an age curve from these fields.
     */
    public record Factors(double congenitalBurden, double diseaseBurden, double environmentalBurden,
                          double substanceBurden, double ageRelatedBurden) {
        public Factors {
            unit(congenitalBurden, "congenitalBurden");
            unit(diseaseBurden, "diseaseBurden");
            unit(environmentalBurden, "environmentalBurden");
            unit(substanceBurden, "substanceBurden");
            unit(ageRelatedBurden, "ageRelatedBurden");
        }

        public static Factors none() { return new Factors(0, 0, 0, 0, 0); }
    }

    public record FunctionalIndices(double ova, double sperm, double gestation) {
        public FunctionalIndices {
            unit(ova, "ova");
            unit(sperm, "sperm");
            unit(gestation, "gestation");
        }

        public static FunctionalIndices none() { return new FunctionalIndices(0, 0, 0); }
    }

    static void unit(double value, String name) {
        if (!Double.isFinite(value) || value < 0 || value > 1)
            throw new IllegalArgumentException(name + " must be finite and within [0, 1]");
    }
}
