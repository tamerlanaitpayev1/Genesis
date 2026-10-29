package dev.genesis.fabric.live;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.LeavesBlock;
import net.minecraft.block.PillarBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Loaded-world observations and transaction plans. These helpers never edit blocks or spawn drops. */
public final class LiveEcology {
    public static final int VERTICAL_RANGE = 12;
    private LiveEcology() { }

    /** Never let a native raycast force-load an unknown intermediate chunk. */
    public static boolean loadedSightline(ServerWorld world, Vec3d from, Vec3d to) {
        return LiveSightline.loaded(from.x, from.z, to.x, to.z,
                (x, z) -> world.isChunkLoaded(new BlockPos(x << 4, 0, z << 4)));
    }

    /** Optional personal experience ordering. Unknown sources remain available to the existing planner. */
    public interface ResourceRoute extends Predicate<BlockPos> {
        int priority(BlockPos position);
    }

    static Comparator<BlockPos> resourceOrder(BlockPos origin, Predicate<BlockPos> reachable) {
        Comparator<BlockPos> distance = Comparator.<BlockPos>comparingDouble(origin::getSquaredDistance)
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ);
        return reachable instanceof ResourceRoute route
                ? Comparator.<BlockPos>comparingInt(route::priority).thenComparing(distance) : distance;
    }

    /** Native water includes flowing water, waterlogged blocks and aquatic plants. */
    public static boolean hasWater(BlockState state) {
        return state.getFluidState().isIn(FluidTags.WATER);
    }

    /** Observing a water source never loads a chunk or implies a reachable drinking approach. */
    public static boolean hasWater(ServerWorld world, BlockPos position) {
        return world.isChunkLoaded(position) && hasWater(world.getBlockState(position));
    }

    public record Change(BlockPos position, BlockState before, BlockState after) {
        public Change { position = position.toImmutable(); }
    }

    /** The caller must persist this exact yield before applying changes; do not reroll leaf loot on replay. */
    public record Harvest(BlockPos target, List<Change> changes, List<ItemStack> yields) {
        public Harvest {
            target = target.toImmutable();
            changes = List.copyOf(changes);
            yields = yields.stream().map(ItemStack::copy).toList();
        }
    }

    public static Optional<BlockPos> findOakLog(ServerWorld world, BlockPos origin, int radius,
                                               Set<BlockPos> excluded) {
        return findOakLog(world, origin, radius, excluded, pos -> true);
    }

    public static Optional<BlockPos> findOakLog(ServerWorld world, BlockPos origin, int radius,
                                               Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        return find(world, origin, radius, excluded, LiveResourceIndex.Kind.OAK_LOG, pos -> naturalOakRoot(world, pos), reachable);
    }

    /** Finds one leaf to clear a blocked natural trunk's approach; the caller uses the normal leaf WAL. */
    public static Optional<BlockPos> findOakObstruction(ServerWorld world, BlockPos origin, int radius,
                                                       Set<BlockPos> excluded) {
        return findOakObstruction(world, origin, radius, excluded, pos -> true);
    }

    public static Optional<BlockPos> findOakObstruction(ServerWorld world, BlockPos origin, int radius,
                                                       Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        int bound = Math.max(1, Math.min(24, radius));
        Set<BlockPos> probed = new LinkedHashSet<>();
        Predicate<BlockPos> probe = leaf -> probed.size() < 16 && probed.add(leaf) && reachable.test(leaf);
        var candidates = new ArrayList<BlockPos>();
        for (BlockPos mutable : LiveResourceIndex.candidates(world, origin, bound, LiveResourceIndex.Kind.OAK_LOG)) {
            BlockPos root = mutable.toImmutable();
            if (root.getSquaredDistance(origin) > (long) bound * bound || excluded.contains(root)
                    || !world.isChunkLoaded(root) || !world.isChunkLoaded(root.down())
                    || !world.getBlockState(root).isOf(Blocks.OAK_LOG)
                    || !world.getBlockState(root.down()).isIn(BlockTags.DIRT)) continue;
            candidates.add(root);
        }
        List<BlockPos> roots = candidates.stream().sorted(Comparator.comparingDouble(origin::getSquaredDistance))
                .limit(32).filter(root -> naturalOakRoot(world, root) && standingPositions(world, root).isEmpty())
                .toList();
        // Removing a leaf at the worker's feet or head can immediately open a standing position.
        for (BlockPos root : roots) {
            for (Direction direction : Direction.Type.HORIZONTAL) {
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos leaf = root.offset(direction).up(dy);
                    if (naturalOakLeaf(world, leaf) && !excluded.contains(leaf)
                            && !standingPositions(world, leaf).isEmpty() && probe.test(leaf)) return Optional.of(leaf);
                }
            }
        }
        // A dense canopy may enclose every direct blocker. Peel its reachable edge, staying connected
        // to an actual approach blocker rather than searching unrelated canopies elsewhere in the area.
        for (BlockPos root : roots) {
            var pending = new ArrayDeque<BlockPos>();
            Set<BlockPos> visited = new LinkedHashSet<>();
            for (Direction direction : Direction.Type.HORIZONTAL) {
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos leaf = root.offset(direction).up(dy);
                    if (naturalOakLeaf(world, leaf) && visited.add(leaf)) pending.add(leaf);
                }
            }
            while (!pending.isEmpty()) {
                BlockPos leaf = pending.removeFirst();
                if (!excluded.contains(leaf) && !standingPositions(world, leaf).isEmpty() && probe.test(leaf)) return Optional.of(leaf);
                for (Direction direction : Direction.values()) {
                    BlockPos neighbor = leaf.offset(direction);
                    if (Math.abs(neighbor.getX() - root.getX()) > 3 || Math.abs(neighbor.getZ() - root.getZ()) > 3
                            || neighbor.getY() < root.getY() || neighbor.getY() > root.getY() + 3
                            || visited.contains(neighbor) || !naturalOakLeaf(world, neighbor)) continue;
                    visited.add(neighbor);
                    pending.addLast(neighbor);
                }
            }
        }
        return Optional.empty();
    }

    private static boolean naturalOakLeaf(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos)) return false;
        BlockState state = world.getBlockState(pos);
        return state.isOf(Blocks.OAK_LEAVES) && !state.get(LeavesBlock.PERSISTENT);
    }

    public static Optional<BlockPos> findBerries(ServerWorld world, BlockPos origin, int radius,
                                               Set<BlockPos> excluded) {
        return findBerries(world, origin, radius, excluded, pos -> true);
    }

    public static Optional<BlockPos> findBerries(ServerWorld world, BlockPos origin, int radius,
                                               Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        return find(world, origin, radius, excluded, LiveResourceIndex.Kind.BERRIES, pos -> ripeBerries(world.getBlockState(pos)), reachable);
    }

    public static Optional<BlockPos> findOakLeaves(ServerWorld world, BlockPos origin, int radius,
                                                 Set<BlockPos> excluded) {
        return findOakLeaves(world, origin, radius, excluded, pos -> true);
    }

    public static Optional<BlockPos> findOakLeaves(ServerWorld world, BlockPos origin, int radius,
                                                 Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        return find(world, origin, radius, excluded, LiveResourceIndex.Kind.OAK_LEAVES, pos -> {
            BlockState state = world.getBlockState(pos);
            return state.isOf(Blocks.OAK_LEAVES) && !state.get(LeavesBlock.PERSISTENT);
        }, reachable);
    }

    private static Optional<BlockPos> find(ServerWorld world, BlockPos origin, int radius,
                                          Set<BlockPos> excluded, LiveResourceIndex.Kind kind, Predicate<BlockPos> matches, Predicate<BlockPos> reachable) {
        int bound = Math.max(1, Math.min(24, radius));
        var candidates = new ArrayList<BlockPos>();
        for (BlockPos mutable : LiveResourceIndex.candidates(world, origin, bound, kind)) {
            BlockPos pos = mutable.toImmutable();
            if (pos.getSquaredDistance(origin) > (long) bound * bound || excluded.contains(pos)
                    || !world.isChunkLoaded(pos) || !matches.test(pos)) continue;
            if (!standingPositions(world, pos).isEmpty()) candidates.add(pos);
        }
        return candidates.stream().sorted(resourceOrder(origin, reachable))
                .limit(16).filter(reachable).findFirst();
    }

    public static boolean ripeBerries(BlockState state) {
        return state.isOf(Blocks.SWEET_BERRY_BUSH) && state.get(SweetBerryBushBlock.AGE) == 3;
    }

    /** Restricts harvesting to rooted oak trees with natural leaves, avoiding arbitrary wooden buildings. */
    public static boolean naturalOakRoot(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos) || !world.isChunkLoaded(pos.down())
                || !world.getBlockState(pos).isOf(Blocks.OAK_LOG)
                || world.getBlockState(pos).get(PillarBlock.AXIS) != Direction.Axis.Y
                || !world.getBlockState(pos.down()).isIn(BlockTags.DIRT)) return false;
        // Native saplings can grow tall/fancy oaks, whose canopy starts above a small oak's crown.
        for (BlockPos leaf : BlockPos.iterate(pos.add(-3, 2, -3), pos.add(3, 24, 3))) {
            if (!world.isChunkLoaded(leaf)) continue;
            BlockState state = world.getBlockState(leaf);
            if (state.isOf(Blocks.OAK_LEAVES) && !state.get(LeavesBlock.PERSISTENT)) return true;
        }
        return false;
    }

    public static Optional<Harvest> planOakLog(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos)) return Optional.empty();
        BlockState before = world.getBlockState(pos);
        if (!before.isOf(Blocks.OAK_LOG)) return Optional.empty();
        return Optional.of(new Harvest(pos, List.of(new Change(pos, before, Blocks.AIR.getDefaultState())),
                List.of(new ItemStack(Items.OAK_LOG))));
    }

    /** Fells one straight natural trunk from its reachable root, leaving its canopy to decay normally. */
    public static Optional<Harvest> planOakTree(ServerWorld world, BlockPos root) {
        if (!naturalOakRoot(world, root)) return Optional.empty();
        List<Change> changes = new ArrayList<>();
        for (int height = 0; height < 32; height++) {
            BlockPos pos = root.up(height);
            if (!world.isChunkLoaded(pos)) return Optional.empty();
            BlockState before = world.getBlockState(pos);
            if (!before.isOf(Blocks.OAK_LOG)) break;
            changes.add(new Change(pos, before, Blocks.AIR.getDefaultState()));
        }
        if (changes.isEmpty() || world.getBlockState(root.up(changes.size())).isOf(Blocks.OAK_LOG)) {
            return Optional.empty();
        }
        return Optional.of(new Harvest(root, changes, List.of(new ItemStack(Items.OAK_LOG, changes.size()))));
    }

    public static Optional<Harvest> planBerries(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos)) return Optional.empty();
        BlockState before = world.getBlockState(pos);
        if (!ripeBerries(before)) return Optional.empty();
        return Optional.of(new Harvest(pos,
                List.of(new Change(pos, before, before.with(SweetBerryBushBlock.AGE, 1))),
                List.of(new ItemStack(Items.SWEET_BERRIES, 2))));
    }

    /** Samples the real vanilla leaf loot table, including the chance of no sapling. */
    public static Optional<Harvest> planOakLeaves(ServerWorld world, BlockPos pos, Entity worker) {
        if (!world.isChunkLoaded(pos)) return Optional.empty();
        BlockState before = world.getBlockState(pos);
        if (!before.isOf(Blocks.OAK_LEAVES) || before.get(LeavesBlock.PERSISTENT)) return Optional.empty();
        var drops = Block.getDroppedStacks(before, world, pos, null, worker, ItemStack.EMPTY);
        return Optional.of(new Harvest(pos, List.of(new Change(pos, before, Blocks.AIR.getDefaultState())), drops));
    }

    /** Requires the caller to consume one real oak sapling in the same transaction. */
    public static Optional<Change> planPlantOak(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos) || !world.isChunkLoaded(pos.down())) return Optional.empty();
        BlockState before = world.getBlockState(pos);
        BlockState after = Blocks.OAK_SAPLING.getDefaultState();
        if (!before.isAir() || !after.canPlaceAt(world, pos)) return Optional.empty();
        return Optional.of(new Change(pos, before, after));
    }

    /** Requires one berry; the planted bush subsequently renews through native random ticks. */
    public static Optional<Change> planPlantBerries(ServerWorld world, BlockPos pos) {
        if (!world.isInBuildLimit(pos) || !world.isInBuildLimit(pos.down())
                || !world.isChunkLoaded(pos) || !world.isChunkLoaded(pos.down())) return Optional.empty();
        BlockState before = world.getBlockState(pos);
        BlockState after = Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 0);
        if (!before.isAir() || !after.canPlaceAt(world, pos)) return Optional.empty();
        return Optional.of(new Change(pos, before, after));
    }

    /** Twelve-block lean-to: a three-wide, two-high rear wall and a three-by-two roof. */
    public static List<BlockPos> shelter(BlockPos origin) {
        var result = new ArrayList<BlockPos>();
        for (int x = -1; x <= 1; x++) {
            for (int y = 0; y <= 1; y++) result.add(origin.add(x, y, 1));
            for (int z = 0; z <= 1; z++) result.add(origin.add(x, 2, z));
        }
        return List.copyOf(result);
    }

    public static Set<BlockPos> standingPositions(ServerWorld world, BlockPos target) {
        var result = new LinkedHashSet<BlockPos>();
        for (Direction direction : Direction.Type.HORIZONTAL) {
            // A worker standing on the ground can reach the lower canopy as well as a roof.
            for (int dy = -3; dy <= 1; dy++) {
                BlockPos feet = target.offset(direction).up(dy);
                if (walkable(world, feet)) result.add(feet);
            }
        }
        return result;
    }

    /** All loaded working positions within the existing action reach, including diagonal approaches. */
    public static Set<BlockPos> workingPositions(ServerWorld world, BlockPos target, double reach) {
        if (!(reach > 0 && reach <= 4)) throw new IllegalArgumentException("Work reach must be in (0, 4]");
        int bound = (int) Math.ceil(reach);
        var result = new LinkedHashSet<BlockPos>();
        Vec3d center = Vec3d.ofCenter(target);
        for (BlockPos mutable : BlockPos.iterate(target.add(-bound, -bound, -bound),
                target.add(bound, bound, bound))) {
            BlockPos feet = mutable.toImmutable();
            // A future construction block must not occupy the worker's body or head.
            if (feet.equals(target) || feet.up().equals(target)
                    || Vec3d.ofBottomCenter(feet).squaredDistanceTo(center) > reach * reach) continue;
            if (walkable(world, feet)) result.add(feet);
        }
        return result;
    }

    public static Optional<BlockPos> standNear(ServerWorld world, BlockPos target) {
        return standingPositions(world, target).stream()
                .filter(feet -> Vec3d.ofBottomCenter(feet).squaredDistanceTo(Vec3d.ofCenter(target)) <= 2.4 * 2.4)
                .min(Comparator.comparingDouble(target::getSquaredDistance));
    }

    public static boolean walkable(ServerWorld world, BlockPos feet) {
        if (!world.isChunkLoaded(feet) || !world.isChunkLoaded(feet.up()) || !world.isChunkLoaded(feet.down())) {
            return false;
        }
        BlockState below = world.getBlockState(feet.down());
        BlockState body = world.getBlockState(feet);
        BlockState head = world.getBlockState(feet.up());
        return (below.isSolidBlock(world, feet.down()) || below.isOf(Blocks.FARMLAND)) && body.getCollisionShape(world, feet).isEmpty()
                && head.getCollisionShape(world, feet.up()).isEmpty()
                && body.getFluidState().isEmpty() && head.getFluidState().isEmpty();
    }
}
