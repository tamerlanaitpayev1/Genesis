package dev.genesis.fabric.live;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
import net.minecraft.block.FarmlandBlock;
import net.minecraft.block.TallPlantBlock;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Loaded-world crop observations and immutable mutation plans; never changes blocks or spawns drops. */
public final class LiveFarming {
    private static final int MAX_RADIUS = 16;
    private static final int MAX_SEED_GRASS_RADIUS = 24;

    private LiveFarming() { }

    /**
     * Returns soil coordinates, nearest first. The crop position is {@code soil.up()}.
     * Both soil and crop exclusions are honored so reservations cannot select the same plot twice.
     */
    public static List<BlockPos> findPlots(ServerWorld world, BlockPos origin, int radius, Set<BlockPos> excluded) {
        return find(world, origin, radius, excluded, soil -> {
            if (!world.isChunkLoaded(soil.up()) || excluded.contains(soil.up())) return false;
            BlockState ground = world.getBlockState(soil);
            BlockState crop = world.getBlockState(soil.up());
            return (tillable(ground) || ground.isOf(Blocks.FARMLAND))
                    && (crop.isAir() || crop.isOf(Blocks.WHEAT)) && hydrated(world, soil)
                    && !LiveEcology.standingPositions(world, soil.up()).isEmpty();
        });
    }

    public static Optional<BlockPos> findPlot(ServerWorld world, BlockPos origin, int radius, Set<BlockPos> excluded) {
        return findPlots(world, origin, radius, excluded).stream().findFirst();
    }

    /** Finds the crop block itself. A mature crop can still be harvested if its water disappeared. */
    public static Optional<BlockPos> findMatureWheat(ServerWorld world, BlockPos origin, int radius,
                                                   Set<BlockPos> excluded) {
        return findMatureWheat(world, origin, radius, excluded, pos -> true);
    }

    /** Checks at most sixteen nearby candidates with the caller's potentially costly reachability test. */
    public static Optional<BlockPos> findMatureWheat(ServerWorld world, BlockPos origin, int radius,
                                                   Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        return find(world, origin, radius, excluded, LiveResourceIndex.Kind.WHEAT, crop ->
                !excluded.contains(crop.down()) && matureWheat(world.getBlockState(crop))
                        && !LiveEcology.standingPositions(world, crop).isEmpty()).stream()
                .sorted(LiveEcology.resourceOrder(origin, reachable))
                .limit(16).filter(reachable).findFirst();
    }

    /** Requires the controller to validate and spend one use of a real hoe in the same WAL action. */
    public static Optional<LiveEcology.Change> planTill(ServerWorld world, BlockPos soil) {
        if (!world.isChunkLoaded(soil) || !world.isChunkLoaded(soil.up())) return Optional.empty();
        BlockState before = world.getBlockState(soil);
        if (!tillable(before) || !world.getBlockState(soil.up()).isAir() || !hydrated(world, soil)) {
            return Optional.empty();
        }
        return Optional.of(new LiveEcology.Change(soil, before,
                Blocks.FARMLAND.getDefaultState().with(FarmlandBlock.MOISTURE, 7)));
    }

    /** Takes a soil coordinate; one real wheat seed must be consumed with this crop-block change. */
    public static Optional<LiveEcology.Change> planPlantWheat(ServerWorld world, BlockPos soil) {
        BlockPos crop = soil.up();
        if (!world.isChunkLoaded(soil) || !world.isChunkLoaded(crop)
                || !world.getBlockState(soil).isOf(Blocks.FARMLAND) || !hydrated(world, soil)) {
            return Optional.empty();
        }
        BlockState before = world.getBlockState(crop);
        BlockState after = Blocks.WHEAT.getDefaultState();
        if (!before.isAir() || !after.canPlaceAt(world, crop)) return Optional.empty();
        return Optional.of(new LiveEcology.Change(crop, before, after));
    }

    public static Optional<LiveEcology.Harvest> planHarvestWheat(ServerWorld world, BlockPos crop, Entity worker) {
        return planHarvestWheat(world, crop, worker, ItemStack.EMPTY);
    }

    /**
     * Samples Minecraft's real mature-wheat loot once. Persist these exact stacks in the WAL;
     * replay must use recorded results, never roll the loot table again.
     */
    public static Optional<LiveEcology.Harvest> planHarvestWheat(ServerWorld world, BlockPos crop, Entity worker,
                                                               ItemStack tool) {
        if (!world.isChunkLoaded(crop)) return Optional.empty();
        BlockState before = world.getBlockState(crop);
        if (!matureWheat(before)) return Optional.empty();
        var drops = Block.getDroppedStacks(before, world, crop, null, worker, tool);
        return Optional.of(new LiveEcology.Harvest(crop,
                List.of(new LiveEcology.Change(crop, before, Blocks.AIR.getDefaultState())), drops));
    }

    public static Optional<BlockPos> findSeedGrass(ServerWorld world, BlockPos origin, int radius,
                                                  Set<BlockPos> excluded) {
        return findSeedGrass(world, origin, radius, excluded, pos -> true);
    }

    /**
     * Searches at most the existing 24-block colony observation radius, without expanding crop plots.
     * Checks at most sixteen candidates with the caller's potentially costly, shared-budget reachability test.
     */
    public static Optional<BlockPos> findSeedGrass(ServerWorld world, BlockPos origin, int radius,
                                                  Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        return find(world, origin, radius, excluded, LiveResourceIndex.Kind.SEED_GRASS, grass ->
                availableSeedGrass(world, grass, excluded)
                        && !LiveEcology.standingPositions(world, grass).isEmpty()).stream()
                .sorted(LiveEcology.resourceOrder(origin, reachable))
                .limit(16).filter(reachable).findFirst();
    }

