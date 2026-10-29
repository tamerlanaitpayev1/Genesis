package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.factory.environment.PollutionGrid;
import dev.genesis.core.factory.environment.PollutionGrid.State;
import dev.genesis.core.factory.environment.PollutionGrid.Tile;
import dev.genesis.core.runtime.TickBudget;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import java.util.*;

/** Loaded-chunk pollution, paid filters and observational radar. All durable changes share the factory WAL. */
public final class FactoryEnvironment {
    public static final int MAX_CHARS = 1_048_576;
    private FactoryEnvironment() { }
    public static State state(JsonObject global) { return global.has("environment") ? decode(global.getAsJsonObject("environment")) : State.empty(); }
    public static Tile tile(BlockPos pos) { return new Tile(Math.floorDiv(pos.getX(), 16), Math.floorDiv(pos.getZ(), 16)); }
    public static int concentration(FactorySession.Batch batch, BlockPos pos) {
        if (!batch.global.has("environment")) return 0;
        var tiles = batch.global.getAsJsonObject("environment").getAsJsonObject("tiles");
        var value = tiles.get(key(tile(pos))); return value == null ? 0 : value.getAsInt();
    }
    public static void emit(FactorySession.Batch batch, BlockPos pos, int amount) {
        if (amount < 0) throw new IllegalArgumentException("Negative factory emission");
        if (amount != 0) save(batch, PollutionGrid.emit(state(batch.global), tile(pos), amount));
    }
    /** One observed tile per factory cycle, even if production stopped. Never acquires a chunk ticket. */
    public static void tick(FactorySession.Batch batch) {
        if (!batch.global.has("environment")) return;
        State before = state(batch.global); if (before.tiles().isEmpty()) return;
        long cycle = FactoryProduction.now(batch) / 20;
        Tile selected = before.tiles().keySet().stream().skip(Math.floorMod(cycle, before.tiles().size())).findFirst().orElseThrow();
        BlockPos origin = new BlockPos(selected.x() * 16, batch.world().getBottomY(), selected.z() * 16);
        if (!batch.world().isChunkLoaded(origin) || !acquire(batch, 4)) return;
        int absorption = 0;
        for (int sample = 0; sample < 4; sample++) {
            int x = origin.getX() + 3 + (sample & 1) * 8, z = origin.getZ() + 3 + (sample >>> 1) * 8;
            int y = batch.world().getTopY(Heightmap.Type.WORLD_SURFACE, x, z) - 1;
            var surface = batch.world().getBlockState(new BlockPos(x, y, z));
            absorption += surface.isIn(BlockTags.LEAVES) ? 4 : surface.isOf(Blocks.GRASS_BLOCK) || surface.isOf(Blocks.MOSS_BLOCK) ? 2
                    : !surface.getFluidState().isEmpty() ? 1 : 0;
        }
        State after = PollutionGrid.absorb(before, selected, absorption);
        var loaded = new ArrayList<Tile>(4);
        for (int[] offset : new int[][]{{-1, 0}, {0, -1}, {0, 1}, {1, 0}}) {
            int x = selected.x() + offset[0], z = selected.z() + offset[1];
            if (Math.abs((long) x) > PollutionGrid.MAX_COORDINATE || Math.abs((long) z) > PollutionGrid.MAX_COORDINATE) continue;
            if (batch.world().isChunkLoaded(new BlockPos(x * 16, origin.getY(), z * 16))) loaded.add(new Tile(x, z));
        }
        after = PollutionGrid.diffuse(after, selected, loaded);
        if (!after.equals(before)) save(batch, after);
        if (FactoryProduction.now(batch) % 100 == 0 && after.at(selected) >= 80) FactoryDefense.attract(batch, selected);
    }
    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        if (!Set.of("air_filter", "radar", "statistics_monitor").contains(kind)) return false;
        FactoryNodeState node = batch.node(pos); if (node == null) return true;
        switch (kind) {
            case "air_filter" -> filter(batch, pos, node);
            case "radar" -> radar(batch, pos, node);
            case "statistics_monitor" -> statistics(batch, pos, node);
        }
        return true;
    }
    private static void filter(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (FactoryProduction.now(batch) < node.readyAt || concentration(batch, pos) == 0) return;
        var items = FactorySession.copy(node.items);
        if (!FactorySession.remove(items, FactoryProduction.INPUT, "minecraft:charcoal", 1) || !batch.spendEnergy(pos, 100)) return;
        FactoryStatistics.record(batch, "item", Map.of(), Map.of("minecraft:charcoal", 1));
        save(batch, PollutionGrid.absorb(state(batch.global), tile(pos), 200));
        node.items = items; node.readyAt = Math.addExact(FactoryProduction.now(batch), 20);
        node.completed = Math.addExact(node.completed, 1); batch.operation();
    }
    /** 16 cells per visit, 17x17 sampled columns spaced eight blocks apart (radius 64). Surface data only. */
    private static void radar(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (FactoryProduction.now(batch) < node.readyAt || batch.availableEnergy(pos) < 20) return;
        int cursor = batch.scanCursor(pos, node); var observed = new JsonObject(); int attempted = 0;
        for (; attempted < 16; attempted++) {
            if (!acquire(batch, 1)) break;
            int cell = (cursor + attempted) % 289;
            int x = pos.getX() + (cell % 17 - 8) * 8, z = pos.getZ() + (cell / 17 - 8) * 8;
            BlockPos column = new BlockPos(x, pos.getY(), z);
            if (!batch.world().isChunkLoaded(column)) continue;
            int y = batch.world().getTopY(Heightmap.Type.WORLD_SURFACE, x, z) - 1;
            var state = batch.world().getBlockState(new BlockPos(x, y, z));
            var sample = new JsonObject(); sample.addProperty("height", y); sample.addProperty("block", Registries.BLOCK.getId(state.getBlock()).toString());
            observed.add(Integer.toString(cell), sample);
        }
        batch.scanCursor(pos, node, (cursor + attempted) % 289);
        if (observed.isEmpty() || !batch.spendEnergy(pos, 20)) return;
        var data = new JsonObject(); data.addProperty("version", 1); data.addProperty("kind", "radar");
        data.addProperty("samples", observed.size()); data.addProperty("pollution", concentration(batch, pos)); data.add("observed", observed);
        node.data.add("statistics", data); node.readyAt = Math.addExact(FactoryProduction.now(batch), 20); batch.operation();
    }
    private static void statistics(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        var environment = state(batch.global);
        var data = new JsonObject(); data.addProperty("version", 1); data.addProperty("kind", "monitor");
        data.addProperty("operations", FactoryNodeState.integer(batch.global, "operations"));
        data.addProperty("machines", batch.knownNodes().size()); data.addProperty("technologies", batch.technologies().size());
        data.addProperty("emitted", environment.emitted()); data.addProperty("absorbed", environment.absorbed());
        data.addProperty("escaped", environment.escaped()); data.addProperty("airborne", environment.airborne());
        data.addProperty("local", environment.at(tile(pos)));
        if (!data.equals(node.data.get("statistics"))) node.data.add("statistics", data);
    }
    private static boolean acquire(FactorySession.Batch batch, int count) {
        return batch.runtime == null || batch.runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL, count);
    }
    private static void save(FactorySession.Batch batch, State state) {
        batch.global.addProperty("version", 2); batch.global.add("environment", encode(state));
        batch.environmentChanged();
    }
    public static JsonObject encode(State state) {
        var data = new JsonObject(); data.addProperty("version", 1); var tiles = new JsonObject();
        state.tiles().forEach((tile, amount) -> tiles.addProperty(key(tile), amount)); data.add("tiles", tiles);
        data.addProperty("emitted", state.emitted()); data.addProperty("absorbed", state.absorbed()); data.addProperty("escaped", state.escaped());
        return data;
    }
    public static void validate(JsonObject data) { decode(data); }
    public static State decode(JsonObject data) {
        if (data == null || !data.keySet().equals(Set.of("version", "tiles", "emitted", "absorbed", "escaped"))
                || number(data, "version", 1) != 1 || !data.get("tiles").isJsonObject() || data.toString().length() > MAX_CHARS)
            throw new IllegalArgumentException("Invalid factory environment");
        var values = data.getAsJsonObject("tiles"); if (values.size() > PollutionGrid.MAX_TILES) throw new IllegalArgumentException("Too many pollution tiles");
        var tiles = new TreeMap<Tile, Integer>();
        for (var entry : values.entrySet()) {
            String[] parts = entry.getKey().split(",", -1);
            if (parts.length != 2) throw new IllegalArgumentException("Invalid pollution tile key");
            Tile tile;
            try { tile = new Tile(Integer.parseInt(parts[0]), Integer.parseInt(parts[1])); }
            catch (NumberFormatException failure) { throw new IllegalArgumentException("Invalid pollution tile key", failure); }
            if (!key(tile).equals(entry.getKey())) throw new IllegalArgumentException("Non-canonical pollution tile key");
            int amount = (int) number(values, entry.getKey(), PollutionGrid.MAX_CONCENTRATION);
            if (amount == 0) throw new IllegalArgumentException("Empty pollution tile"); tiles.put(tile, amount);
        }
        return new State(tiles, number(data, "emitted", Long.MAX_VALUE), number(data, "absorbed", Long.MAX_VALUE), number(data, "escaped", Long.MAX_VALUE));
    }
    private static String key(Tile tile) { return tile.x() + "," + tile.z(); }
    private static long number(JsonObject data, String key, long maximum) {
        var value = data.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber() || !value.getAsString().matches("0|[1-9][0-9]*"))
            throw new IllegalArgumentException("Expected nonnegative integer: " + key);
        try { long result = Long.parseLong(value.getAsString()); if (result > maximum) throw new IllegalArgumentException("Environment integer exceeds limit"); return result; }
        catch (NumberFormatException failure) { throw new IllegalArgumentException("Environment integer exceeds range", failure); }
    }
    public static void validateStatistics(JsonObject data) {
        if (number(data, "version", 1) != 1 || !data.has("kind") || !data.get("kind").isJsonPrimitive()
                || !data.getAsJsonPrimitive("kind").isString()) throw new IllegalArgumentException("Invalid factory statistics");
        switch (data.get("kind").getAsString()) {
            case "monitor" -> {
                if (!data.keySet().equals(Set.of("version", "kind", "operations", "machines", "technologies", "emitted", "absorbed", "escaped", "airborne", "local")))
                    throw new IllegalArgumentException("Invalid production monitor fields");
                for (String field : List.of("operations", "emitted", "absorbed", "escaped", "airborne")) number(data, field, Long.MAX_VALUE);
                number(data, "machines", FactorySession.MAX_NODES); number(data, "technologies", 256); number(data, "local", PollutionGrid.MAX_CONCENTRATION);
            }
            case "radar" -> {
                if (!data.keySet().equals(Set.of("version", "kind", "samples", "pollution", "observed")) || !data.get("observed").isJsonObject())
                    throw new IllegalArgumentException("Invalid radar fields");
                var observed = data.getAsJsonObject("observed");
                if (number(data, "samples", 16) != observed.size()) throw new IllegalArgumentException("Invalid radar sample count");
                number(data, "pollution", PollutionGrid.MAX_CONCENTRATION);
                for (var entry : observed.entrySet()) {
                    int cell;
                    try { cell = Integer.parseInt(entry.getKey()); } catch (NumberFormatException failure) { throw new IllegalArgumentException("Invalid radar cell", failure); }
                    if (cell < 0 || cell >= 289 || !Integer.toString(cell).equals(entry.getKey()) || !entry.getValue().isJsonObject()) throw new IllegalArgumentException("Invalid radar cell");
                    var sample = entry.getValue().getAsJsonObject();
                    if (!sample.keySet().equals(Set.of("height", "block"))) throw new IllegalArgumentException("Invalid radar observation");
                    FactoryModuleData.integer(sample, "height", -2048, 2048);
                    if (!sample.get("block").isJsonPrimitive() || !sample.getAsJsonPrimitive("block").isString()
                            || !Registries.BLOCK.containsId(net.minecraft.util.Identifier.of(sample.get("block").getAsString())))
                        throw new IllegalArgumentException("Invalid radar block");
                }
            }
            default -> throw new IllegalArgumentException("Unknown statistics kind");
        }
    }
}
