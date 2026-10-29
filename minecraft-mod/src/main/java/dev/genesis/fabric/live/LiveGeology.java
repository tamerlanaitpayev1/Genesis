package dev.genesis.fabric.live;

import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.core.production.ToolCatalog;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.ShapeContext;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Observes existing exposed blocks and plans one paid extraction; never generates or renews deposits. */
public final class LiveGeology {
    public static final int MAX_RADIUS = 24;
    private static final int MAX_PATH_PROBES = 16;
    private static final double[] AIM_HEIGHTS = {0.5, 0.15, 0.85};

    private LiveGeology() { }

    /** A connected component of observed faces, not an estimate of hidden ore reserves. */
    public record Deposit(String mineralId, List<BlockPos> positions) {
        public Deposit { positions = positions.stream().map(BlockPos::toImmutable).toList(); }
    }

    /** Unloaded cells count scan positions skipped because their required neighborhood is unavailable. */
    public record Survey(List<Deposit> deposits, Map<String, Integer> exposedBlocks, int unloadedCells) {
        public Survey {
            deposits = List.copyOf(deposits);
            exposedBlocks = Collections.unmodifiableMap(new LinkedHashMap<>(exposedBlocks));
        }
    }

    /**
     * Looks from resident eye height above origin. Observations stay inside a radius-bounded sphere
     * cut to +/-12 blocks vertically. A visible air face is required; enclosed cavities stay unknown.
     */
    public static Survey survey(ServerWorld world, BlockPos origin, int radius) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(origin, "origin");
        checkRadius(radius);
        Map<BlockPos, String> observed = new LinkedHashMap<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        int unavailable = 0;
        Vec3d eyes = Vec3d.ofBottomCenter(origin).add(0, EntityType.VILLAGER.getDimensions().eyeHeight(), 0);
        int height = Math.min(radius, LiveEcology.VERTICAL_RANGE);
        for (BlockPos mutable : BlockPos.iterate(origin.add(-radius, -height, -radius), origin.add(radius, height, radius))) {
            BlockPos pos = mutable.toImmutable();
            if (pos.getSquaredDistance(origin) > (long) radius * radius || !world.isInBuildLimit(pos)) continue;
            if (!neighborhoodLoaded(world, pos)) { unavailable++; continue; }
            var mineral = MineralCatalog.findByBlock(Registries.BLOCK.getId(world.getBlockState(pos).getBlock()).toString());
            if (mineral.isEmpty() || !hasAirFace(world, pos) || !visible(world, eyes, pos)) continue;
            observed.put(pos, mineral.get().id());
            counts.merge(mineral.get().id(), 1, Integer::sum);
        }
        return new Survey(components(observed), counts, unavailable);
    }

    /** The caller restricts the authorized quarry and supplies a real path/visibility check. */
    public static Optional<BlockPos> findMineable(ServerWorld world, BlockPos origin, int radius,
                                                 Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        return findMineable(world, origin, radius, ToolCatalog.Tier.WOOD.rank(), excluded, pos -> true, reachable);
    }

    /** Apply cheap policy filters before spending the bounded budget of actual path probes. */
    public static Optional<BlockPos> findMineable(ServerWorld world, BlockPos origin, int radius,
                                                 Set<BlockPos> excluded, Predicate<BlockPos> eligible,
                                                 Predicate<BlockPos> reachable) {
        return findMineable(world, origin, radius, ToolCatalog.Tier.WOOD.rank(), excluded, eligible, reachable);
    }

    public static Optional<BlockPos> findMineable(ServerWorld world, BlockPos origin, int radius, int pickaxeTier,
                                                 Set<BlockPos> excluded, Predicate<BlockPos> reachable) {
        return findMineable(world, origin, radius, pickaxeTier, excluded, pos -> true, reachable);
    }

    /** A stronger pick exposes more candidates; tier and cheap policy checks precede actual path probes. */
    public static Optional<BlockPos> findMineable(ServerWorld world, BlockPos origin, int radius, int pickaxeTier,
                                                 Set<BlockPos> excluded, Predicate<BlockPos> eligible,
                                                 Predicate<BlockPos> reachable) {
        Objects.requireNonNull(excluded, "excluded");
        Objects.requireNonNull(eligible, "eligible");
        Objects.requireNonNull(reachable, "reachable");
        if (pickaxeTier < ToolCatalog.Tier.WOOD.rank() || pickaxeTier > ToolCatalog.Tier.IRON.rank()) {
            throw new IllegalArgumentException("Unsupported pickaxe tier: " + pickaxeTier);
        }
        var candidates = new ArrayList<BlockPos>();
        for (Deposit deposit : survey(world, origin, radius).deposits()) {
            for (BlockPos pos : deposit.positions()) {
                if (safeToMine(world, pos, excluded, pickaxeTier) && eligible.test(pos)) candidates.add(pos);
            }
        }
        return candidates.stream().sorted(LiveEcology.resourceOrder(origin, reachable))
                .limit(MAX_PATH_PROBES).filter(reachable).findFirst();
    }

    /**
     * The caller verifies tool, work, actual reach, quarry bounds and Y >= stockpile Y, then commits
     * this one before/after block and exact yield with tool wear. No loot is rolled during replay.
     * Player-placed stone is indistinguishable: an explicitly authorized quarry is essential.
     */
    public static Optional<LiveEcology.Harvest> planMine(ServerWorld world, BlockPos pos, Set<BlockPos> excluded) {
        return planMine(world, pos, excluded, "minecraft:wooden_pickaxe");
    }

    /** One indexed observation, with the same safety checks as real extraction and no loot roll or scan. */
    static boolean isMineableCandidate(ServerWorld world, BlockPos observer, BlockPos target,
                                      Set<BlockPos> excluded, int pickaxeTier) {
        return isMineableCandidate(world, observer, observer, target, excluded, pickaxeTier);
    }

    /** The resident observes from their current position; the colony's bounds still use the stockpile. */
    static boolean isMineableCandidate(ServerWorld world, BlockPos stockpile, BlockPos observer, BlockPos target,
                                      Set<BlockPos> excluded, int pickaxeTier) {
        if (!world.isInBuildLimit(observer) || !world.isChunkLoaded(observer)
                || !isSafeMineableCandidate(world, stockpile, target, excluded, pickaxeTier)) return false;
        Vec3d eyes = Vec3d.ofBottomCenter(observer).add(0, EntityType.VILLAGER.getDimensions().eyeHeight(), 0);
        return visible(world, eyes, target);
    }

    /** Conservative current-quarry checks must not hide a workable face merely occluded from the barrel. */
    static boolean isSafeMineableCandidate(ServerWorld world, BlockPos stockpile, BlockPos target,
                                          Set<BlockPos> excluded, int pickaxeTier) {
        return pickaxeTier >= ToolCatalog.Tier.WOOD.rank() && pickaxeTier <= ToolCatalog.Tier.IRON.rank()
                && target.getY() >= stockpile.getY()
                && Math.abs((long) target.getY() - stockpile.getY()) <= LiveEcology.VERTICAL_RANGE
                && target.getSquaredDistance(stockpile) <= MAX_RADIUS * MAX_RADIUS
                && safeToMine(world, target, excluded, pickaxeTier);
    }

    /**
     * Rolls the native loot table exactly once with the actual plain pickaxe type. The returned stacks
     * must be persisted in the action's after-state; replay must never call this method again for that
     * action. No item or experience entities are emitted, and no block or tool is changed here.
     */
    public static Optional<LiveEcology.Harvest> planMine(ServerWorld world, BlockPos pos, Set<BlockPos> excluded,
                                                       String pickaxeId) {
        Objects.requireNonNull(excluded, "excluded");
        var tier = ToolCatalog.pickaxeTier(pickaxeId);
        if (tier.isEmpty() || !safeToMine(world, pos, excluded, tier.getAsInt())) return Optional.empty();
        return lootPlan(world, pos, pickaxeId);
    }

    /** Exact observed extraction, including a visible underground face; no quarry or hidden-resource search. */
    public static boolean agentMiningAvailable(ServerWorld world, BlockPos observer, BlockPos target,
                                                Set<BlockPos> excluded, int pickaxeTier) {
        if (!world.isInBuildLimit(observer) || !world.isChunkLoaded(observer)
                || target.getSquaredDistance(observer) > 36 || !world.getWorldBorder().contains(target)
                || WorldMutationProtection.isProtected(world, target)
                || !safeToMine(world, target, excluded, pickaxeTier, true)) return false;
        Vec3d eyes = Vec3d.ofBottomCenter(observer).add(0, EntityType.VILLAGER.getDimensions().eyeHeight(), 0);
        return visible(world, eyes, target);
    }

    /** Caller rechecks the chosen face and reach. Loot is sampled once, then persisted with tool wear by its WAL. */
    public static Optional<LiveEcology.Harvest> planAgentMine(ServerWorld world, BlockPos pos,
                                                            Set<BlockPos> excluded, String pickaxeId) {
        var tier = ToolCatalog.pickaxeTier(pickaxeId);
        if (tier.isEmpty() || !world.getWorldBorder().contains(pos) || WorldMutationProtection.isProtected(world, pos)
                || !safeToMine(world, pos, excluded, tier.getAsInt(), true)) return Optional.empty();
        return lootPlan(world, pos, pickaxeId);
    }

    private static Optional<LiveEcology.Harvest> lootPlan(ServerWorld world, BlockPos pos, String pickaxeId) {
        var before = world.getBlockState(pos);
        ItemStack pickaxe = new ItemStack(Registries.ITEM.get(Identifier.of(pickaxeId)));
        if (!pickaxe.isSuitableFor(before)) return Optional.empty();
        List<ItemStack> yields = Block.getDroppedStacks(before, world, pos, null, null, pickaxe)
                .stream().filter(stack -> !stack.isEmpty()).toList();
        if (yields.isEmpty()) return Optional.empty();
        return Optional.of(new LiveEcology.Harvest(pos,
                List.of(new LiveEcology.Change(pos, before, Blocks.AIR.getDefaultState())), yields));
    }

    private static boolean safeToMine(ServerWorld world, BlockPos pos, Set<BlockPos> excluded, int pickaxeTier) {
        return safeToMine(world, pos, excluded, pickaxeTier, false);
    }

    private static boolean safeToMine(ServerWorld world, BlockPos pos, Set<BlockPos> excluded, int pickaxeTier,
                                      boolean allowSolidCeiling) {
        Objects.requireNonNull(excluded, "excluded");
        if (excluded.contains(pos) || !neighborhoodLoaded(world, pos)) return false;
        var block = world.getBlockState(pos);
        var mineral = MineralCatalog.findByBlock(Registries.BLOCK.getId(block.getBlock()).toString());
        if (mineral.isEmpty() || !mineral.get().mineableWith(pickaxeTier) || block.hasBlockEntity()
                || world.getBlockEntity(pos) != null || !block.getFluidState().isEmpty()) return false;
        // A stable full stone ceiling is ordinary Minecraft terrain. Falling blocks and attachments
        // could create unjournaled entities/items, so those still require a richer excavation transaction.
        var aboveState = world.getBlockState(pos.up());
        if (!aboveState.isAir() && (!allowSolidCeiling || !aboveState.isSolidBlock(world, pos.up())
                || aboveState.getBlock() instanceof net.minecraft.block.FallingBlock
                || aboveState.hasBlockEntity() || !aboveState.getFluidState().isEmpty())) return false;
        boolean exposedSide = false;
        for (Direction direction : Direction.values()) {
            BlockPos neighbor = pos.offset(direction);
            var state = world.getBlockState(neighbor);
            if (!state.getFluidState().isEmpty()) return false;
            if (direction.getAxis().isHorizontal()) {
                if (state.isAir()) exposedSide = true;
                // Avoid removing the support of a wall attachment and creating unjournaled drops.
                else if (!state.isSolidBlock(world, neighbor)) return false;
            }
        }
        if (!exposedSide) return false;
        // A resident or other entity standing on the target must not lose its support.
        Box above = new Box(pos.getX(), pos.getY() + 1, pos.getZ(), pos.getX() + 1, pos.getY() + 3, pos.getZ() + 1);
        return world.getOtherEntities(null, above, Entity::isAlive).isEmpty();
    }

    private static boolean neighborhoodLoaded(ServerWorld world, BlockPos pos) {
        if (!world.isInBuildLimit(pos) || !world.isChunkLoaded(pos)) return false;
        for (Direction direction : Direction.values()) {
            BlockPos neighbor = pos.offset(direction);
            if (!world.isInBuildLimit(neighbor) || !world.isChunkLoaded(neighbor)) return false;
        }
        return true;
    }

    private static boolean hasAirFace(ServerWorld world, BlockPos pos) {
        for (Direction direction : Direction.values()) if (world.getBlockState(pos.offset(direction)).isAir()) return true;
        return false;
    }

    private static boolean visible(ServerWorld world, Vec3d eyes, BlockPos target) {
        for (double height : AIM_HEIGHTS) {
            Vec3d point = new Vec3d(target.getX() + 0.5, target.getY() + height, target.getZ() + 0.5);
            // Native raycasting may read adjacent cells at a boundary; confirm the entire guarded path.
            if (!LiveEcology.loadedSightline(world, eyes, point)) return false;
            var hit = world.raycast(new RaycastContext(eyes, point, RaycastContext.ShapeType.COLLIDER,
                    RaycastContext.FluidHandling.ANY, ShapeContext.absent()));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(target)) return true;
        }
        return false;
    }

    private static List<Deposit> components(Map<BlockPos, String> observed) {
        Set<BlockPos> remaining = new LinkedHashSet<>(observed.keySet());
        List<Deposit> result = new ArrayList<>();
        while (!remaining.isEmpty()) {
            BlockPos first = remaining.iterator().next();
            String mineral = observed.get(first);
            remaining.remove(first);
            var queue = new ArrayDeque<BlockPos>();
            List<BlockPos> positions = new ArrayList<>();
            queue.add(first);
            while (!queue.isEmpty()) {
                BlockPos current = queue.removeFirst();
                positions.add(current);
                for (Direction direction : Direction.values()) {
                    BlockPos neighbor = current.offset(direction);
                    if (mineral.equals(observed.get(neighbor)) && remaining.remove(neighbor)) queue.addLast(neighbor);
                }
            }
            result.add(new Deposit(mineral, positions));
        }
        return List.copyOf(result);
    }

    private static void checkRadius(int radius) {
        if (radius < 0 || radius > MAX_RADIUS) throw new IllegalArgumentException("Survey radius must be between 0 and 24");
    }
}
