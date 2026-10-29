package dev.genesis.core.biology;

import java.util.Objects;

/**
 * Polygenic appearance genome: 16 independent biallelic loci, two homologous copies each.
 * A set bit is the "high expression" allele (more pigment / more curl).
 * <pre>
 *   0..5   skin pigmentation (additive)   6..8   hair curl (additive)
 *   9..12  hair pigment (additive)       13..15  eye pigment (additive)
 * </pre>
 * Founder allele frequencies per {@link Ancestry} are explicit game assumptions loosely inspired by
 * the broad geographic gradients of human variation; they are not measured data. Because loci
 * assort independently, mixed-descent children cover a continuous range and siblings differ.
 * Appearance has no effect on needs, health, ability, behaviour, rights or social value.
 */
public record AppearanceGenome(int firstCopy, int secondCopy) {
    public static final int LOCI = 16;
    private static final int MASK = (1 << LOCI) - 1;
    private static final int SKIN = 0, SKIN_COUNT = 6, CURL = 6, CURL_COUNT = 3,
            HAIR = 9, HAIR_COUNT = 4, EYE = 13, EYE_COUNT = 3;

    // Frequency of the high-expression allele, ordered as Ancestry.values().
    private static final double[] SKIN_FREQ = { .92, .14, .38, .68, .45, .55, .88 };
    private static final double[] CURL_FREQ = { .88, .25, .15, .35, .35, .12, .60 };
    private static final double[] HAIR_FREQ = { .98, .55, .97, .96, .90, .97, .95 };
    private static final double[] EYE_FREQ = { .98, .45, .97, .92, .80, .97, .97 };

    public AppearanceGenome {
        if ((firstCopy & ~MASK) != 0 || (secondCopy & ~MASK) != 0)
            throw new IllegalArgumentException("Allele bits outside the 16 appearance loci");
    }

    public static AppearanceGenome founder(Ancestry ancestry, long seed) {
        Objects.requireNonNull(ancestry, "ancestry");
        GeneticsEngine.RandomStream random = new GeneticsEngine.RandomStream(seed);
        return new AppearanceGenome(drawCopy(ancestry, random), drawCopy(ancestry, random));
    }

    /** One copy from each parent, chosen independently per locus (no linkage in this model). */
    public static AppearanceGenome offspring(AppearanceGenome mother, AppearanceGenome father, long seed) {
        Objects.requireNonNull(mother, "mother");
        Objects.requireNonNull(father, "father");
        GeneticsEngine.RandomStream random = new GeneticsEngine.RandomStream(seed);
        return new AppearanceGenome(transmit(mother, random), transmit(father, random));
    }

    public double skinPigmentation() { return count(SKIN, SKIN_COUNT) / (2.0 * SKIN_COUNT); }

    public double hairPigmentation() { return count(HAIR, HAIR_COUNT) / (2.0 * HAIR_COUNT); }

    public double eyePigmentation() { return count(EYE, EYE_COUNT) / (2.0 * EYE_COUNT); }

    public HairTexture hairTexture() {
        int curl = count(CURL, CURL_COUNT);
        if (curl <= 1) return HairTexture.STRAIGHT;
        if (curl <= 3) return HairTexture.WAVY;
        return curl == 4 ? HairTexture.CURLY : HairTexture.COILY;
    }

    public enum HairTexture { STRAIGHT, WAVY, CURLY, COILY }

    private int count(int start, int length) {
        int window = ((1 << length) - 1) << start;
        return Integer.bitCount(firstCopy & window) + Integer.bitCount(secondCopy & window);
    }

    private static int transmit(AppearanceGenome parent, GeneticsEngine.RandomStream random) {
        int result = 0;
        for (int locus = 0; locus < LOCI; locus++) {
            int source = random.bit() ? parent.firstCopy : parent.secondCopy;
            result |= source & (1 << locus);
        }
        return result;
    }

    private static int drawCopy(Ancestry ancestry, GeneticsEngine.RandomStream random) {
        int result = 0, index = ancestry.ordinal();
        for (int locus = 0; locus < LOCI; locus++) {
            double frequency = locus < CURL ? SKIN_FREQ[index] : locus < HAIR ? CURL_FREQ[index]
                    : locus < EYE ? HAIR_FREQ[index] : EYE_FREQ[index];
            if (uniform(random) < frequency) result |= 1 << locus;
        }
        return result;
    }

    static double uniform(GeneticsEngine.RandomStream random) {
        return (random.next() >>> 11) * 0x1.0p-53;
    }
}
