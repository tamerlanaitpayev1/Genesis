package dev.genesis.core.biology;

import java.util.Objects;

import dev.genesis.core.biology.Genotype.Chromosomes;
import dev.genesis.core.biology.HereditaryCondition.InheritanceMode;

/**
 * Turns genes + age + environment into an observable state. True state only: a resident or
 * caregiver does not automatically know it (diagnosis is a separate, later knowledge process).
 * Penetrance is applied with a deterministic per-resident draw, so reload gives the same result.
 */
public final class ConditionAssessment {
    private static final double LIABILITY_THRESHOLD = .55, AT_RISK_THRESHOLD = .40;

    private ConditionAssessment() { }

    public enum Status {
        /** No variant relevant to this condition. */
        UNAFFECTED,
        /** Heterozygous recessive or XX with one X variant: healthy, can pass the variant on. */
        CARRIER,
        /** Genetically affected but below onset age. */
        PRESYMPTOMATIC,
        /** Genetically affected, reduced penetrance, did not express. */
        NON_PENETRANT,
        /** Multifactorial liability above the at-risk line but below the threshold. */
        AT_RISK,
        AFFECTED
    }

    /**
     * @param environmentLoad 0..1 abstract load (poor nutrition, stress, inactivity); only used by
     *                        multifactorial conditions. It is a circumstance, not a moral judgement.
     * @param residentSeed    stable per-resident value used for the penetrance draw
     */
    public static Status assess(HereditaryCondition condition, ConditionGenome genome, int ageMonths,
                                double environmentLoad, long residentSeed) {
        Objects.requireNonNull(condition, "condition");
        Objects.requireNonNull(genome, "genome");
        if (ageMonths < 0 || ageMonths > BiologicalProfile.MAX_AGE_MONTHS)
            throw new IllegalArgumentException("Age outside bounds");
        if (!(environmentLoad >= 0 && environmentLoad <= 1))
            throw new IllegalArgumentException("Environment load must be 0..1");
        if (condition.mode() == InheritanceMode.MULTIFACTORIAL) return multifactorial(condition, genome, ageMonths,
                environmentLoad);
        ConditionGenome.Alleles alleles = genome.singleGene().get(condition.id());
        boolean affectedGenotype;
        boolean carrier = false;
        switch (condition.mode()) {
            case AUTOSOMAL_DOMINANT -> affectedGenotype = alleles.variantCount() >= 1;
            case AUTOSOMAL_RECESSIVE -> {
                affectedGenotype = alleles.variantCount() == 2;
                carrier = alleles.variantCount() == 1;
            }
            case X_LINKED_RECESSIVE -> {
                if (genome.chromosomes() == Chromosomes.XY) affectedGenotype = alleles.first();
                else {
                    affectedGenotype = alleles.first() && alleles.second();
                    carrier = alleles.variantCount() == 1;
                }
            }
            default -> throw new IllegalStateException("Unreachable mode");
        }
        if (!affectedGenotype) return carrier ? Status.CARRIER : Status.UNAFFECTED;
        if (penetranceDraw(condition, residentSeed) >= condition.penetrance()) return Status.NON_PENETRANT;
        return ageMonths >= condition.onsetMonths() ? Status.AFFECTED : Status.PRESYMPTOMATIC;
    }

    private static Status multifactorial(HereditaryCondition condition, ConditionGenome genome, int ageMonths,
                                         double environmentLoad) {
        double liability = .6 * genome.riskAlleles() / (2.0 * ConditionGenome.RISK_LOCI) + .4 * environmentLoad;
        if (liability >= LIABILITY_THRESHOLD) return ageMonths >= condition.onsetMonths()
                ? Status.AFFECTED : Status.PRESYMPTOMATIC;
        return liability >= AT_RISK_THRESHOLD ? Status.AT_RISK : Status.UNAFFECTED;
    }

    private static double penetranceDraw(HereditaryCondition condition, long residentSeed) {
        long mixed = residentSeed ^ ((long) condition.id().hashCode() * 0x9e3779b97f4a7c15L);
        return AppearanceGenome.uniform(new GeneticsEngine.RandomStream(mixed));
    }

    /** Carrier of exactly one sickle-like recessive allele (the game's malaria-resistance carrier effect). */
    public static boolean hasSickleTrait(ConditionGenome genome) {
        return genome.singleGene().get(HereditaryConditions.SICKLE_CELL).variantCount() == 1;
    }
}
