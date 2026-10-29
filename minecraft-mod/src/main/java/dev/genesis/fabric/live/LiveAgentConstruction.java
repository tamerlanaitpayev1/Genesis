package dev.genesis.fabric.live;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only checks for one agent-selected block, with no blueprint or resource mutation. */
public final class LiveAgentConstruction {
    public static final int MAX_KNOWN_NODES = 512;
    private static final Direction[] FACES = Direction.values();

    private LiveAgentConstruction() { }

    public static boolean allowed(String blockId) {
        return "minecraft:oak_log".equals(blockId) || "minecraft:oak_planks".equals(blockId)
                || "minecraft:crafting_table".equals(blockId);
    }

    /** Occupancy, ownership and the material debit remain the executor's responsibility. */
    public static boolean canPlace(ServerWorld world, Map<BlockPos, String> knownStructures,
                                   BlockPos target, String blockId) {
        if (!allowed(blockId) || !available(world, knownStructures, target)
                || !world.getBlockState(target).isAir()) return false;
        var component = component(world, knownStructures, target, blockId);
        if (component == null) return false;
        BlockState after = switch (blockId) {
            case "minecraft:oak_log" -> Blocks.OAK_LOG.getDefaultState();
            case "minecraft:oak_planks" -> Blocks.OAK_PLANKS.getDefaultState();
            case "minecraft:crafting_table" -> Blocks.CRAFTING_TABLE.getDefaultState();
            default -> throw new IllegalStateException("Unreachable unsupported construction material");
        };
        return LiveStructuralSupport.canPlace(world, component, target, after);
    }

    /** A remembered roof only shelters a resident while its real component remains supported. */
    public static boolean supportsExisting(ServerWorld world, Map<BlockPos, String> knownStructures,
                                           BlockPos target) {
        if (!available(world, knownStructures, target)) return false;
        String expected = knownStructures.get(target);
        if (!validId(expected) || !matches(world, target, expected)) return false;
        var component = component(world, knownStructures, target, expected);
        if (component == null) return false;
        var support = LiveStructuralSupport.assess(world, component);
        return support.unloaded().isEmpty() && support.supported().contains(target);
    }

    private static boolean available(ServerWorld world, Map<BlockPos, String> knownStructures, BlockPos target) {
        return world != null && knownStructures != null && target != null
                && world.isInBuildLimit(target) && world.getWorldBorder().contains(target) && world.isChunkLoaded(target);
    }

    /**
     * Traverse only matching face-connected cells. Keep missing/foreign boundary records in
     * the support map, but never traverse through them: otherwise a replaced planned post
     * could be mistaken for external solid ground. Remote disconnected records are not read.
     */
    private static Map<BlockPos, String> component(ServerWorld world, Map<BlockPos, String> knownStructures,
                                                  BlockPos target, String proposedId) {
        var result = new LinkedHashMap<BlockPos, String>();
        var visited = new HashSet<BlockPos>();
        var pending = new ArrayDeque<BlockPos>();
        BlockPos start = target.toImmutable();
        result.put(start, proposedId); visited.add(start); pending.add(start);
        while (!pending.isEmpty()) {
            BlockPos current = pending.removeFirst();
            for (Direction face : FACES) {
                BlockPos next = current.offset(face);
                if (!knownStructures.containsKey(next) || visited.contains(next)) continue;
                // This bounds both world reads and graph size, including missing boundary records.
                if (visited.size() >= MAX_KNOWN_NODES) return null;
                visited.add(next);
                if (!world.isInBuildLimit(next) || !world.isChunkLoaded(next)) return null;
                String expected = knownStructures.get(next);
                if (!validId(expected)) return null;
                result.put(next, expected);
                if (matches(world, next, expected)) pending.addLast(next);
            }
        }
        return result;
    }

    private static boolean matches(ServerWorld world, BlockPos position, String expected) {
        return Registries.BLOCK.getId(world.getBlockState(position).getBlock()).toString().equals(expected);
    }

    private static boolean validId(String value) {
        return value != null && value.length() <= 128 && value.indexOf(':') > 0 && Identifier.tryParse(value) != null;
    }
}
