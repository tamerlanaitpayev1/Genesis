package dev.genesis.core.biology;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;

import dev.genesis.core.biology.ConditionAssessment.Status;
import dev.genesis.core.biology.ConditionGenome.Alleles;
import dev.genesis.core.biology.Genotype.Chromosomes;
import org.junit.jupiter.api.Test;

class ConditionInheritanceTest {
    private static ConditionGenome genome(Chromosomes chromosomes, int risk, Map<String, Alleles> overrides) {
        Map<String, Alleles> map = new HashMap<>();
        for (HereditaryCondition c : HereditaryConditions.CATALOG)
            if (c.mode() != HereditaryCondition.InheritanceMode.MULTIFACTORIAL) map.put(c.id(), new Alleles(false, false));
        map.putAll(overrides);
        return new ConditionGenome(chromosomes, map, risk, risk);
    }

    private static Status status(String id, ConditionGenome genome, int age) {
        return ConditionAssessment.assess(HereditaryConditions.byId(id).orElseThrow(), genome, age, 0, 99);
    }

    @Test
    void recessiveCarrierCrossGivesRoughlyQuarterAffectedHalfCarriers() {
        Map<String, Alleles> carrier = Map.of(HereditaryConditions.CYSTIC_FIBROSIS, new Alleles(true, false));
        ConditionGenome mother = genome(Chromosomes.XX, 0, carrier), father = genome(Chromosomes.XY, 0, carrier);
        int affected = 0, carriers = 0, n = 4000;
        for (int seed = 0; seed < n; seed++) {
            Status s = status(HereditaryConditions.CYSTIC_FIBROSIS,
                    ConditionGenome.offspring(mother, father, Chromosomes.XX, seed), 100);
            if (s == Status.AFFECTED) affected++;
            if (s == Status.CARRIER) carriers++;
        }
        assertEquals(.25, affected / (double) n, .03);
        assertEquals(.50, carriers / (double) n, .03);
        assertEquals(Status.CARRIER, status(HereditaryConditions.CYSTIC_FIBROSIS, mother, 100));
    }

    @Test
    void dominantVariantAffectsHalfOfChildrenAndRespectsOnsetAge() {
        Map<String, Alleles> variant = Map.of(HereditaryConditions.HUNTINGTON, new Alleles(true, false));
        ConditionGenome mother = genome(Chromosomes.XX, 0, variant), father = genome(Chromosomes.XY, 0, Map.of());
        int withVariant = 0, n = 4000;
        for (int seed = 0; seed < n; seed++) {
            ConditionGenome child = ConditionGenome.offspring(mother, father, Chromosomes.XY, seed);
            if (child.singleGene().get(HereditaryConditions.HUNTINGTON).variantCount() > 0) withVariant++;
        }
        assertEquals(.5, withVariant / (double) n, .03);
        assertEquals(Status.PRESYMPTOMATIC, status(HereditaryConditions.HUNTINGTON, mother, 300));
        assertEquals(Status.AFFECTED, status(HereditaryConditions.HUNTINGTON, mother, 480));
    }

    @Test
    void xLinkedPatternCarrierMotherSonsAffectedDaughtersNeverAffected() {
        Map<String, Alleles> carrier = Map.of(HereditaryConditions.HEMOPHILIA_A, new Alleles(true, false));
        ConditionGenome mother = genome(Chromosomes.XX, 0, carrier), father = genome(Chromosomes.XY, 0, Map.of());
        int sonsAffected = 0, daughtersAffected = 0, daughterCarriers = 0, n = 2000;
        for (int seed = 0; seed < n; seed++) {
            if (status(HereditaryConditions.HEMOPHILIA_A,
                    ConditionGenome.offspring(mother, father, Chromosomes.XY, seed), 50) == Status.AFFECTED) sonsAffected++;
            Status daughter = status(HereditaryConditions.HEMOPHILIA_A,
                    ConditionGenome.offspring(mother, father, Chromosomes.XX, seed), 50);
            if (daughter == Status.AFFECTED) daughtersAffected++;
            if (daughter == Status.CARRIER) daughterCarriers++;
        }
        assertEquals(.5, sonsAffected / (double) n, .04);
        assertEquals(0, daughtersAffected);
        assertEquals(.5, daughterCarriers / (double) n, .04);
    }

    @Test
    void affectedFatherPassesXLinkedVariantToEveryDaughterAndNoSon() {
        Map<String, Alleles> affected = Map.of(HereditaryConditions.HEMOPHILIA_A, new Alleles(true, false));
        ConditionGenome mother = genome(Chromosomes.XX, 0, Map.of()), father = genome(Chromosomes.XY, 0, affected);
        assertEquals(Status.AFFECTED, status(HereditaryConditions.HEMOPHILIA_A, father, 30));
        for (int seed = 0; seed < 300; seed++) {
            assertEquals(Status.CARRIER, status(HereditaryConditions.HEMOPHILIA_A,
                    ConditionGenome.offspring(mother, father, Chromosomes.XX, seed), 10));
            assertEquals(Status.UNAFFECTED, status(HereditaryConditions.HEMOPHILIA_A,
                    ConditionGenome.offspring(mother, father, Chromosomes.XY, seed), 10));
        }
    }

