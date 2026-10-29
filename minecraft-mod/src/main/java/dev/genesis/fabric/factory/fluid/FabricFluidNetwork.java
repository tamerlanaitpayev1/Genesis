package dev.genesis.fabric.factory.fluid;

import dev.genesis.core.factory.fluid.FluidNetwork;
import dev.genesis.core.factory.fluid.FluidTank;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/** Server-thread observation only: no chunk loading, block entities ticking, or fluid writes. */
public final class FabricFluidNetwork {
    public static final int MAX_NODES = FluidNetwork.MAX_NODES;
    public static final int MAX_OBSERVATIONS = FluidNetwork.MAX_OBSERVATIONS;
    private static final Comparator<BlockPos> ORDER = Comparator.comparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);

    private FabricFluidNetwork() { }

    /** blockId is the registered block ID; the resolver supplies the current transaction's tank overlay. */
    public record Node(String blockId, Set<Direction> ports, FluidTank tank) {
        public Node {
            Objects.requireNonNull(blockId, "block id");
            if (!blockId.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) throw new IllegalArgumentException("Invalid block id");
            EnumSet<Direction> copy = EnumSet.noneOf(Direction.class);
            for (Direction port : Objects.requireNonNull(ports, "ports")) copy.add(Objects.requireNonNull(port, "port"));
            ports = Collections.unmodifiableSet(copy);
            Objects.requireNonNull(tank, "tank");
        }
    }

    public record Edge(BlockPos first, BlockPos second) {
        public Edge {
            first = Objects.requireNonNull(first, "first position").toImmutable();
            second = Objects.requireNonNull(second, "second position").toImmutable();
            if (first.equals(second)) throw new IllegalArgumentException("A pipe cannot connect to itself");
            if (ORDER.compare(first, second) > 0) { BlockPos swap = first; first = second; second = swap; }
        }
    }

    public record Snapshot(List<BlockPos> nodes, Map<BlockPos, Node> snapshots, List<Edge> edges, boolean complete) {
        public Snapshot {
            TreeMap<BlockPos, Node> copy = new TreeMap<>(ORDER);
            Objects.requireNonNull(snapshots, "snapshots").forEach((pos, node) ->
                    copy.put(Objects.requireNonNull(pos, "position").toImmutable(), Objects.requireNonNull(node, "node")));
            if (copy.size() > MAX_NODES) throw new IllegalArgumentException("Fluid component exceeds node limit");
            Set<BlockPos> supplied = new java.util.HashSet<>(Objects.requireNonNull(nodes, "nodes"));
            if (supplied.size() != nodes.size() || !supplied.equals(copy.keySet())) {
                throw new IllegalArgumentException("Fluid positions and snapshots differ");
            }
            nodes = List.copyOf(copy.keySet());
            snapshots = Collections.unmodifiableMap(copy);
            edges = List.copyOf(Objects.requireNonNull(edges, "edges"));
            for (Edge edge : edges) {
                if (!copy.containsKey(edge.first) || !copy.containsKey(edge.second)) {
                    throw new IllegalArgumentException("Edge endpoint is outside the fluid component");
                }
            }
        }

        public boolean compatible() {
            dev.genesis.core.factory.fluid.FluidType type = null;
            for (Node node : snapshots.values()) {
                if (node.tank.isEmpty()) continue;
                var present = node.tank.content().orElseThrow().type();
                if (type != null && type != present) return false;
                type = present;
            }
            return true;
        }

        public boolean usable() { return complete && !nodes.isEmpty() && compatible(); }
    }

    /** Null from resolver is a known non-pipe cell. No resolver call can observe an unloaded chunk. */
    public static Snapshot inspect(ServerWorld world, BlockPos origin, Function<BlockPos, Node> resolver) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(resolver, "resolver");
        Map<FluidNetwork.Cell, Node> original = new TreeMap<>();
        FluidNetwork.Snapshot report = FluidNetwork.inspect(cell(origin),
                point -> world.isOutOfHeightLimit(pos(point)) || world.isChunkLoaded(pos(point)),
                point -> {
                    BlockPos position = pos(point);
                    if (world.isOutOfHeightLimit(position)) return null;
                    Node node = resolver.apply(position);
                    if (node == null) return null;
                    original.put(point, node);
                    Set<FluidNetwork.Face> ports = EnumSet.noneOf(FluidNetwork.Face.class);
                    for (Direction direction : node.ports) ports.add(FluidNetwork.Face.valueOf(direction.name()));
                    return new FluidNetwork.Node(node.blockId, ports, node.tank);
                });
        Map<BlockPos, Node> snapshots = new TreeMap<>(ORDER);
        report.nodes().forEach((point, ignored) -> snapshots.put(pos(point), original.get(point)));
        List<Edge> edges = report.edges().stream().map(edge -> new Edge(pos(edge.first()), pos(edge.second()))).toList();
        return new Snapshot(List.copyOf(snapshots.keySet()), snapshots, edges, report.complete());
    }

    private static FluidNetwork.Cell cell(BlockPos pos) { return new FluidNetwork.Cell(pos.getX(), pos.getY(), pos.getZ()); }
    private static BlockPos pos(FluidNetwork.Cell cell) { return new BlockPos(cell.x(), cell.y(), cell.z()); }
}
