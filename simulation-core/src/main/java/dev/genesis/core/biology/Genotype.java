package dev.genesis.core.biology;

import java.util.Objects;

/**
 * Three synthetic teaching markers, never identifiers of human genes or diseases.
 * The restricted XX/XY linkage model neither determines sex development nor
 * represents all human chromosome variations.
 */
public record Genotype(AllelePair dominantMarker, AllelePair recessiveMarker, XLinkedMarker xLinkedMarker) {
    public Genotype {
        Objects.requireNonNull(dominantMarker, "dominantMarker");
        Objects.requireNonNull(recessiveMarker, "recessiveMarker");
        Objects.requireNonNull(xLinkedMarker, "xLinkedMarker");
        if (xLinkedMarker.chromosomes() == Chromosomes.UNSPECIFIED
                && (dominantMarker.variantCount() != 0 || recessiveMarker.variantCount() != 0))
            throw new IllegalArgumentException("Unknown genotype cannot contain specified marker alleles");
    }

    public static Genotype unspecified() {
        return new Genotype(new AllelePair(false, false), new AllelePair(false, false),
                new XLinkedMarker(Chromosomes.UNSPECIFIED, false, false));
    }

    public boolean specified() { return xLinkedMarker.chromosomes() != Chromosomes.UNSPECIFIED; }

    public enum Chromosomes { UNSPECIFIED, XX, XY }

    public record AllelePair(boolean firstVariant, boolean secondVariant) {
        public int variantCount() { return (firstVariant ? 1 : 0) + (secondVariant ? 1 : 0); }
    }

    public record XLinkedMarker(Chromosomes chromosomes, boolean firstVariant, boolean secondVariant) {
        public XLinkedMarker {
            Objects.requireNonNull(chromosomes, "chromosomes");
            if (chromosomes != Chromosomes.XX && secondVariant)
                throw new IllegalArgumentException("The second synthetic X allele exists only in XX");
            if (chromosomes == Chromosomes.UNSPECIFIED && firstVariant)
                throw new IllegalArgumentException("Unknown linkage cannot contain specified alleles");
        }

        public boolean recessiveExpression() {
            return switch (chromosomes) {
                case XX -> firstVariant && secondVariant;
                case XY -> firstVariant;
                case UNSPECIFIED -> false;
            };
        }
    }
}
