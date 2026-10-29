package dev.genesis.fabric.live;

import dev.genesis.core.physics.StructuralSupport;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Read-only adapter for the bounded Genesis support rule. Only matching, physically present
 * planned wood blocks form the graph. Missing plans and foreign replacement blocks never
 * support their neighbors. A solid block directly below, outside the complete plan, is a
 * ground anchor; the geology or stability of that external terrain is not simulated.
 * Unloaded cells are reported as unknown and never force chunk loading or destruction.
 */
public final class LiveStructuralSupport {
    private static final Comparator<BlockPos> ORDER = Comparator.comparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);

    /** Missing includes both air and foreign blocks occupying an expected building position. */
    public record Report(Set<BlockPos> supported, Set<BlockPos> unsupported,
                         Set<BlockPos> missing, Set<BlockPos> unloaded) {
        public Report {
            supported = immutable(supported);
            unsupported = immutable(unsupported);
            missing = immutable(missing);
            unloaded = immutable(unloaded);
        }

        public boolean stable() { return unsupported.isEmpty() && missing.isEmpty() && unloaded.isEmpty(); }
    }

    private LiveStructuralSupport() { }

    public static Report assess(ServerWorld world, Map<BlockPos, String> plannedBlockIds) {
        return assess(world, planSnapshot(plannedBlockIds), null, null);
    }

    /**
     * Tests one proposed placement into air using the existing real structure plus that cell.
     * Future planned cells provide no support. A missing/unloaded candidate, foreign occupied
     * target, unknown material, or any unloaded part of the bounded plan fails closed.
     * This method never edits a block or charges a material.
     */
    public static boolean canPlace(ServerWorld world, Map<BlockPos, String> plannedBlockIds,
                                   BlockPos target, BlockState after) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(after, "after");
        Map<BlockPos, String> plan = planSnapshot(plannedBlockIds);
        if (!Registries.BLOCK.getId(after.getBlock()).toString().equals(plan.get(target))
                || !world.isInBuildLimit(target) || !world.isChunkLoaded(target)
                || !world.getBlockState(target).isAir()) return false;
        Report result = assess(world, plan, target, after);
        return result.unloaded().isEmpty() && result.supported().contains(target);
    }

    private static Report assess(ServerWorld world, Map<BlockPos, String> plan,
                                 BlockPos candidate, BlockState after) {
        Objects.requireNonNull(world, "world");
        Set<BlockPos> missing = new HashSet<>();
        Set<BlockPos> unloaded = new HashSet<>();
        Set<BlockPos> unsupported = new HashSet<>();
        Map<StructuralSupport.Cell, StructuralSupport.Material> present = new HashMap<>();
        Set<StructuralSupport.Cell> anchors = new HashSet<>();
        for (var entry : plan.entrySet()) {
            BlockPos position = entry.getKey();
            if (!world.isInBuildLimit(position)) { missing.add(position); continue; }
            if (!world.isChunkLoaded(position)) { unloaded.add(position); continue; }
            BlockState actual = position.equals(candidate) ? after : world.getBlockState(position);
            if (!Registries.BLOCK.getId(actual.getBlock()).toString().equals(entry.getValue())) {
                missing.add(position);
                continue;
            }
            StructuralSupport.Material material = material(actual);
            if (material == null) { unsupported.add(position); continue; }
            StructuralSupport.Cell cell = cell(position);
            present.put(cell, material);
            BlockPos below = position.down();
            if (!plan.containsKey(below) && world.isInBuildLimit(below) && world.isChunkLoaded(below)
                    && world.getBlockState(below).isSolidBlock(world, below)) anchors.add(cell);
        }
        var assessed = StructuralSupport.assess(present, anchors);
        Set<BlockPos> supported = new HashSet<>();
        assessed.supported().forEach(cell -> supported.add(position(cell)));
        assessed.unsupported().forEach(cell -> unsupported.add(position(cell)));
        return new Report(supported, unsupported, missing, unloaded);
    }

    private static StructuralSupport.Material material(BlockState state) {
        if (state.isIn(BlockTags.LOGS)) return StructuralSupport.Material.TIMBER;
        if (state.isIn(BlockTags.PLANKS)) return StructuralSupport.Material.PLANK;
        if (state.isOf(Blocks.CRAFTING_TABLE) || state.isOf(Blocks.BARREL)) return StructuralSupport.Material.FIXTURE;
        return null;
    }

    private static Map<BlockPos, String> planSnapshot(Map<BlockPos, String> plan) {
        Objects.requireNonNull(plan, "plannedBlockIds");
        if (plan.size() > StructuralSupport.MAX_CELLS) throw new IllegalArgumentException("Structural plan exceeds " + StructuralSupport.MAX_CELLS + " cells");
        Map<BlockPos, String> result = new LinkedHashMap<>();
        plan.forEach((position, block) -> {
            Objects.requireNonNull(position, "planned position");
            if (block == null || !block.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")) {
                throw new IllegalArgumentException("Invalid planned structural block identifier");
            }
            result.put(position.toImmutable(), block);
        });
        return result;
    }

    private static StructuralSupport.Cell cell(BlockPos position) {
        return new StructuralSupport.Cell(position.getX(), position.getY(), position.getZ());
    }

    private static BlockPos position(StructuralSupport.Cell cell) { return new BlockPos(cell.x(), cell.y(), cell.z()); }

    private static Set<BlockPos> immutable(Set<BlockPos> positions) {
        Set<BlockPos> result = new TreeSet<>(ORDER);
        positions.forEach(position -> result.add(position.toImmutable()));
        return Collections.unmodifiableSet(result);
    }
}
