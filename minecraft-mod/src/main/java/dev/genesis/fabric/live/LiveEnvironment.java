package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/** Loaded-world observations. Does not generate chunks, simulate weather or grant resources. */
public final class LiveEnvironment {
    private LiveEnvironment() { }

    public static JsonObject snapshot(ServerWorld world, BlockPos anchor, LiveResourceIndex resources) {
        var result = new JsonObject();
        boolean loaded = world.isChunkLoaded(anchor);
        result.addProperty("loaded", loaded);
        result.addProperty("radius", 24);
        result.addProperty("height", LiveEcology.VERTICAL_RANGE);
        result.addProperty("complete", resources.firstPassComplete());
        result.addProperty("pendingCells", resources.pendingCells());
        if (loaded) {
            var biome = world.getBiome(anchor);
            result.addProperty("biome", biome.getKey().map(key -> key.getValue().toString()).orElse("unknown"));
            result.addProperty("temperature", biome.value().getTemperature());
            result.addProperty("precipitation", biome.value().getPrecipitation(anchor).name());
            result.addProperty("raining", world.isRaining());
            result.addProperty("thundering", world.isThundering());
            result.addProperty("day", world.isDay());
        }
        var counts = resources.observedCounts(anchor);
        result.addProperty("waterBlocks", counts.get(LiveResourceIndex.Kind.WATER));
        result.addProperty("foodPlants", counts.get(LiveResourceIndex.Kind.BERRIES) + counts.get(LiveResourceIndex.Kind.WHEAT));
        result.addProperty("logs", counts.get(LiveResourceIndex.Kind.OAK_LOG));
        return result;
    }

    /** Simplified exposure signal, not temperature in Celsius or a medical model. Unloaded means unknown. */
    public static double stress(ServerWorld world, BlockPos feet) {
        if (!world.isChunkLoaded(feet)) return 0;
        float temperature = world.getBiome(feet).value().getTemperature();
        double climate = temperature < 0.2f ? 0.2 : temperature > 1.5f ? 0.15 : 0;
        boolean exposed = world.isSkyVisible(feet.up());
        double rain = exposed && world.hasRain(feet.up()) ? 0.15 : 0;
        return Math.min(1, climate * (exposed ? 1 : 0.25) + rain);
    }
}