    @Test
    void multifactorialRiskDependsOnGenesAndEnvironmentAndNeverOnOneMarker() {
        HereditaryCondition diabetes = HereditaryConditions.byId(HereditaryConditions.TYPE_2_DIABETES).orElseThrow();
        ConditionGenome highRisk = genome(Chromosomes.XX, 0xFF, Map.of()), midRisk = genome(Chromosomes.XX, 0x0F, Map.of()),
                noRisk = genome(Chromosomes.XX, 0, Map.of());
        assertEquals(Status.UNAFFECTED, ConditionAssessment.assess(diabetes, noRisk, 500, 0, 1));
        assertEquals(Status.UNAFFECTED, ConditionAssessment.assess(diabetes, noRisk, 500, .9, 1));
        assertEquals(Status.UNAFFECTED, ConditionAssessment.assess(diabetes, midRisk, 500, 0, 1));
        assertEquals(Status.AT_RISK, ConditionAssessment.assess(diabetes, midRisk, 500, .5, 1));
        assertEquals(Status.AFFECTED, ConditionAssessment.assess(diabetes, midRisk, 500, .7, 1));
        assertEquals(Status.PRESYMPTOMATIC, ConditionAssessment.assess(diabetes, midRisk, 100, .7, 1));
        assertEquals(Status.AFFECTED, ConditionAssessment.assess(diabetes, highRisk, 500, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ConditionAssessment.assess(diabetes, highRisk, 500, 1.5, 1));
    }

    @Test
    void foundersAreDeterministicAndCatalogFrequenciesAreApplied() {
        assertEquals(ConditionGenome.founder(Ancestry.EUROPEAN, Chromosomes.XX, 5),
                ConditionGenome.founder(Ancestry.EUROPEAN, Chromosomes.XX, 5));
        double africa = sickleAlleleRate(Ancestry.SUB_SAHARAN_AFRICAN), europe = sickleAlleleRate(Ancestry.EUROPEAN);
        assertEquals(.08, africa, .02);
        assertEquals(.005, europe, .006);
        assertTrue(africa > 5 * europe);
        // XY founders can never carry a second X allele.
        for (int i = 0; i < 200; i++)
            assertFalse(ConditionGenome.founder(Ancestry.EAST_ASIAN, Chromosomes.XY, i)
                    .singleGene().get(HereditaryConditions.HEMOPHILIA_A).second());
    }

    @Test
    void sickleTraitIsAnIndividualGenomeFactNotAnAncestryLabel() {
        Map<String, Alleles> trait = Map.of(HereditaryConditions.SICKLE_CELL, new Alleles(true, false));
        Map<String, Alleles> disease = Map.of(HereditaryConditions.SICKLE_CELL, new Alleles(true, true));
        assertTrue(ConditionAssessment.hasSickleTrait(genome(Chromosomes.XX, 0, trait)));
        assertFalse(ConditionAssessment.hasSickleTrait(genome(Chromosomes.XX, 0, disease)));
        assertFalse(ConditionAssessment.hasSickleTrait(genome(Chromosomes.XX, 0, Map.of())));
    }

    @Test
    void invalidTransmissionAndGenomesAreRejected() {
        ConditionGenome xy = genome(Chromosomes.XY, 0, Map.of()), xx = genome(Chromosomes.XX, 0, Map.of());
        assertThrows(IllegalArgumentException.class, () -> ConditionGenome.offspring(xy, xx, Chromosomes.XX, 1));
        assertThrows(IllegalArgumentException.class, () -> ConditionGenome.offspring(xx, xy, Chromosomes.UNSPECIFIED, 1));
        assertThrows(IllegalArgumentException.class, () -> genome(Chromosomes.XY, 0,
                Map.of(HereditaryConditions.HEMOPHILIA_A, new Alleles(false, true))));
        assertThrows(IllegalArgumentException.class, () -> new ConditionGenome(Chromosomes.XX, Map.of(), 0, 0));
    }

    private static double sickleAlleleRate(Ancestry ancestry) {
        int variants = 0, n = 3000;
        for (int i = 0; i < n; i++)
            variants += ConditionGenome.founder(ancestry, Chromosomes.XX, 77L + i)
                    .singleGene().get(HereditaryConditions.SICKLE_CELL).variantCount();
        return variants / (2.0 * n);
    }
}
