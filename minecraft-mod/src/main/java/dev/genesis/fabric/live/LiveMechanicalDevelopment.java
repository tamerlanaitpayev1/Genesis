package dev.genesis.fabric.live;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.PillarBlock;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.block.ShapeContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** A paid two-block mill beside already flowing water. Never creates water, clears land or edits blocks. */
public final class LiveMechanicalDevelopment {
    public static final int MAX_WATER_CHECKS = 32;
    public static final int MAX_ROUTE_PROBES = 4;
    private static final Direction[] DIRECTIONS = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    private LiveMechanicalDevelopment() { }

    public record Proposal(BlockPos machine, BlockPos shaft, BlockPos water, Direction.Axis axis) {
        public Proposal {
            machine = machine.toImmutable(); shaft = shaft.toImmutable(); water = water.toImmutable();
            if (axis != Direction.Axis.X && axis != Direction.Axis.Z || machine.getY() != shaft.getY()
                    || machine.getY() != water.getY()) throw new IllegalArgumentException("Horizontal mill required");
            long dx = (long) shaft.getX() - machine.getX(), dz = (long) shaft.getZ() - machine.getZ();
            if (Math.abs(dx) + Math.abs(dz) != 1 || axis == Direction.Axis.X && dx == 0
                    || axis == Direction.Axis.Z && dz == 0 || (long) water.getX() != (long) machine.getX() - dx
                    || (long) water.getZ() != (long) machine.getZ() - dz) {
                throw new IllegalArgumentException("Expected flowing water, stonecutter and coaxial shaft");
            }
        }

        /** Includes the tiny circuit's observed open ports and foundations, without claiming nearby water. */
        public Set<BlockPos> footprint() {
            var cells = new LinkedHashSet<BlockPos>();
            cells.add(machine); cells.add(shaft); cells.add(water);
            for (Direction direction : DIRECTIONS) cells.add(machine.offset(direction));
            for (Direction direction : DIRECTIONS) if (direction.getAxis() == axis) cells.add(shaft.offset(direction));
            var result = new LinkedHashSet<>(cells);
            for (BlockPos cell : cells) result.add(cell.down());
            return Set.copyOf(result);
        }

        public BlockState block(BlockPos target) {
            if (target.equals(machine)) return Blocks.STONECUTTER.getDefaultState();
            if (target.equals(shaft)) return Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, axis);
            throw new IllegalArgumentException("Target outside the two paid mill cells");
        }

