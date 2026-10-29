package dev.genesis.core.biology;

import java.util.List;
import java.util.Objects;

/**
 * Catalog entry for a heritable condition. Inheritance modes follow textbook patterns (see
 * MedlinePlus "Inheritance patterns"); onset, penetrance and allele frequencies are explicit game
 * values, inflated where needed so conditions are observable in a small population. They are not
 * clinical predictions, prevalence data or statements about any real group of people.
 * A condition never alters personality, intelligence, morality, rights or social value.
 *
 * @param ancestryFrequency variant allele frequency per founding population, ordered as {@link Ancestry}
 */
public record HereditaryCondition(String id, String name, InheritanceMode mode, int onsetMonths,
                                  double penetrance, List<Double> ancestryFrequency, String note) {
    public HereditaryCondition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(note, "note");
        if (onsetMonths < 0 || onsetMonths > BiologicalProfile.MAX_AGE_MONTHS)
            throw new IllegalArgumentException("Onset must be within life bounds");
        if (!(penetrance > 0 && penetrance <= 1)) throw new IllegalArgumentException("Penetrance must be in (0,1]");
        if (ancestryFrequency.size() != Ancestry.values().length)
            throw new IllegalArgumentException("One frequency per ancestry is required");
        for (Double f : ancestryFrequency)
            if (f == null || !(f >= 0 && f <= 1)) throw new IllegalArgumentException("Frequency must be 0..1");
        ancestryFrequency = List.copyOf(ancestryFrequency);
    }

    public double frequency(Ancestry ancestry) { return ancestryFrequency.get(ancestry.ordinal()); }

    public enum InheritanceMode { AUTOSOMAL_DOMINANT, AUTOSOMAL_RECESSIVE, X_LINKED_RECESSIVE, MULTIFACTORIAL }
}
