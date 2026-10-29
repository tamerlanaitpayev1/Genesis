package dev.genesis.fabric.live;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.Set;

/** Exact selected-cell movement only. No map search, goals, block mutation, loot or chunk loading. */
public final class LiveAgentMovement {
    // Feet stand 0.5 below the target cell centre on a full supporting block. This radius
    // leaves <=sqrt(.6^2-.5^2)=.332 horizontal error, entirely inside the requested cell.
    public static final double ARRIVAL_REACH = 0.6;
    // A data-pack tag edit must not turn fire or an unknown damaging mod plant into safe space.
    private static final Set<Block> SAFE_FLOWERS = Set.of(
            Blocks.DANDELION, Blocks.POPPY, Blocks.BLUE_ORCHID, Blocks.ALLIUM, Blocks.AZURE_BLUET,
            Blocks.RED_TULIP, Blocks.ORANGE_TULIP, Blocks.WHITE_TULIP, Blocks.PINK_TULIP,
            Blocks.OXEYE_DAISY, Blocks.CORNFLOWER, Blocks.LILY_OF_THE_VALLEY, Blocks.TORCHFLOWER,
            Blocks.SUNFLOWER, Blocks.LILAC, Blocks.ROSE_BUSH, Blocks.PEONY, Blocks.PITCHER_PLANT,
            Blocks.PINK_PETALS);

    private LiveAgentMovement() { }

    /** Known harmless native vegetation is traversable without harvesting or replacing it. */
    public static boolean walkableCell(ServerWorld world, BlockPos feet) {
        if (world == null || feet == null) return false;
        BlockPos floor = feet.down(), head = feet.up();
        // Check every required cell before querying any state; never request an absent chunk.
        for (BlockPos cell : new BlockPos[]{floor, feet, head})
            if (!world.isInBuildLimit(cell) || !world.getWorldBorder().contains(cell) || !world.isChunkLoaded(cell)) return false;
        BlockState support = world.getBlockState(floor), body = world.getBlockState(feet), above = world.getBlockState(head);
        // Exact integer-cell outcomes require a full top at feet.y. Partial-height supports
        // (farmland/path/slabs/snow) need a separate declared standing-position contract.
        if (!support.isSolidBlock(world, floor) || !support.isSideSolidFullSquare(world, floor, Direction.UP)
                || support.isOf(Blocks.MAGMA_BLOCK)
                || !support.getFluidState().isEmpty()) return false;
        return harmlessBody(body) && harmlessBody(above)
                && body.getFluidState().isEmpty() && above.getFluidState().isEmpty()
                && body.getCollisionShape(world, feet).isEmpty() && above.getCollisionShape(world, head).isEmpty();
    }

    /** A nearby neighbouring block is not an arrived location and must not enter completed memory. */
    public static boolean reached(LiveResident body, BlockPos target) {
        return body != null && target != null && body.getWorld() instanceof ServerWorld world
                && body.isAlive() && !body.isRemoved()
                && body.getBlockPos().equals(target)
                && walkableCell(world, target)
                && body.near(target, ARRIVAL_REACH);
    }

    private static boolean harmlessBody(BlockState state) {
        return state.isAir() || state.isOf(Blocks.SHORT_GRASS) || state.isOf(Blocks.TALL_GRASS)
                || state.isOf(Blocks.FERN) || state.isOf(Blocks.LARGE_FERN) || state.isOf(Blocks.DEAD_BUSH)
                || SAFE_FLOWERS.contains(state.getBlock());
    }
}
