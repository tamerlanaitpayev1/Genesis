package dev.genesis.core.biology;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.Test;

class AncestryAppearanceTest {
    private static double meanSkin(Ancestry ancestry, int count) {
        double sum = 0;
        for (int i = 0; i < count; i++) sum += AppearanceGenome.founder(ancestry, 1000L + i).skinPigmentation();
        return sum / count;
    }

    @Test
    void foundersAreDeterministicPerSeed() {
        assertEquals(AppearanceGenome.founder(Ancestry.EUROPEAN, 7), AppearanceGenome.founder(Ancestry.EUROPEAN, 7));
        assertNotEquals(AppearanceGenome.founder(Ancestry.EUROPEAN, 7), AppearanceGenome.founder(Ancestry.EUROPEAN, 8));
    }

    @Test
    void founderPoolsFollowTheDocumentedFrequencyOrdering() {
        double africa = meanSkin(Ancestry.SUB_SAHARAN_AFRICAN, 400), southAsia = meanSkin(Ancestry.SOUTH_ASIAN, 400),
                eastAsia = meanSkin(Ancestry.EAST_ASIAN, 400), europe = meanSkin(Ancestry.EUROPEAN, 400);
        assertTrue(africa > southAsia && southAsia > eastAsia && eastAsia > europe,
                africa + " " + southAsia + " " + eastAsia + " " + europe);
        assertEquals(.92, africa, .04);
        assertEquals(.14, europe, .04);
    }

    @Test
    void childAllelesComeOnlyFromTheParentsCorrespondingCopies() {
        AppearanceGenome mother = AppearanceGenome.founder(Ancestry.EUROPEAN, 1);
        AppearanceGenome father = AppearanceGenome.founder(Ancestry.SUB_SAHARAN_AFRICAN, 2);
        for (long seed = 0; seed < 200; seed++) {
            AppearanceGenome child = AppearanceGenome.offspring(mother, father, seed);
            assertEquals(0, child.firstCopy() & ~(mother.firstCopy() | mother.secondCopy()));
            assertEquals(0, child.secondCopy() & ~(father.firstCopy() | father.secondCopy()));
            // A locus where both maternal copies are identical must be transmitted exactly.
            int homozygous = ~(mother.firstCopy() ^ mother.secondCopy()) & ((1 << AppearanceGenome.LOCI) - 1);
            assertEquals(mother.firstCopy() & homozygous, child.firstCopy() & homozygous);
        }
        assertEquals(AppearanceGenome.offspring(mother, father, 5), AppearanceGenome.offspring(mother, father, 5));
    }

    @Test
    void mixedDescentGivesContinuousRangeAndSiblingsDiffer() {
        AppearanceGenome mother = AppearanceGenome.founder(Ancestry.EUROPEAN, 11);
        AppearanceGenome father = AppearanceGenome.founder(Ancestry.SUB_SAHARAN_AFRICAN, 12);
        double min = 1, max = 0, sum = 0;
        int count = 400;
        for (int i = 0; i < count; i++) {
            double skin = AppearanceGenome.offspring(mother, father, i).skinPigmentation();
            min = Math.min(min, skin); max = Math.max(max, skin); sum += skin;
        }
        double mean = sum / count;
        assertTrue(mean > Math.min(mother.skinPigmentation(), father.skinPigmentation())
                && mean < Math.max(mother.skinPigmentation(), father.skinPigmentation()));
        assertTrue(max - min > .1, "siblings should span a range, got " + (max - min));
    }

    @Test
    void ancestryCompositionBookkeepingIsExactAndNotATraitSource() {
        AncestryComposition european = AncestryComposition.founder(Ancestry.EUROPEAN);
        AncestryComposition african = AncestryComposition.founder(Ancestry.SUB_SAHARAN_AFRICAN);
        AncestryComposition child = AncestryComposition.offspring(european, african);
        assertEquals(.5, child.share(Ancestry.EUROPEAN), 1e-12);
        assertEquals(.5, child.share(Ancestry.SUB_SAHARAN_AFRICAN), 1e-12);
        AncestryComposition grandchild = AncestryComposition.offspring(child, european);
        assertEquals(.75, grandchild.share(Ancestry.EUROPEAN), 1e-12);
        assertEquals(1, grandchild.shares().stream().mapToDouble(Double::doubleValue).sum(), 1e-12);
        assertThrows(IllegalArgumentException.class, () -> new AncestryComposition(List.of(1.0)));
        assertThrows(IllegalArgumentException.class, () -> new AncestryComposition(
                List.of(.5, .5, .5, 0.0, 0.0, 0.0, 0.0)));
    }

    @Test
    void visualAppearanceIsAGradientEndpointsAndMonotonic() {
        int all = (1 << AppearanceGenome.LOCI) - 1;
        VisualAppearance light = VisualAppearance.of(new AppearanceGenome(0, 0));
        VisualAppearance dark = VisualAppearance.of(new AppearanceGenome(all, all));
        assertEquals(0xFFE0CD, light.skinRgb());
        assertEquals(0x543426, dark.skinRgb());
        assertEquals(AppearanceGenome.HairTexture.STRAIGHT, light.hairTexture());
        assertEquals(AppearanceGenome.HairTexture.COILY, dark.hairTexture());
        int skinLoci = 0b111111;
        VisualAppearance middle = VisualAppearance.of(new AppearanceGenome(skinLoci, 0));
        assertTrue(luminance(light.skinRgb()) > luminance(middle.skinRgb())
                && luminance(middle.skinRgb()) > luminance(dark.skinRgb()));
        assertThrows(IllegalArgumentException.class, () -> new AppearanceGenome(1 << 16, 0));
    }

    private static double luminance(int rgb) {
        return .2126 * ((rgb >> 16) & 255) + .7152 * ((rgb >> 8) & 255) + .0722 * (rgb & 255);
    }
}
