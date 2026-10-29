package dev.genesis.core.biology;

import java.util.Objects;

/**
 * Bounded Mendelian teaching model. Unsupported linkage is a model limitation,
 * not a conclusion about a person's reproductive capabilities.
 * All draws are local to the supplied seed; this never consumes a world RNG.
 */
public final class GeneticsEngine {
    private GeneticsEngine() { }

    public static Genotype inherit(Genotype ovaContributor, Genotype spermContributor, long seed) {
        Objects.requireNonNull(ovaContributor, "ovaContributor");
        Objects.requireNonNull(spermContributor, "spermContributor");
        if (ovaContributor.xLinkedMarker().chromosomes() != Genotype.Chromosomes.XX
                || spermContributor.xLinkedMarker().chromosomes() != Genotype.Chromosomes.XY)
            throw new IllegalArgumentException("The teaching model supports only XX ova and XY sperm linkage");
        RandomStream random = new RandomStream(seed);
        Genotype.AllelePair dominant = inheritPair(ovaContributor.dominantMarker(),
                spermContributor.dominantMarker(), random);
        Genotype.AllelePair recessive = inheritPair(ovaContributor.recessiveMarker(),
                spermContributor.recessiveMarker(), random);
        boolean maternalX = random.bit() ? ovaContributor.xLinkedMarker().firstVariant()
                : ovaContributor.xLinkedMarker().secondVariant();
        boolean paternalX = random.bit();
        Genotype.XLinkedMarker linked = new Genotype.XLinkedMarker(
                paternalX ? Genotype.Chromosomes.XX : Genotype.Chromosomes.XY,
                maternalX, paternalX && spermContributor.xLinkedMarker().firstVariant());
        return new Genotype(dominant, recessive, linked);
    }

    public static Phenotype express(Genotype genotype, Phenotype.Environment environment) {
        Objects.requireNonNull(genotype, "genotype");
        Objects.requireNonNull(environment, "environment");
        if (!genotype.specified()) return Phenotype.unspecified();
        boolean dominant = genotype.dominantMarker().variantCount() > 0;
        boolean recessive = genotype.recessiveMarker().variantCount() == 2;
        boolean linked = genotype.xLinkedMarker().recessiveExpression();
        double intensity = dominant || recessive || linked
                ? environment.nutrition() * (1 - environment.environmentalStress()) : 0;
        return new Phenotype(true, dominant, recessive, linked, intensity);
    }

    /** Arbitrary varied test inputs; marker frequencies have no real-world interpretation. */
    public static Genotype seeded(long seed, Genotype.Chromosomes chromosomes) {
        Objects.requireNonNull(chromosomes, "chromosomes");
        if (chromosomes == Genotype.Chromosomes.UNSPECIFIED) return Genotype.unspecified();
        RandomStream random = new RandomStream(seed);
        return new Genotype(new Genotype.AllelePair(random.bit(), random.bit()),
                new Genotype.AllelePair(random.bit(), random.bit()),
                new Genotype.XLinkedMarker(chromosomes, random.bit(),
                        chromosomes == Genotype.Chromosomes.XX && random.bit()));
    }

    private static Genotype.AllelePair inheritPair(Genotype.AllelePair first, Genotype.AllelePair second,
                                                   RandomStream random) {
        return new Genotype.AllelePair(random.bit() ? first.firstVariant() : first.secondVariant(),
                random.bit() ? second.firstVariant() : second.secondVariant());
    }

    /** Explicit SplitMix64 stream makes replay independent of library RNG implementations. */
    static final class RandomStream {
        private long state;

        RandomStream(long seed) { state = seed; }

        long next() {
            long value = (state += 0x9e3779b97f4a7c15L);
            value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
            value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
            return value ^ (value >>> 31);
        }

        boolean bit() { return (next() & 1L) != 0; }

        int bounded(int bound) { return (int) Long.remainderUnsigned(next(), bound); }
    }
}
