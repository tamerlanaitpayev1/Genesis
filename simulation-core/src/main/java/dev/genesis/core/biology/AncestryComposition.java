package dev.genesis.core.biology;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Fraction of an individual's founding lineage drawn from each {@link Ancestry}. It is bookkeeping
 * for display and genealogy; traits are produced by the individual's actual alleles, never read from
 * these shares. Offspring receive the mean of both parents, so mixed descent is represented exactly.
 */
public record AncestryComposition(List<Double> shares) {
    private static final double TOLERANCE = 1e-9;

    public AncestryComposition {
        Objects.requireNonNull(shares, "shares");
        if (shares.size() != Ancestry.values().length)
            throw new IllegalArgumentException("One share per ancestry is required");
        double sum = 0;
        for (Double share : shares) {
            if (share == null || !(share >= 0 && share <= 1))
                throw new IllegalArgumentException("Ancestry share must be within 0..1");
            sum += share;
        }
        if (Math.abs(sum - 1) > TOLERANCE) throw new IllegalArgumentException("Ancestry shares must sum to 1");
        shares = List.copyOf(shares);
    }

    public static AncestryComposition founder(Ancestry ancestry) {
        Objects.requireNonNull(ancestry, "ancestry");
        List<Double> values = new ArrayList<>();
        for (Ancestry candidate : Ancestry.values()) values.add(candidate == ancestry ? 1.0 : 0.0);
        return new AncestryComposition(values);
    }

    public static AncestryComposition offspring(AncestryComposition first, AncestryComposition second) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        List<Double> values = new ArrayList<>();
        for (int i = 0; i < first.shares.size(); i++) values.add((first.shares.get(i) + second.shares.get(i)) / 2);
        return new AncestryComposition(values);
    }

    public double share(Ancestry ancestry) { return shares.get(ancestry.ordinal()); }

    /** Largest share; ties resolve to the lower ordinal and imply nothing beyond bookkeeping. */
    public Ancestry largest() {
        int best = 0;
        for (int i = 1; i < shares.size(); i++) if (shares.get(i) > shares.get(best)) best = i;
        return Ancestry.values()[best];
    }
}
