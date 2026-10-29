package dev.genesis.fabric.experiment;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.source.BiomeSource;
import net.minecraft.world.biome.source.util.MultiNoiseUtil;

import java.util.stream.Stream;

/** Vanilla biome entries retain their vegetation, ore features, carvers and spawning rules. */
public final class ContinentBiomes extends BiomeSource {
    public static final MapCodec<ContinentBiomes> CODEC = RecordCodecBuilder.mapCodec(instance -> instance.group(
            Codec.intRange(256, 1024).fieldOf("radius").forGetter(source -> source.radius),
            Codec.LONG.fieldOf("shape_seed").forGetter(source -> source.shapeSeed),
            Biome.REGISTRY_CODEC.fieldOf("plains").forGetter(source -> source.plains),
            Biome.REGISTRY_CODEC.fieldOf("forest").forGetter(source -> source.forest),
            Biome.REGISTRY_CODEC.fieldOf("taiga").forGetter(source -> source.taiga),
            Biome.REGISTRY_CODEC.fieldOf("beach").forGetter(source -> source.beach),
            Biome.REGISTRY_CODEC.fieldOf("ocean").forGetter(source -> source.ocean)
    ).apply(instance, ContinentBiomes::new));
    private final int radius;
    private final long shapeSeed;
    private final RegistryEntry<Biome> plains, forest, taiga, beach, ocean;

    public ContinentBiomes(int radius, long shapeSeed, RegistryEntry<Biome> plains,
                           RegistryEntry<Biome> forest, RegistryEntry<Biome> taiga,
                           RegistryEntry<Biome> beach, RegistryEntry<Biome> ocean) {
        ContinentTerrain.validateRadius(radius);
        this.radius = radius; this.shapeSeed = shapeSeed;
        this.plains = plains; this.forest = forest; this.taiga = taiga; this.beach = beach; this.ocean = ocean;
    }

    @Override protected MapCodec<? extends BiomeSource> getCodec() { return CODEC; }
    @Override protected Stream<RegistryEntry<Biome>> biomeStream() { return Stream.of(plains, forest, taiga, beach, ocean); }
    @Override public RegistryEntry<Biome> getBiome(int x, int y, int z, MultiNoiseUtil.MultiNoiseSampler sampler) {
        // Biome coordinates are quart coordinates, rather than block coordinates.
        int blockX = x * 4, blockZ = z * 4;
        double height = ContinentTerrain.height(blockX, blockZ, radius, shapeSeed);
        if (height < ContinentTerrain.SEA_LEVEL - 2) return ocean;
        if (height < ContinentTerrain.SEA_LEVEL + 4) return beach;
        return switch (ContinentTerrain.landBiome(blockX, blockZ, shapeSeed)) {
            case 1 -> forest;
            case 2 -> taiga;
            default -> plains;
        };
    }
}
