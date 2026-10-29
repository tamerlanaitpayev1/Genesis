package dev.genesis.fabric.physics;

import dev.genesis.core.physics.StructuralLoad;
import dev.genesis.core.physics.StructuralSupport.Cell;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** A complete fresh component is required before movement. A partial graph never proves failure. */
public final class PhysicsObservation {
    public record Report(boolean complete, StructuralLoad.Report load, Map<BlockPos, BlockState> blocks, String reason) {
        public Report { blocks = Map.copyOf(blocks); }
    }

    private PhysicsObservation() { }

    public static Report inspect(ServerWorld world, BlockPos center, int radius, BlockPos start, PerformanceRuntime runtime) {
        Map<BlockPos, BlockState> seen = new LinkedHashMap<>(), blocks = new LinkedHashMap<>();
        Map<Cell, StructuralLoad.Material> materials = new LinkedHashMap<>();
        Set<Cell> anchors = new LinkedHashSet<>();
        var pending = new ArrayDeque<BlockPos>();
        String[] problem = {""};
        if (!contains(center, radius, start)) return empty("Outside the watched zone");
        BlockState first = read(world, start, seen, runtime, problem);
        if (first == null || material(first) == null) return empty(problem[0]);
        if (!runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) return empty("Structural node budget exhausted");
        blocks.put(start.toImmutable(), first); materials.put(cell(start), material(first)); pending.add(start.toImmutable());
        boolean stop = false;
        while (!pending.isEmpty() && !stop) {
            BlockPos current = pending.removeFirst();
            for (Direction direction : Direction.values()) {
                BlockPos neighbor = current.offset(direction);
                BlockState actual = read(world, neighbor, seen, runtime, problem);
                if (actual == null) { stop = true; break; }
                StructuralLoad.Material material = material(actual);
                if (material == null) {
                    if (direction == Direction.DOWN && actual.getFluidState().isEmpty() && actual.isSolidBlock(world, neighbor)) {
                        anchors.add(cell(current));
                    }
                    continue;
                }
                if (!contains(center, radius, neighbor)) {
                    problem[0] = "A structural branch continues outside the watched zone"; stop = true; break;
                }
                if (blocks.containsKey(neighbor)) continue;
                if (blocks.size() == StructuralLoad.MAX_NODES) {
                    problem[0] = "Component exceeds " + StructuralLoad.MAX_NODES + " nodes"; stop = true; break;
                }
                if (!runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) {
                    problem[0] = "Component exceeds the remaining structural node budget"; stop = true; break;
                }
                blocks.put(neighbor, actual); materials.put(cell(neighbor), material); pending.addLast(neighbor);
            }
        }
        return new Report(problem[0].isEmpty(), StructuralLoad.assess(materials, anchors), blocks,
                problem[0].isEmpty() ? "Complete structural component" : problem[0]);
    }

    /** Deliberately excludes all inventories, energy generators, deposits, fluids and non-whitelisted blocks. */
    public static StructuralLoad.Material material(BlockState state) {
        if (state.hasBlockEntity() || !state.getFluidState().isEmpty()) return null;
        if (state.isIn(BlockTags.LOGS)) return StructuralLoad.Material.TIMBER;
        if (state.isIn(BlockTags.PLANKS)) return StructuralLoad.Material.PLANK;
        if (state.isOf(Blocks.STONE) || state.isOf(Blocks.COBBLESTONE)) return StructuralLoad.Material.STONE;
        if (state.isOf(Blocks.IRON_BLOCK) || state.isOf(Blocks.COPPER_BLOCK) || state.isOf(Blocks.GOLD_BLOCK)
                || state.isOf(Blocks.NETHERITE_BLOCK)) return StructuralLoad.Material.METAL;
        String id = Registries.BLOCK.getId(state.getBlock()).toString();
        if (id.equals("genesis:cable") || id.equals("genesis:conveyor")) return StructuralLoad.Material.METAL;
        return null;
    }

    public static boolean contains(BlockPos center, int radius, BlockPos position) {
        return Math.abs((long) center.getX() - position.getX()) <= radius
                && Math.abs((long) center.getY() - position.getY()) <= radius
                && Math.abs((long) center.getZ() - position.getZ()) <= radius;
    }

    public static Cell cell(BlockPos pos) { return new Cell(pos.getX(), pos.getY(), pos.getZ()); }
    public static BlockPos position(Cell cell) { return new BlockPos(cell.x(), cell.y(), cell.z()); }

    private static Report empty(String reason) {
        return new Report(reason.isEmpty(), StructuralLoad.assess(Map.of(), Set.of()), Map.of(), reason);
    }

    private static BlockState read(ServerWorld world, BlockPos position, Map<BlockPos, BlockState> seen,
                                   PerformanceRuntime runtime, String[] problem) {
        if (seen.containsKey(position)) return seen.get(position);
        if (!world.isInBuildLimit(position) || !world.isChunkLoaded(position)) {
            problem[0] = "Wait for all component blocks and neighboring cells to load"; return null;
        }
        if (!runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL)) {
            problem[0] = "Observation cell budget exhausted"; return null;
        }
        BlockState state = world.getBlockState(position);
        seen.put(position.toImmutable(), state); return state;
    }
}
