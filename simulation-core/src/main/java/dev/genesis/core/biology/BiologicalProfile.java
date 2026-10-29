package dev.genesis.core.biology;

import java.util.Objects;

/**
 * Independent biological descriptors. Orientation has no intrinsic numerical
 * effect and cannot be inferred from chromosomes, development or capabilities.
 * This slice stores orientation; it does not yet choose romantic partners.
 */
public record BiologicalProfile(int ageMonths, SexDevelopment sexDevelopment,
                                ReproductiveCapabilities reproductiveCapabilities,
                                SexualOrientation sexualOrientation,
                                ReproductiveHealth reproductiveHealth, Genotype genotype) {
    public static final int UNKNOWN_AGE = -1;
    public static final int ADULT_AGE_MONTHS = 216;
    public static final int MAX_AGE_MONTHS = 1800;

    public BiologicalProfile {
        if (ageMonths < UNKNOWN_AGE || ageMonths > MAX_AGE_MONTHS)
            throw new IllegalArgumentException("Age must be unknown or within bounded months");
        Objects.requireNonNull(sexDevelopment, "sexDevelopment");
        Objects.requireNonNull(reproductiveCapabilities, "reproductiveCapabilities");
        Objects.requireNonNull(sexualOrientation, "sexualOrientation");
        Objects.requireNonNull(reproductiveHealth, "reproductiveHealth");
        Objects.requireNonNull(genotype, "genotype");
    }

    public static BiologicalProfile unspecified() {
        return new BiologicalProfile(UNKNOWN_AGE, SexDevelopment.UNSPECIFIED,
                ReproductiveCapabilities.unspecified(), SexualOrientation.UNSPECIFIED,
                ReproductiveHealth.unspecified(), Genotype.unspecified());
    }

    /**
     * An artificial adult starting cohort, not a population survey. Independent
     * local draws do not change the simulation's world RNG or legacy decisions.
     */
    public static BiologicalProfile seededAdult(long seed, int residentId) {
        if (residentId < 0) throw new IllegalArgumentException("Negative resident ID");
        GeneticsEngine.RandomStream random = new GeneticsEngine.RandomStream(
                seed ^ (0x632be59bd9b4e019L * (residentId + 1L)));
        int age = 240 + random.bounded(241);
        boolean female = random.bit();
        SexualOrientation[] orientations = { SexualOrientation.HETEROSEXUAL,
                SexualOrientation.HOMOSEXUAL, SexualOrientation.BISEXUAL,
                SexualOrientation.ASEXUAL, SexualOrientation.OTHER };
        SexualOrientation orientation = orientations[random.bounded(orientations.length)];
        Genotype genotype = GeneticsEngine.seeded(random.next(),
                female ? Genotype.Chromosomes.XX : Genotype.Chromosomes.XY);
        return new BiologicalProfile(age, female ? SexDevelopment.FEMALE : SexDevelopment.MALE,
                new ReproductiveCapabilities(female, !female, female), orientation,
                ReproductiveHealth.unaffected(), genotype);
    }

    public boolean ageKnown() { return ageMonths != UNKNOWN_AGE; }

    /** The experiment's adult-only family boundary, not a physiological maturity claim. */
    public boolean isAdult() { return ageMonths >= ADULT_AGE_MONTHS; }

    public BiologicalProfile advanceMonths(int months) {
        if (!ageKnown() || months < 0 || months > MAX_AGE_MONTHS - ageMonths)
            throw new IllegalArgumentException("Cannot advance unknown age or exceed age bounds");
        return new BiologicalProfile(ageMonths + months, sexDevelopment, reproductiveCapabilities,
                sexualOrientation, reproductiveHealth, genotype);
    }

    public BiologicalProfile withOrientation(SexualOrientation orientation) {
        return new BiologicalProfile(ageMonths, sexDevelopment, reproductiveCapabilities,
                orientation, reproductiveHealth, genotype);
    }

    /** Underage or age-unknown residents are ineligible for this adult-only family model. */
    public ReproductiveHealth.FunctionalIndices familyFunctionIndices() {
        return isAdult() ? reproductiveHealth.effectiveIndices(reproductiveCapabilities)
                : ReproductiveHealth.FunctionalIndices.none();
    }

    public enum SexDevelopment { UNSPECIFIED, FEMALE, MALE, VARIATION }

    public enum SexualOrientation { UNSPECIFIED, HETEROSEXUAL, HOMOSEXUAL, BISEXUAL, ASEXUAL, OTHER }

    public record ReproductiveCapabilities(boolean producesOva, boolean producesSperm, boolean canGestate) {
        /** No capability is assumed from missing legacy data; false here is not a diagnosis. */
        public static ReproductiveCapabilities unspecified() {
            return new ReproductiveCapabilities(false, false, false);
        }
    }
}
