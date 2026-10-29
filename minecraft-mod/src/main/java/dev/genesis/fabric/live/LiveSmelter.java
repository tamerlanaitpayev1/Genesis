package dev.genesis.fabric.live;

import net.minecraft.block.AbstractFurnaceBlock;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.FurnaceBlockEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.Objects;

/** Read-only availability of an empty vanilla furnace used as a Genesis batch-work station. */
public final class LiveSmelter {
    private LiveSmelter() { }

    public record Report(boolean usable, String reason) { }

    /**
     * Reads only the loaded station and its foundation. The worker retains all batch ingredients;
     * this adapter never puts items into the native furnace, changes its timers or emits drops.
     * Repeat this check on each work tick and immediately before the journaled conversion.
     */
    public static Report inspect(ServerWorld world, BlockPos position) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(position, "position");
        BlockPos foundation = position.down();
        if (!loaded(world, position) || !loaded(world, foundation)) {
            return new Report(false, "Load the furnace and its foundation");
        }
        if (!world.getBlockState(foundation).isSolidBlock(world, foundation)) {
            return new Report(false, "The furnace needs solid ground");
        }
        var state = world.getBlockState(position);
        if (!state.isOf(Blocks.FURNACE) || !(world.getBlockEntity(position) instanceof FurnaceBlockEntity furnace)) {
            return new Report(false, "A placed vanilla furnace is required");
        }
        if (furnace.size() != 3) return new Report(false, "Unexpected furnace inventory");
        for (int slot = 0; slot < 3; slot++) {
            if (!furnace.getStack(slot).isEmpty()) return new Report(false, "The furnace is occupied; leave all three native slots empty");
        }
        if (state.get(AbstractFurnaceBlock.LIT)) return new Report(false, "The native furnace is still lit");
        // In pinned 1.21.1 isBurning() is private and tests burnTime > 0. Its stable saved key is
        // available through the public read-only NBT snapshot, avoiding reflection or an accessor.
        // Check the timer separately: a stale unlit block state must not hide active native fuel.
        var nativeState = furnace.createNbt(world.getRegistryManager());
        if (nativeState.getShort("BurnTime") != 0 || nativeState.getShort("CookTime") != 0) {
            return new Report(false, "Wait for native furnace fuel and cooking progress to finish");
        }
        return new Report(true, "Empty furnace ready for a Genesis batch");
    }

    private static boolean loaded(ServerWorld world, BlockPos position) {
        return world.isInBuildLimit(position) && world.isChunkLoaded(position);
    }
}
