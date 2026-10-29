package dev.genesis.core.biology;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import dev.genesis.core.biology.Genotype.Chromosomes;
import dev.genesis.core.biology.HereditaryCondition.InheritanceMode;

/**
 * Per-individual alleles for the {@link HereditaryConditions} catalog: variant bits for single-gene
 * conditions and 8 risk loci (two copies) for multifactorial ones. This is separate from the legacy
 * three-marker {@link Genotype}, so saved schema-6 states are untouched. Mutation and linkage are not
 * modelled; every founder variant is drawn at the catalog frequency of the chosen ancestry.
 */
public record ConditionGenome(Chromosomes chromosomes, Map<String, Alleles> singleGene,
                              int riskFirstCopy, int riskSecondCopy) {
    public static final int RISK_LOCI = 8;
    private static final int RISK_MASK = (1 << RISK_LOCI) - 1;

    public ConditionGenome {
        Objects.requireNonNull(chromosomes, "chromosomes");
        if (chromosomes == Chromosomes.UNSPECIFIED) throw new IllegalArgumentException("Chromosomes required");
        if ((riskFirstCopy & ~RISK_MASK) != 0 || (riskSecondCopy & ~RISK_MASK) != 0)
            throw new IllegalArgumentException("Risk bits outside the 8 loci");
        singleGene = Map.copyOf(new TreeMap<>(Objects.requireNonNull(singleGene, "singleGene")));
        for (HereditaryCondition condition : HereditaryConditions.CATALOG) {
            if (condition.mode() == InheritanceMode.MULTIFACTORIAL) continue;
            Alleles alleles = singleGene.get(condition.id());
            if (alleles == null) throw new IllegalArgumentException("Missing alleles for " + condition.id());
            if (condition.mode() == InheritanceMode.X_LINKED_RECESSIVE && chromosomes == Chromosomes.XY
                    && alleles.second())
                throw new IllegalArgumentException("XY carries a single X allele");
        }
        long expected = HereditaryConditions.CATALOG.stream()
                .filter(c -> c.mode() != InheritanceMode.MULTIFACTORIAL).count();
        if (singleGene.size() != expected) throw new IllegalArgumentException("Unknown condition alleles");
    }

    public record Alleles(boolean first, boolean second) {
        public int variantCount() { return (first ? 1 : 0) + (second ? 1 : 0); }
    }

    public int riskAlleles() { return Integer.bitCount(riskFirstCopy) + Integer.bitCount(riskSecondCopy); }

    public static ConditionGenome founder(Ancestry ancestry, Chromosomes chromosomes, long seed) {
        Objects.requireNonNull(ancestry, "ancestry");
        GeneticsEngine.RandomStream random = new GeneticsEngine.RandomStream(seed);
        Map<String, Alleles> single = new TreeMap<>();
        int riskFirst = 0, riskSecond = 0;
        for (HereditaryCondition condition : HereditaryConditions.CATALOG) {
            double frequency = condition.frequency(ancestry);
            if (condition.mode() == InheritanceMode.MULTIFACTORIAL) {
                for (int locus = 0; locus < RISK_LOCI; locus++) {
                    if (AppearanceGenome.uniform(random) < frequency) riskFirst |= 1 << locus;
                    if (AppearanceGenome.uniform(random) < frequency) riskSecond |= 1 << locus;
                }
                continue;
            }
            boolean first = AppearanceGenome.uniform(random) < frequency;
            boolean second = AppearanceGenome.uniform(random) < frequency;
            if (condition.mode() == InheritanceMode.X_LINKED_RECESSIVE && chromosomes == Chromosomes.XY)
                second = false;
            single.put(condition.id(), new Alleles(first, second));
        }
        return new ConditionGenome(chromosomes, single, riskFirst, riskSecond);
    }

    /**
     * Mendelian transmission from an XX mother and an XY father. The child's chromosomes are decided
     * by the caller (the same draw that fixes the legacy genotype) so both models stay consistent.
     */
    public static ConditionGenome offspring(ConditionGenome mother, ConditionGenome father,
                                            Chromosomes childChromosomes, long seed) {
        Objects.requireNonNull(mother, "mother");
        Objects.requireNonNull(father, "father");
        Objects.requireNonNull(childChromosomes, "childChromosomes");
        if (mother.chromosomes != Chromosomes.XX || father.chromosomes != Chromosomes.XY
                || childChromosomes == Chromosomes.UNSPECIFIED)
            throw new IllegalArgumentException("The model supports XX mother, XY father and a specified child");
        GeneticsEngine.RandomStream random = new GeneticsEngine.RandomStream(seed);
        Map<String, Alleles> single = new TreeMap<>();
        for (HereditaryCondition condition : HereditaryConditions.CATALOG) {
            if (condition.mode() == InheritanceMode.MULTIFACTORIAL) continue;
            Alleles m = mother.singleGene.get(condition.id()), f = father.singleGene.get(condition.id());
            boolean maternal = random.bit() ? m.first() : m.second();
            if (condition.mode() == InheritanceMode.X_LINKED_RECESSIVE) {
                // The father's single X (first allele) reaches daughters only; a son receives the maternal X.
                single.put(condition.id(), childChromosomes == Chromosomes.XX
                        ? new Alleles(maternal, f.first()) : new Alleles(maternal, false));
            } else {
                single.put(condition.id(), new Alleles(maternal, random.bit() ? f.first() : f.second()));
            }
        }
        int riskFirst = 0, riskSecond = 0;
        for (int locus = 0; locus < RISK_LOCI; locus++) {
            riskFirst |= (random.bit() ? mother.riskFirstCopy : mother.riskSecondCopy) & (1 << locus);
            riskSecond |= (random.bit() ? father.riskFirstCopy : father.riskSecondCopy) & (1 << locus);
        }
        return new ConditionGenome(childChromosomes, single, riskFirst, riskSecond);
    }
}
