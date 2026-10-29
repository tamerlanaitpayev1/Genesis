package dev.genesis.fabric.live;

import dev.genesis.core.mechanics.MechanicalNetwork;
import dev.genesis.core.mechanics.MechanicalNetwork.Cell;
import dev.genesis.core.mechanics.MechanicalNetwork.Kind;
import dev.genesis.core.mechanics.MechanicalNetwork.Node;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.PillarBlock;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Bounded observations of physical horizontal transmissions. No world writes, chunk loads or retained cache. */
public final class LiveMechanicalNetwork {
    public static final int RADIUS = 24;
    private static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
    private static final Direction[] X_PORTS = {Direction.EAST, Direction.WEST};
    private static final Direction[] Z_PORTS = {Direction.NORTH, Direction.SOUTH};

    private LiveMechanicalNetwork() { }

    /** Footprint includes connected parts, observed water drives and the foundations beneath them. */
    public record Report(Set<BlockPos> footprint, MechanicalNetwork.Report network, String reason) {
        public Report {
            Set<BlockPos> copy = new LinkedHashSet<>();
            for (BlockPos position : footprint) copy.add(position.toImmutable());
            footprint = Collections.unmodifiableSet(copy);
            Objects.requireNonNull(network, "network");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** The entire component stops if even one open port reaches an unknown or out-of-budget cell. */
    public static Report inspect(ServerWorld world, BlockPos station) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(station, "station");
        return new Observation(world, station.toImmutable()).inspect();
    }

    private record Part(Kind kind, boolean flowingWater) { }

    /** All observations are discarded at the end of this one inspection. */
    private static final class Observation {
        private final ServerWorld world;
        private final BlockPos root;
        private final Map<BlockPos, Part> observed = new LinkedHashMap<>();
        private final Map<BlockPos, Kind> connected = new LinkedHashMap<>();
        private boolean complete = true;
        private String incompleteReason = "";
        private String rootProblem = "A placed stonecutter is required";

        private Observation(ServerWorld world, BlockPos root) { this.world = world; this.root = root; }

        private Report inspect() {
            Part first = observe(root);
            var pending = new ArrayDeque<BlockPos>();
            if (first.kind != null) {
                connected.put(root, first.kind);
                pending.add(root);
            }
            boolean tooLarge = false;
            while (!pending.isEmpty() && !tooLarge) {
                BlockPos position = pending.removeFirst();
                for (Direction direction : ports(connected.get(position))) {
                    BlockPos neighbor = position.offset(direction);
                    Part other = observe(neighbor);
                    if (other.kind == null || !opens(other.kind, direction.getOpposite()) || connected.containsKey(neighbor)) continue;
                    if (connected.size() == MechanicalNetwork.MAX_NODES) {
                        incomplete("More than " + MechanicalNetwork.MAX_NODES + " connected mechanical parts");
                        tooLarge = true;
                        break;
                    }
                    connected.put(neighbor, other.kind);
                    pending.addLast(neighbor);
                }
            }

            Map<Cell, Node> nodes = new LinkedHashMap<>();
            Set<BlockPos> footprint = new LinkedHashSet<>();
            for (var entry : connected.entrySet()) {
                BlockPos position = entry.getKey();
                Kind kind = entry.getValue();
                footprint.add(position);
                footprint.add(position.down());
                Set<Cell> sources = new LinkedHashSet<>();
                if (kind != Kind.GEARBOX) for (Direction direction : ports(kind)) {
                    BlockPos water = position.offset(direction);
                    if (!observe(water).flowingWater) continue;
                    Kind opposite = connected.get(position.offset(direction.getOpposite()));
                    if (opposite == null || !opens(opposite, direction)) continue;
                    // Legacy water--stonecutter--shaft requires a real coaxial shaft, not another
                    // consumer or gearbox. An endpoint shaft may drive any reciprocal neighbor.
                    if (kind == Kind.SAWMILL && opposite != shaftKind(direction.getAxis())) continue;
                    sources.add(cell(water));
                    footprint.add(water);
                    footprint.add(water.down());
                }
                nodes.put(cell(position), new Node(kind, sources));
            }
            var result = MechanicalNetwork.assess(nodes, cell(root), complete);
            String reason;
            if (!result.complete()) reason = "Mechanical network incomplete: " + incompleteReason;
            else if (!result.assembled()) reason = first.kind != Kind.SAWMILL ? rootProblem
                    : "Connect a supported horizontal oak shaft or vertical stripped-oak-wood gearbox";
            else if (result.capacity() == 0) reason = "No flowing water drives a connected shaft";
            else if (result.overloaded()) reason = "Mechanical overload: load " + result.load() + " exceeds capacity " + result.capacity();
            else reason = "Mechanical drive running: " + result.sourceCells().size() + " sources, " + result.machines().size() + " sawmills";
            return new Report(footprint, result, reason);
        }

