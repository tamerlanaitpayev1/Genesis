package dev.genesis.core.biology;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BiologyTest {
    private static final FamilyFormation.Consent FREE = new FamilyFormation.Consent(true, true, true, false, true);
    private static final Genotype.AllelePair REFERENCE = new Genotype.AllelePair(false, false);

    private static Genotype genotype(Genotype.AllelePair dominant, Genotype.AllelePair recessive,
                                     Genotype.Chromosomes chromosomes, boolean firstX, boolean secondX) {
        return new Genotype(dominant, recessive, new Genotype.XLinkedMarker(chromosomes, firstX, secondX));
    }

    private static BiologicalProfile adult(BiologicalProfile.SexDevelopment development,
                                           BiologicalProfile.ReproductiveCapabilities capabilities) {
        return new BiologicalProfile(300, development, capabilities, BiologicalProfile.SexualOrientation.UNSPECIFIED,
                ReproductiveHealth.unaffected(), Genotype.unspecified());
    }

    private static FamilyFormation.Participant participant(int id, BiologicalProfile profile) {
        return new FamilyFormation.Participant(id, profile, FREE);
    }

    private static BiologicalProfile age(BiologicalProfile source, int ageMonths) {
        return new BiologicalProfile(ageMonths, source.sexDevelopment(), source.reproductiveCapabilities(),
                source.sexualOrientation(), source.reproductiveHealth(), source.genotype());
    }

    @Test
    void legacyUnknownProfileDoesNotInventAdulthoodOrFertility() {
        BiologicalProfile unknown = BiologicalProfile.unspecified();
        assertEquals(-1, unknown.ageMonths());
        assertFalse(unknown.ageKnown());
        assertFalse(unknown.isAdult());
        assertFalse(unknown.genotype().specified());
        assertEquals(ReproductiveHealth.FunctionalIndices.none(), unknown.familyFunctionIndices());
        assertEquals(FamilyFormation.Reason.AGE_UNKNOWN,
                FamilyFormation.adoption(List.of(participant(0, unknown))).reason());
        assertThrows(IllegalArgumentException.class, () -> unknown.advanceMonths(1));
    }

    @Test
    void ageBoundariesAreExplicitAndCannotWrap() {
        BiologicalProfile original = BiologicalProfile.seededAdult(1, 0);
        assertFalse(age(original, 215).isAdult());
        assertTrue(age(original, 216).isAdult());
        assertEquals(216, age(original, 215).advanceMonths(1).ageMonths());
        assertEquals(1800, age(original, 1800).advanceMonths(0).ageMonths());
        assertThrows(IllegalArgumentException.class, () -> age(original, -2));
        assertThrows(IllegalArgumentException.class, () -> age(original, 1801));
        assertThrows(IllegalArgumentException.class, () -> original.advanceMonths(-1));
        assertThrows(IllegalArgumentException.class, () -> original.advanceMonths(Integer.MAX_VALUE));
    }

    @Test
    void seededCohortReplaysWithoutSharedMutableRng() {
        Set<BiologicalProfile> cohort = new HashSet<>();
        for (int id = 0; id < 32; id++) {
            BiologicalProfile profile = BiologicalProfile.seededAdult(47, id);
            assertEquals(profile, BiologicalProfile.seededAdult(47, id));
            assertTrue(profile.ageMonths() >= 240 && profile.ageMonths() <= 480);
            assertTrue(profile.isAdult());
            cohort.add(profile);
        }
        assertEquals(32, cohort.size());
        BiologicalProfile first = BiologicalProfile.seededAdult(47, 0);
        BiologicalProfile.seededAdult(99, 26);
        assertEquals(first, BiologicalProfile.seededAdult(47, 0));
        assertThrows(IllegalArgumentException.class, () -> BiologicalProfile.seededAdult(1, -1));
    }

    @Test
    void orientationChangesNoBiologicalIndicesGenotypeOrConsentEligibility() {
        BiologicalProfile original = BiologicalProfile.seededAdult(3, 0);
        for (BiologicalProfile.SexualOrientation orientation : BiologicalProfile.SexualOrientation.values()) {
            BiologicalProfile updated = original.withOrientation(orientation);
            assertEquals(original.ageMonths(), updated.ageMonths());
            assertEquals(original.sexDevelopment(), updated.sexDevelopment());
            assertEquals(original.reproductiveCapabilities(), updated.reproductiveCapabilities());
            assertEquals(original.reproductiveHealth(), updated.reproductiveHealth());
            assertEquals(original.familyFunctionIndices(), updated.familyFunctionIndices());
            assertEquals(original.genotype(), updated.genotype());
            assertEquals(FamilyFormation.adoption(List.of(participant(0, original))),
                    FamilyFormation.adoption(List.of(participant(0, updated))));
        }
    }

    @Test
    void sexDevelopmentAndGameteFunctionsAreIndependentDescriptors() {
        var capabilities = new BiologicalProfile.ReproductiveCapabilities(true, false, false);
        for (BiologicalProfile.SexDevelopment development : BiologicalProfile.SexDevelopment.values()) {
            BiologicalProfile profile = adult(development, capabilities);
            assertEquals(new ReproductiveHealth.FunctionalIndices(1, 0, 0), profile.familyFunctionIndices());
        }
        assertEquals(ReproductiveHealth.FunctionalIndices.none(), adult(BiologicalProfile.SexDevelopment.FEMALE,
                BiologicalProfile.ReproductiveCapabilities.unspecified()).familyFunctionIndices());
    }

    @Test
    void burdensAndCapabilitiesAffectSeparateFunctionIndicesWithoutADiagnosisFlag() {
        var capabilities = new BiologicalProfile.ReproductiveCapabilities(true, true, true);
        var health = new ReproductiveHealth(0.8, 0.6, 0.9,
                new ReproductiveHealth.Factors(0, 0.2, 0.5, 0, 0));
        var values = health.effectiveIndices(capabilities);
        assertEquals(0.32, values.ova(), 1e-12);
        assertEquals(0.24, values.sperm(), 1e-12);
        assertEquals(0.36, values.gestation(), 1e-12);
        assertEquals(0, health.effectiveIndices(
                new BiologicalProfile.ReproductiveCapabilities(false, true, true)).ova());
        assertEquals(0.8, health.withFactors(ReproductiveHealth.Factors.none())
                .effectiveIndices(capabilities).ova());
        assertEquals(ReproductiveHealth.FunctionalIndices.none(),
                health.withFactors(new ReproductiveHealth.Factors(0, 0, 0, 1, 0))
                        .effectiveIndices(capabilities));
    }

    @Test
    void reproductiveAndEnvironmentInputsRejectNanInfinityAndOutOfRange() {
        assertThrows(IllegalArgumentException.class,
                () -> new ReproductiveHealth(Double.NaN, 1, 1, ReproductiveHealth.Factors.none()));
        assertThrows(IllegalArgumentException.class,
                () -> new ReproductiveHealth.Factors(0, Double.POSITIVE_INFINITY, 0, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new ReproductiveHealth.FunctionalIndices(0, -0.01, 0));
        assertThrows(IllegalArgumentException.class, () -> new Phenotype.Environment(1.01, 0));
        assertThrows(IllegalArgumentException.class, () -> new Phenotype.Environment(1, Double.NaN));
    }

    @Test
    void dominantSyntheticMarkerExpressesInEveryHeterozygousOffspring() {
        Genotype ova = genotype(new Genotype.AllelePair(true, true), REFERENCE, Genotype.Chromosomes.XX, false, false);
        Genotype sperm = genotype(REFERENCE, REFERENCE, Genotype.Chromosomes.XY, false, false);
        for (long seed = 0; seed < 64; seed++) {
            Genotype child = GeneticsEngine.inherit(ova, sperm, seed);
            assertEquals(1, child.dominantMarker().variantCount());
            assertTrue(GeneticsEngine.express(child, Phenotype.Environment.neutral()).dominantMarkerExpressed());
        }
    }

    @Test
    void recessiveSyntheticMarkerDoesNotExpressInCarriers() {
        Genotype ova = genotype(REFERENCE, new Genotype.AllelePair(true, true), Genotype.Chromosomes.XX, false, false);
        Genotype sperm = genotype(REFERENCE, REFERENCE, Genotype.Chromosomes.XY, false, false);
        for (long seed = 0; seed < 64; seed++) {
            Genotype child = GeneticsEngine.inherit(ova, sperm, seed);
            assertEquals(1, child.recessiveMarker().variantCount());
            assertFalse(GeneticsEngine.express(child, Phenotype.Environment.neutral()).recessiveMarkerExpressed());
        }
    }

    @Test
    void heterozygousParentsProduceAllMendelianCombinationsWithoutMutation() {
        var carrier = new Genotype.AllelePair(true, false);
        Genotype ova = genotype(carrier, carrier, Genotype.Chromosomes.XX, false, false);
        Genotype sperm = genotype(carrier, carrier, Genotype.Chromosomes.XY, false, false);
        Set<Integer> dominantCounts = new HashSet<>(), recessiveCounts = new HashSet<>();
        for (long seed = 0; seed < 128; seed++) {
            Genotype child = GeneticsEngine.inherit(ova, sperm, seed);
            dominantCounts.add(child.dominantMarker().variantCount());
            recessiveCounts.add(child.recessiveMarker().variantCount());
            Phenotype expression = GeneticsEngine.express(child, Phenotype.Environment.neutral());
            assertEquals(child.dominantMarker().variantCount() > 0, expression.dominantMarkerExpressed());
            assertEquals(child.recessiveMarker().variantCount() == 2, expression.recessiveMarkerExpressed());
        }
        assertEquals(Set.of(0, 1, 2), dominantCounts);
        assertEquals(Set.of(0, 1, 2), recessiveCounts);
    }

    @Test
    void paternalSyntheticXVariantPassesToXxOffspringButNeverViaY() {
        Genotype ova = genotype(REFERENCE, REFERENCE, Genotype.Chromosomes.XX, false, false);
        Genotype sperm = genotype(REFERENCE, REFERENCE, Genotype.Chromosomes.XY, true, false);
        Set<Genotype.Chromosomes> observed = new HashSet<>();
        for (long seed = 0; seed < 64; seed++) {
            var marker = GeneticsEngine.inherit(ova, sperm, seed).xLinkedMarker();
            observed.add(marker.chromosomes());
            assertFalse(marker.firstVariant());
            assertEquals(marker.chromosomes() == Genotype.Chromosomes.XX, marker.secondVariant());
            assertFalse(marker.recessiveExpression());
        }
        assertEquals(Set.of(Genotype.Chromosomes.XX, Genotype.Chromosomes.XY), observed);
    }

    @Test
    void maternalSyntheticXVariantExpressesInSingleCopyXyOffspring() {
        Genotype ova = genotype(REFERENCE, REFERENCE, Genotype.Chromosomes.XX, true, true);
        Genotype sperm = genotype(REFERENCE, REFERENCE, Genotype.Chromosomes.XY, false, false);
        for (long seed = 0; seed < 64; seed++) {
            Genotype child = GeneticsEngine.inherit(ova, sperm, seed);
            assertTrue(child.xLinkedMarker().firstVariant());
            assertFalse(child.xLinkedMarker().secondVariant());
            assertEquals(child.xLinkedMarker().chromosomes() == Genotype.Chromosomes.XY,
                    GeneticsEngine.express(child, Phenotype.Environment.neutral()).xLinkedMarkerExpressed());
        }
    }

    @Test
    void inheritanceIsSeededAndDoesNotConsumeLaterDraws() {
        Genotype ova = GeneticsEngine.seeded(9, Genotype.Chromosomes.XX);
        Genotype sperm = GeneticsEngine.seeded(12, Genotype.Chromosomes.XY);
        Genotype original = GeneticsEngine.inherit(ova, sperm, 2026);
        GeneticsEngine.inherit(ova, sperm, 10);
        assertEquals(original, GeneticsEngine.inherit(ova, sperm, 2026));
        assertEquals(ova, GeneticsEngine.seeded(9, Genotype.Chromosomes.XX));
    }

    @Test
    void unsupportedLinkageIsRejectedInsteadOfFabricatingAlleles() {
        Genotype xx = GeneticsEngine.seeded(1, Genotype.Chromosomes.XX);
        Genotype xy = GeneticsEngine.seeded(2, Genotype.Chromosomes.XY);
        assertThrows(IllegalArgumentException.class, () -> GeneticsEngine.inherit(Genotype.unspecified(), xy, 1));
        assertThrows(IllegalArgumentException.class, () -> GeneticsEngine.inherit(xx, xx, 1));
        assertThrows(IllegalArgumentException.class,
                () -> new Genotype.XLinkedMarker(Genotype.Chromosomes.XY, false, true));
        assertThrows(IllegalArgumentException.class,
                () -> genotype(new Genotype.AllelePair(true, false), REFERENCE,
                        Genotype.Chromosomes.UNSPECIFIED, false, false));
    }

    @Test
    void environmentChangesSyntheticExpressionWithoutChangingInheritedAlleles() {
        Genotype genotype = genotype(new Genotype.AllelePair(true, false), REFERENCE,
                Genotype.Chromosomes.XX, false, false);
        Phenotype neutral = GeneticsEngine.express(genotype, Phenotype.Environment.neutral());
        Phenotype burdened = GeneticsEngine.express(genotype, new Phenotype.Environment(0.5, 0.4));
        assertTrue(neutral.dominantMarkerExpressed());
        assertTrue(burdened.dominantMarkerExpressed());
        assertEquals(1, neutral.markerIntensity());
        assertEquals(0.3, burdened.markerIntensity(), 1e-12);
        assertEquals(new Genotype.AllelePair(true, false), genotype.dominantMarker());
        assertEquals(Phenotype.unspecified(),
                GeneticsEngine.express(Genotype.unspecified(), Phenotype.Environment.neutral()));
        assertThrows(IllegalArgumentException.class, () -> new Phenotype(false, true, false, false, 1));
    }

    @Test
    void immatureParticipantsCannotAuthorizeFamilyDespiteAnAgreementFlag() {
        BiologicalProfile grown = BiologicalProfile.seededAdult(4, 0);
        var child = participant(0, age(grown, 215));
        assertEquals(FamilyFormation.Reason.NOT_ADULT, FamilyFormation.adoption(List.of(child)).reason());
        var ova = participant(1, adult(BiologicalProfile.SexDevelopment.FEMALE,
                new BiologicalProfile.ReproductiveCapabilities(true, false, true)));
        var sperm = participant(2, adult(BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(false, true, false)));
        assertEquals(FamilyFormation.Reason.NOT_ADULT,
                FamilyFormation.biological(List.of(child), ova, sperm, ova).reason());
        assertEquals(ReproductiveHealth.FunctionalIndices.none(), child.profile().familyFunctionIndices());
    }

    @Test
    void agreementUnderPressureOrUnsafeRefusalIsNotFreeConsent() {
        BiologicalProfile adult = BiologicalProfile.seededAdult(4, 0);
        List<FamilyFormation.Consent> invalid = List.of(
                new FamilyFormation.Consent(false, true, true, false, true),
                new FamilyFormation.Consent(true, false, true, false, true),
                new FamilyFormation.Consent(true, true, false, false, true),
                new FamilyFormation.Consent(true, true, true, true, true),
                new FamilyFormation.Consent(true, true, true, false, false));
        for (FamilyFormation.Consent consent : invalid)
            assertEquals(FamilyFormation.Reason.NO_FREE_AGREEMENT,
                    FamilyFormation.adoption(List.of(new FamilyFormation.Participant(0, adult, consent))).reason());
    }

    @Test
    void sameSexCaregiversAndAbsentGameteFunctionsDoNotPreventAdoption() {
        var profile = adult(BiologicalProfile.SexDevelopment.MALE,
                BiologicalProfile.ReproductiveCapabilities.unspecified())
                .withOrientation(BiologicalProfile.SexualOrientation.HOMOSEXUAL);
        var result = FamilyFormation.adoption(List.of(participant(0, profile), participant(1, profile)));
        assertTrue(result.eligible());
        assertEquals(List.of(0, 1), result.caregiverIds());
        assertTrue(result.geneticContributorIds().isEmpty());
        assertEquals(-1, result.gestationalParticipantId());
    }

    @Test
    void biologicalEligibilityChecksFunctionsNotSexLabelsOrOrientation() {
        var ova = participant(1, adult(BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(true, false, true))
                .withOrientation(BiologicalProfile.SexualOrientation.ASEXUAL));
        var sperm = participant(2, adult(BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(false, true, false))
                .withOrientation(BiologicalProfile.SexualOrientation.HOMOSEXUAL));
        assertTrue(FamilyFormation.biological(List.of(ova, sperm), ova, sperm, ova).eligible());
        var noOva = participant(1, adult(BiologicalProfile.SexDevelopment.FEMALE,
                BiologicalProfile.ReproductiveCapabilities.unspecified()));
        assertEquals(FamilyFormation.Reason.FUNCTION_NOT_ESTABLISHED,
                FamilyFormation.biological(List.of(noOva, sperm), noOva, sperm, noOva).reason());
    }

    @Test
    void caregivingGeneticAndGestationalRolesRemainDistinct() {
        var caregiver = participant(0, adult(BiologicalProfile.SexDevelopment.VARIATION,
                BiologicalProfile.ReproductiveCapabilities.unspecified()));
        var ova = participant(1, adult(BiologicalProfile.SexDevelopment.FEMALE,
                new BiologicalProfile.ReproductiveCapabilities(true, false, false)));
        var sperm = participant(2, adult(BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(false, true, false)));
        var gestation = participant(3, adult(BiologicalProfile.SexDevelopment.FEMALE,
                new BiologicalProfile.ReproductiveCapabilities(false, false, true)));
        var result = FamilyFormation.biological(List.of(caregiver), ova, sperm, gestation);
        assertTrue(result.eligible());
        assertEquals(List.of(0), result.caregiverIds());
        assertEquals(List.of(1, 2), result.geneticContributorIds());
        assertEquals(3, result.gestationalParticipantId());
        var pressuredDonor = new FamilyFormation.Participant(1, ova.profile(),
                new FamilyFormation.Consent(true, true, true, true, true));
        assertEquals(FamilyFormation.Reason.NO_FREE_AGREEMENT,
                FamilyFormation.biological(List.of(caregiver), pressuredDonor, sperm, gestation).reason());
    }

    @Test
    void familyProposalRejectsConflictingIdentitiesAndOversizedLists() {
        var ova = participant(0, adult(BiologicalProfile.SexDevelopment.FEMALE,
                new BiologicalProfile.ReproductiveCapabilities(true, false, true)));
        var sperm = participant(1, adult(BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(false, true, false)));
        assertThrows(IllegalArgumentException.class, () -> FamilyFormation.adoption(List.of()));
        assertThrows(IllegalArgumentException.class, () -> FamilyFormation.adoption(List.of(ova, ova)));
        assertThrows(IllegalArgumentException.class, () -> FamilyFormation.adoption(IntStream.range(0, 9)
                .mapToObj(id -> participant(id, ova.profile())).toList()));
        assertThrows(IllegalArgumentException.class, () -> FamilyFormation.biological(List.of(ova), ova, ova, ova));
        var conflictingConsent = new FamilyFormation.Participant(0, ova.profile(), FamilyFormation.Consent.absent());
        assertThrows(IllegalArgumentException.class,
                () -> FamilyFormation.biological(List.of(ova, sperm), conflictingConsent, sperm, ova));
        assertThrows(IllegalArgumentException.class,
                () -> new FamilyFormation.Assessment(FamilyFormation.Route.ADOPTION, FamilyFormation.Reason.ELIGIBLE,
                        List.of(0), List.of(1, 2), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new FamilyFormation.Assessment(FamilyFormation.Route.BIOLOGICAL, FamilyFormation.Reason.ELIGIBLE,
                        List.of(0), List.of(1, 1), 0));
    }
}
