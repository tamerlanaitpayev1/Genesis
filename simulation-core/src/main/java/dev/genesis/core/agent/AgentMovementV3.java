package dev.genesis.core.agent;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Pure conservative mask. Runtime still checks actual shape, fluid, support, route and exact arrival. */
public final class AgentMovementV3 {
    public static final Set<String> SAFE_VEGETATION = Set.of(
            "minecraft:short_grass", "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern", "minecraft:dead_bush",
            "minecraft:dandelion", "minecraft:poppy", "minecraft:blue_orchid", "minecraft:allium", "minecraft:azure_bluet",
            "minecraft:red_tulip", "minecraft:orange_tulip", "minecraft:white_tulip", "minecraft:pink_tulip",
            "minecraft:oxeye_daisy", "minecraft:cornflower", "minecraft:lily_of_the_valley", "minecraft:torchflower",
            "minecraft:sunflower", "minecraft:lilac", "minecraft:rose_bush", "minecraft:peony", "minecraft:pitcher_plant", "minecraft:pink_petals");
    public static final Set<String> FULL_SUPPORT = Set.of(
            "minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt", "minecraft:podzol", "minecraft:mycelium",
            "minecraft:stone", "minecraft:cobblestone", "minecraft:deepslate", "minecraft:granite", "minecraft:diorite", "minecraft:andesite",
            "minecraft:bedrock", "minecraft:sand", "minecraft:red_sand", "minecraft:gravel", "minecraft:oak_log", "minecraft:oak_planks",
            "minecraft:barrel", "minecraft:crafting_table");
    public static final String SEMANTICS = "observed-conservative-full-support-dry-air-safe-native-vegetation-nearest-xyz-max24-v1";
    private AgentMovementV3() { }

    public static boolean bodySafe(SeenBlock block) {
        if (block == null || "true".equals(block.properties().get("waterlogged"))) return false;
        return air(block.blockId()) || SAFE_VEGETATION.contains(block.blockId());
    }

    public static boolean canStand(Map<Position, SeenBlock> cells, Position target) {
        if (target.y() <= -2048 || target.y() >= 2047) return false;
        SeenBlock floor = cells.get(new Position(target.x(), target.y() - 1, target.z()));
        return floor != null && FULL_SUPPORT.contains(floor.blockId()) && !"true".equals(floor.properties().get("waterlogged"))
                && bodySafe(cells.get(target)) && bodySafe(cells.get(new Position(target.x(), target.y() + 1, target.z())));
    }

    public static List<Position> destinations(Observation view) {
        var cells = new java.util.HashMap<Position, SeenBlock>();
        for (var block : view.blocks()) {
            if (cells.putIfAbsent(block.position(), block) != null) throw new IllegalArgumentException("Duplicate observed V3 cell");
        }
        var result = new java.util.ArrayList<Position>();
        for (var block : view.blocks()) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("V3 movement cancelled");
            if (!block.position().equals(view.position()) && canStand(cells, block.position())) result.add(block.position());
        }
        result.sort(Comparator.<Position>comparingDouble(p -> squaredDistance(view.position(), p))
                .thenComparingInt(Position::x).thenComparingInt(Position::y).thenComparingInt(Position::z));
        return List.copyOf(result.subList(0, Math.min(24, result.size())));
    }

    public static String definition() {
        return SEMANTICS + "\nvegetation=" + String.join(",", SAFE_VEGETATION.stream().sorted().toList())
                + "\nsupport=" + String.join(",", FULL_SUPPORT.stream().sorted().toList()) + "\n";
    }

    private static boolean air(String id) { return id.equals("minecraft:air") || id.equals("minecraft:cave_air") || id.equals("minecraft:void_air"); }
    private static double squaredDistance(Position a, Position b) {
        double x = (double) a.x() - b.x(), y = (double) a.y() - b.y(), z = (double) a.z() - b.z(); return x * x + y * y + z * z;
    }
}
