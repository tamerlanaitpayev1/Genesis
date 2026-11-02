package dev.genesis.core.agent;

import dev.genesis.core.geology.MineralCatalog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** V5-only capability annotation. The caller supplies already visible cells and a pure local probe. */
public final class AgentMiningAvailability {
    public static final String PROPERTY = "genesis_mining_v5";
    public static final int MAX_PROBES = 8;
    public static final String DEFINITION = "mining-availability-v1;observed-MineralCatalog-including-stone;"
            + "nearest-squared-integer-position-then-xyz;max8;native-current-tool-safety-visibility;"
            + "sawmill-dynamic-footprint-unknown-without-scan;unprobed-unknown;"
            + "no-loot-roll-path-guarantee-or-authority;submit-and-work-revalidate";
    public enum Status {
        AVAILABLE("available"), UNAVAILABLE("unavailable"), UNKNOWN("unknown");
        private final String value;
        Status(String value) { this.value = value; }
        public String value() { return value; }
    }
    private AgentMiningAvailability() { }

    public static boolean target(SeenBlock block) {
        return block != null && MineralCatalog.findByBlock(block.blockId()).isPresent();
    }

    /** Missing/unrecognized markers and markers on non-minerals never suppress candidates. */
    public static Status status(SeenBlock block) {
        if (!target(block)) return Status.UNKNOWN;
        String value = block.properties().get(PROPERTY);
        if (Status.AVAILABLE.value.equals(value)) return Status.AVAILABLE;
        if (Status.UNAVAILABLE.value.equals(value)) return Status.UNAVAILABLE;
        return Status.UNKNOWN;
    }

    /**
     * Keeps the exact visible cells and original order. Never discovers targets or reorders the view.
     * At most eight callbacks, including callbacks returning UNKNOWN; no callback for non-minerals.
     * The pure probe must not roll loot, load chunks, traverse a map, or change the world/agent state.
     */
    public static List<SeenBlock> decorate(List<SeenBlock> observed, Position origin,
                                          Function<SeenBlock, Status> probe) {
        Objects.requireNonNull(origin); Objects.requireNonNull(probe);
        if (observed == null || observed.size() > MAX_BLOCKS) throw new IllegalArgumentException("Unbounded mining view");
        List<SeenBlock> input;
        try { input = List.copyOf(observed); }
        catch (NullPointerException bad) { throw new IllegalArgumentException("Null mining cell", bad); }
        var positions = new HashSet<Position>();
        for (SeenBlock cell : input) {
            interrupted();
            if (!positions.add(cell.position())) throw new IllegalArgumentException("Duplicate mining cell");
        }
        var candidates = input.stream().filter(AgentMiningAvailability::target)
                .sorted(Comparator.comparingLong((SeenBlock cell) -> squared(origin, cell.position()))
                        .thenComparingInt(cell -> cell.position().x()).thenComparingInt(cell -> cell.position().y())
                        .thenComparingInt(cell -> cell.position().z())).limit(MAX_PROBES).toList();
        var statuses = new HashMap<Position, Status>();
        for (SeenBlock cell : candidates) {
            interrupted(); statuses.put(cell.position(), Objects.requireNonNull(probe.apply(cell), "Missing mining result"));
        }
        var result = new ArrayList<SeenBlock>(input.size());
        for (SeenBlock cell : input) {
            interrupted();
            if (!target(cell)) { result.add(cell); continue; }
            var properties = new LinkedHashMap<>(cell.properties());
            properties.put(PROPERTY, statuses.getOrDefault(cell.position(), Status.UNKNOWN).value);
            // Never discard native properties to fit the existing bounded observation contract.
            result.add(new SeenBlock(cell.position(), cell.blockId(), properties));
        }
        return List.copyOf(result);
    }
    private static long squared(Position a, Position b) {
        long x = (long) a.x() - b.x(), y = (long) a.y() - b.y(), z = (long) a.z() - b.z();
        return x * x + y * y + z * z;
    }
    private static void interrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("Mining view interrupted");
    }
}
