package dev.genesis.fabric.live;

import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.server.world.ServerWorld;

/** Shared validation for GUI target actions: loaded, visible, close, and not frozen by a journal. */
public final class ColonyPanelAccess {
    private ColonyPanelAccess() { }
    public static boolean canTarget(ServerPlayerEntity player, BlockPos target) {
        var world = player.getServerWorld();
        if (player.isSpectator() || !world.isInBuildLimit(target) || !world.isChunkLoaded(target)
                || player.squaredDistanceTo(target.toCenterPos()) > 64
                || WorldMutationProtection.isProtected(world, target)
                || LiveInventoryProtection.isProtected(world, target)) return false;
        // Vanilla raycasting reads every traversed chunk. Check its complete eight-block segment,
        // not just the clicked endpoint, before issuing any world collision query.
        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(player.getRotationVec(1.0F).multiply(8));
        if (!rayChunksLoaded(world, eye, end)) return false;
        HitResult hit = player.raycast(8, 1.0F, false);
        return hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK && block.getBlockPos().equals(target);
    }

    static boolean rayChunksLoaded(ServerWorld world, Vec3d start, Vec3d end) {
        if (!Double.isFinite(start.x) || !Double.isFinite(start.y) || !Double.isFinite(start.z)
                || !Double.isFinite(end.x) || !Double.isFinite(end.y) || !Double.isFinite(end.z)) return false;
        // Match the small endpoint extension of vanilla's voxel traversal at exact chunk boundaries.
        Vec3d extendedStart = start.lerp(end, -1.0E-7);
        end = end.lerp(start, -1.0E-7); start = extendedStart;
        int minX = (int) Math.floor(Math.min(start.x, end.x)) >> 4;
        int maxX = (int) Math.floor(Math.max(start.x, end.x)) >> 4;
        int minZ = (int) Math.floor(Math.min(start.z, end.z)) >> 4;
        int maxZ = (int) Math.floor(Math.max(start.z, end.z)) >> 4;
        if ((long) maxX - minX > 1 || (long) maxZ - minZ > 1) return false;
        for (int x = minX; x <= maxX; x++) for (int z = minZ; z <= maxZ; z++)
            if (!world.isChunkLoaded(x, z)) return false;
        return true;
    }
}
