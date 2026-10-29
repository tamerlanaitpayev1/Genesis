package dev.genesis.core.biology;

/**
 * Observable synthetic marker expression. Intensity has no effects on needs,
 * health, intelligence, personality, cooperation, status, or reproductive function.
 */
public record Phenotype(boolean specified, boolean dominantMarkerExpressed,
                        boolean recessiveMarkerExpressed, boolean xLinkedMarkerExpressed,
                        double markerIntensity) {
    public Phenotype {
        ReproductiveHealth.unit(markerIntensity, "markerIntensity");
        if (!specified && (dominantMarkerExpressed || recessiveMarkerExpressed
                || xLinkedMarkerExpressed || markerIntensity != 0))
            throw new IllegalArgumentException("Unknown phenotype cannot claim observed expression");
        if (!(dominantMarkerExpressed || recessiveMarkerExpressed || xLinkedMarkerExpressed)
                && markerIntensity != 0)
            throw new IllegalArgumentException("Absent synthetic markers have no marker intensity");
    }

    public static Phenotype unspecified() { return new Phenotype(false, false, false, false, 0); }

    /** Illustrative inputs, not measured human gene-expression or disease exposures. */
    public record Environment(double nutrition, double environmentalStress) {
        public Environment {
            ReproductiveHealth.unit(nutrition, "nutrition");
            ReproductiveHealth.unit(environmentalStress, "environmentalStress");
        }

        public static Environment neutral() { return new Environment(1, 0); }
    }
}