    /** Vanilla grass loot can be empty. Never synthesize a guaranteed seed from a failed roll. */
    public static Optional<LiveEcology.Harvest> planSeedGrass(ServerWorld world, BlockPos grass, Entity worker) {
        return planSeedGrass(world, grass, worker, Set.of());
    }

    /**
     * A tall plant is one resource: sample its lower half once while both halves still exist,
     * then journal both removals. Vanilla loot checks the counterpart and may produce no seed.
     * Never sample a second time during replay, or leave the other half outside the transaction.
     */
    public static Optional<LiveEcology.Harvest> planSeedGrass(ServerWorld world, BlockPos grass, Entity worker,
                                                            Set<BlockPos> excluded) {
        if (!availableSeedGrass(world, grass, excluded)) return Optional.empty();
        BlockState before = world.getBlockState(grass);
        var drops = Block.getDroppedStacks(before, world, grass, null, worker, ItemStack.EMPTY);
        List<LiveEcology.Change> changes = new ArrayList<>(2);
        if (before.isOf(Blocks.TALL_GRASS)) {
            // The native neighbour update can remove the lower half too; the WAL records both
            // absolute outcomes, including a partially applied transaction after interruption.
            changes.add(new LiveEcology.Change(grass.up(), world.getBlockState(grass.up()), Blocks.AIR.getDefaultState()));
        }
        changes.add(new LiveEcology.Change(grass, before, Blocks.AIR.getDefaultState()));
        return Optional.of(new LiveEcology.Harvest(grass, List.copyOf(changes), drops));
    }

    /** Index only the lower half so one tall plant never becomes two independent loot rolls. */
    public static boolean seedGrass(BlockState state) {
        return state.isOf(Blocks.SHORT_GRASS) || state.isOf(Blocks.TALL_GRASS)
                && state.get(TallPlantBlock.HALF) == DoubleBlockHalf.LOWER;
    }

    private static boolean availableSeedGrass(ServerWorld world, BlockPos grass, Set<BlockPos> excluded) {
        if (!world.isInBuildLimit(grass) || !world.isChunkLoaded(grass) || excluded.contains(grass)
                || WorldMutationProtection.isProtected(world, grass)) return false;
        BlockState state = world.getBlockState(grass);
        if (!seedGrass(state)) return false;
        if (state.isOf(Blocks.SHORT_GRASS)) return true;
        BlockPos upper = grass.up();
        if (!world.isInBuildLimit(upper) || !world.isChunkLoaded(upper) || excluded.contains(upper)
                || WorldMutationProtection.isProtected(world, upper)) return false;
        BlockState counterpart = world.getBlockState(upper);
        return counterpart.isOf(Blocks.TALL_GRASS) && counterpart.get(TallPlantBlock.HALF) == DoubleBlockHalf.UPPER;
    }

    public static boolean matureWheat(BlockState state) {
        return state.isOf(Blocks.WHEAT) && ((CropBlock) Blocks.WHEAT).isMature(state);
    }

    /** Matches FarmlandBlock's water search: x/z ±4, soil y..y+1, including flowing/waterlogged water. */
    public static boolean hydrated(ServerWorld world, BlockPos soil) {
        if (!world.isChunkLoaded(soil)) return false;
        for (BlockPos water : BlockPos.iterate(soil.add(-4, 0, -4), soil.add(4, 1, 4))) {
            if (world.isChunkLoaded(water) && world.getFluidState(water).isIn(FluidTags.WATER)) return true;
        }
        return false;
    }

    private static boolean tillable(BlockState state) {
        return state.isOf(Blocks.DIRT) || state.isOf(Blocks.GRASS_BLOCK);
    }

    private static List<BlockPos> find(ServerWorld world, BlockPos origin, int radius, Set<BlockPos> excluded,
                                      Predicate<BlockPos> accepts) {
        return find(world, origin, radius, excluded, null, accepts);
    }

    private static List<BlockPos> find(ServerWorld world, BlockPos origin, int radius, Set<BlockPos> excluded,
                                      LiveResourceIndex.Kind kind, Predicate<BlockPos> accepts) {
        int maximum = kind == LiveResourceIndex.Kind.SEED_GRASS ? MAX_SEED_GRASS_RADIUS : MAX_RADIUS;
        int bound = Math.max(1, Math.min(maximum, radius));
        List<BlockPos> candidates = new ArrayList<>();
        Iterable<BlockPos> observations = kind == null
                ? BlockPos.iterate(origin.add(-bound, -LiveEcology.VERTICAL_RANGE, -bound), origin.add(bound, LiveEcology.VERTICAL_RANGE, bound))
                : LiveResourceIndex.candidates(world, origin, bound, kind);
        for (BlockPos mutable : observations) {
            if (mutable.getSquaredDistance(origin) > (long) bound * bound || excluded.contains(mutable)
                    || !world.isChunkLoaded(mutable) || !accepts.test(mutable)) continue;
            candidates.add(mutable.toImmutable());
        }
        candidates.sort(Comparator.comparingDouble(origin::getSquaredDistance));
        return List.copyOf(candidates);
    }
}