        public String material(BlockPos target) {
            if (target.equals(machine)) return "minecraft:stonecutter";
            if (target.equals(shaft)) return "minecraft:oak_log";
            throw new IllegalArgumentException("Target outside the two paid mill cells");
        }
    }

    public static Optional<Proposal> findSite(ServerWorld world, BlockPos stockpile, Set<BlockPos> excluded,
                                               long activeTick, Predicate<BlockPos> permitted, Predicate<BlockPos> reachable) {
        return findSite(world, stockpile, stockpile, excluded, activeTick, permitted, reachable);
    }

    /** At most 32 indexed water observations, four directions each and four route probes total. */
    public static Optional<Proposal> findSite(ServerWorld world, BlockPos stockpile, BlockPos observer,
                                               Set<BlockPos> excluded, long activeTick,
                                               Predicate<BlockPos> permitted, Predicate<BlockPos> reachable) {
        var waters = new ArrayList<>(LiveResourceIndex.observedCandidates(world, stockpile, LiveResourceIndex.Kind.WATER));
        waters.sort(Comparator.<BlockPos>comparingDouble(stockpile::getSquaredDistance)
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
        if (waters.isEmpty() || !loaded(world, observer)) return Optional.empty();
        int start = (int) Math.floorMod(activeTick / 400 * MAX_ROUTE_PROBES, (long) waters.size());
        int probes = 0;
        for (int index = 0; index < Math.min(MAX_WATER_CHECKS, waters.size()); index++) {
            BlockPos water = waters.get((start + index) % waters.size());
            if (!within(stockpile, water) || !flowing(world, water) || !visibleWater(world, observer, water)) continue;
            for (Direction direction : DIRECTIONS) {
                var proposal = new Proposal(water.offset(direction), water.offset(direction, 2), water, direction.getAxis());
                if (!available(world, stockpile, proposal, false, false)
                        || proposal.footprint().stream().anyMatch(excluded::contains)
                        || !permitted.test(proposal.machine) || !permitted.test(proposal.shaft)) continue;
                if (probes == MAX_ROUTE_PROBES) return Optional.empty();
                probes++;
                if (!reachable.test(proposal.shaft)) continue;
                if (probes == MAX_ROUTE_PROBES) return Optional.empty();
                probes++;
                if (reachable.test(proposal.machine)) return Optional.of(proposal);
            }
        }
        return Optional.empty();
    }

    /**
     * One exact before/after for the caller's paid WAL. The other cell may match the intended block
     * only if the caller has a durable paid marker; matching player blocks cannot become free work.
     */
    public static Optional<LiveEcology.Change> placement(ServerWorld world, BlockPos stockpile, Proposal proposal,
                                                         BlockPos target, boolean machinePaid, boolean shaftPaid) {
        boolean machine = target.equals(proposal.machine), shaft = target.equals(proposal.shaft);
        if (!machine && !shaft || machine && machinePaid || shaft && shaftPaid
                || !available(world, stockpile, proposal, machinePaid, shaftPaid)) return Optional.empty();
        BlockState before = world.getBlockState(target);
        return Optional.of(new LiveEcology.Change(target, before, proposal.block(target)));
    }

    /** Checks a planned/partly paid mill without producing loot, claiming a pre-existing block or editing water. */
    public static boolean available(ServerWorld world, BlockPos stockpile, Proposal proposal,
                                      boolean machinePaid, boolean shaftPaid) {
        for (BlockPos position : proposal.footprint()) if (!within(stockpile, position) || !loaded(world, position)) return false;
        if (!flowing(world, proposal.water)
                || !paidCell(world, proposal, proposal.machine, machinePaid)
                || !paidCell(world, proposal, proposal.shaft, shaftPaid)) return false;
        // A nearby player's shaft/machine must not join the new circuit without authorization.
        for (BlockPos cell : proposal.footprint()) {
            if (cell.getY() != proposal.machine.getY() || cell.equals(proposal.machine) || cell.equals(proposal.shaft)) continue;
            var state = world.getBlockState(cell);
            if (mechanicalPart(state)) return false;
        }
        return true;
    }

    private static boolean paidCell(ServerWorld world, Proposal proposal, BlockPos position, boolean paid) {
        if (!loaded(world, position.up()) || !world.getBlockState(position.down()).isSolidBlock(world, position.down())) return false;
        if (paid) return world.getBlockState(position).equals(proposal.block(position));
        return world.getBlockState(position).isAir() && world.getBlockState(position.up()).isAir()
                && world.getOtherEntities(null, new Box(position), Entity::isAlive).isEmpty();
    }

    private static boolean mechanicalPart(BlockState state) {
        return state.isOf(Blocks.STONECUTTER) || state.isOf(Blocks.OAK_LOG) && state.get(PillarBlock.AXIS) != Direction.Axis.Y
                || state.isOf(Blocks.STRIPPED_OAK_WOOD) && state.get(PillarBlock.AXIS) == Direction.Axis.Y;
    }

    private static boolean visibleWater(ServerWorld world, BlockPos observer, BlockPos water) {
        Vec3d from = Vec3d.ofBottomCenter(observer).add(0, EntityType.VILLAGER.getDimensions().eyeHeight(), 0);
        Vec3d to = Vec3d.ofCenter(water);
        if (!LiveEcology.loadedSightline(world, from, to)) return false;
        var hit = world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.ANY, ShapeContext.absent()));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(water);
    }

    private static boolean flowing(ServerWorld world, BlockPos position) {
        return loaded(world, position) && world.getBlockState(position).isOf(Blocks.WATER)
                && !world.getBlockState(position).getFluidState().isStill();
    }

    private static boolean loaded(ServerWorld world, BlockPos position) {
        return world.isInBuildLimit(position) && world.isChunkLoaded(position);
    }

    private static boolean within(BlockPos stockpile, BlockPos position) {
        return Math.abs((long) stockpile.getY() - position.getY()) <= LiveEcology.VERTICAL_RANGE
                && position.getSquaredDistance(stockpile) <= 24 * 24;
    }
}