        private Part observe(BlockPos position) {
            Part previous = observed.get(position);
            if (previous != null) return previous;
            long dx = (long) position.getX() - root.getX();
            long dz = (long) position.getZ() - root.getZ();
            if (position.getY() != root.getY() || dx * dx + dz * dz > (long) RADIUS * RADIUS) {
                incomplete("An open port reaches beyond the " + RADIUS + "-block horizontal observation radius");
                return remember(position, null, false);
            }
            BlockPos floor = position.down();
            if (!world.isInBuildLimit(position) || !world.isInBuildLimit(floor)
                    || !world.isChunkLoaded(position) || !world.isChunkLoaded(floor)) {
                incomplete("Load every connected part, open port and foundation");
                return remember(position, null, false);
            }
            BlockState state = world.getBlockState(position);
            Kind kind = kind(state);
            if (kind != null && !world.getBlockState(floor).isSolidBlock(world, floor)) {
                if (position.equals(root)) rootProblem = "The stonecutter needs solid ground";
                kind = null;
            }
            boolean water = state.isOf(Blocks.WATER) && state.getFluidState().isIn(FluidTags.WATER)
                    && !state.getFluidState().isStill();
            return remember(position, kind, water);
        }

        private Part remember(BlockPos position, Kind kind, boolean water) {
            Part part = new Part(kind, water);
            observed.put(position.toImmutable(), part);
            return part;
        }

        private void incomplete(String reason) {
            complete = false;
            if (incompleteReason.isEmpty()) incompleteReason = reason;
        }
    }

    private static Kind kind(BlockState state) {
        if (state.isOf(Blocks.STONECUTTER)) return Kind.SAWMILL;
        if (state.isOf(Blocks.OAK_LOG)) {
            Direction.Axis axis = state.get(PillarBlock.AXIS);
            return axis == Direction.Axis.Y ? null : shaftKind(axis);
        }
        if (state.isOf(Blocks.STRIPPED_OAK_WOOD) && state.get(PillarBlock.AXIS) == Direction.Axis.Y) return Kind.GEARBOX;
        return null;
    }

    private static Kind shaftKind(Direction.Axis axis) { return axis == Direction.Axis.X ? Kind.SHAFT_X : Kind.SHAFT_Z; }

    private static Direction[] ports(Kind kind) {
        return switch (kind) {
            case SHAFT_X -> X_PORTS;
            case SHAFT_Z -> Z_PORTS;
            case GEARBOX, SAWMILL -> HORIZONTAL;
        };
    }

    private static boolean opens(Kind kind, Direction direction) {
        return switch (kind) {
            case SHAFT_X -> direction.getAxis() == Direction.Axis.X;
            case SHAFT_Z -> direction.getAxis() == Direction.Axis.Z;
            case GEARBOX, SAWMILL -> direction.getAxis().isHorizontal();
        };
    }

    private static Cell cell(BlockPos position) { return new Cell(position.getX(), position.getY(), position.getZ()); }
}
