package dev.genesis.fabric.industry;

import net.minecraft.block.BlockState;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Fresh, finite observation. An unknown branch cannot provide usable energy. */
public final class IndustryNetwork {
    public static final int MAX_NODES = 128;
    public static final int MAX_BELT_LENGTH = 32;
    private IndustryNetwork() { }
    public record Power(List<BlockPos> generators, int nodes, boolean complete) { }
    public static Power power(ServerWorld world, BlockPos origin) {
        Set<BlockPos> seen = new LinkedHashSet<>();
        var queue = new ArrayDeque<BlockPos>();
        var generators = new java.util.ArrayList<BlockPos>();
        queue.add(origin.toImmutable());
        boolean complete = true;
        while (!queue.isEmpty()) {
            BlockPos pos = queue.removeFirst();
            if (seen.contains(pos)) continue;
            if (!world.isChunkLoaded(pos)) { complete = false; continue; }
            BlockState state = world.getBlockState(pos);
            if (!conducts(state)) continue;
            if (seen.size() == MAX_NODES) { complete = false; break; }
            seen.add(pos);
            if (state.isOf(IndustryContent.COAL_GENERATOR)) generators.add(pos);
            for (Direction direction : Direction.values()) {
                BlockPos next = pos.offset(direction);
                if (!world.isOutOfHeightLimit(next) && !seen.contains(next)) queue.addLast(next);
            }
        }
        return new Power(List.copyOf(generators), seen.size(), complete);
    }
    private static boolean conducts(BlockState state) {
        return state.isOf(IndustryContent.CABLE) || state.isOf(IndustryContent.COAL_GENERATOR)
                || state.isOf(IndustryContent.ELECTRIC_FURNACE) || state.isOf(IndustryContent.REFINERY)
                || state.isOf(IndustryContent.OIL_PUMP);
    }
    /** Belts have no hidden cargo: a bounded directed route joins two real barrels. */
    public static BlockPos beltOutput(ServerWorld world, BlockPos start) {
        Set<BlockPos> seen = new LinkedHashSet<>();
        BlockPos cursor = start;
        for (int count = 0; count < MAX_BELT_LENGTH; count++) {
            if (!world.isChunkLoaded(cursor) || !seen.add(cursor)) return null;
            BlockState state = world.getBlockState(cursor);
            if (!state.isOf(IndustryContent.CONVEYOR)) return cursor;
            if (world.isReceivingRedstonePower(cursor)) return null;
            cursor = cursor.offset(state.get(IndustryDirectionalBlock.FACING));
        }
        if (!world.isChunkLoaded(cursor) || world.getBlockState(cursor).isOf(IndustryContent.CONVEYOR)) return null;
        return cursor;
    }
}
