package dev.genesis.fabric.experiment;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.util.dynamic.CodecHolder;
import net.minecraft.world.gen.densityfunction.DensityFunction;

/** Two-dimensional height density; the data pack wraps it in cache_2d before adding the vertical gradient. */
public record ContinentHeight(int radius, long shapeSeed) implements DensityFunction {
    public static final MapCodec<ContinentHeight> CODEC = RecordCodecBuilder.mapCodec(instance -> instance.group(
            Codec.intRange(256, 1024).fieldOf("radius").forGetter(ContinentHeight::radius),
            Codec.LONG.fieldOf("shape_seed").forGetter(ContinentHeight::shapeSeed)
    ).apply(instance, ContinentHeight::new));
    private static final CodecHolder<ContinentHeight> HOLDER = CodecHolder.of(CODEC);

    public ContinentHeight { ContinentTerrain.validateRadius(radius); }

    @Override public double sample(NoisePos pos) {
        return ContinentTerrain.height(pos.blockX(), pos.blockZ(), radius, shapeSeed) / 64.0;
    }
    @Override public void fill(double[] densities, EachApplier applier) { applier.fill(densities, this); }
    @Override public DensityFunction apply(DensityFunctionVisitor visitor) { return visitor.apply(this); }
    @Override public double minValue() { return ContinentTerrain.MIN_HEIGHT / 64.0; }
    @Override public double maxValue() { return ContinentTerrain.MAX_HEIGHT / 64.0; }
    @Override public CodecHolder<? extends DensityFunction> getCodecHolder() { return HOLDER; }
}
