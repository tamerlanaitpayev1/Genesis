package dev.genesis.fabric.live;

import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.core.runtime.CuboidScanCursor;
import dev.genesis.core.runtime.TickBudget;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.TallPlantBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Incremental observations, never resource ownership. Every candidate must still pass the original
 * loaded-world predicate and transaction checks. A partially scanned region means pending discovery,
 * not proof of absence; scans resume on later ticks and repeat to observe growth and player changes.
 */
public final class LiveResourceIndex {
    public enum Kind { WATER, OAK_LOG, OAK_LEAVES, BERRIES, WHEAT, SEED_GRASS, MINERAL }
    private static final Set<Block> MINERALS = MineralCatalog.minerals().stream()
            .flatMap(mineral -> mineral.blockIds().stream()).map(id -> Registries.BLOCK.get(Identifier.of(id)))
            .collect(Collectors.toUnmodifiableSet());
    private static final ThreadLocal<LiveResourceIndex> ACTIVE = new ThreadLocal<>();
    private final Map<BlockPos, Region> regions = new LinkedHashMap<>();
    private ServerWorld world;
    private int nextRegion;

    public void configure(ServerWorld world, Set<BlockPos> anchors) {
        if (anchors.isEmpty() || anchors.size() > 2) throw new IllegalArgumentException("One or two colony anchors required");
        if (this.world != world) { regions.clear(); this.world = world; }
        regions.keySet().removeIf(pos -> !anchors.contains(pos));
        for (BlockPos anchor : anchors) regions.computeIfAbsent(anchor.toImmutable(), Region::new);
    }

    /** One cell consumes one operation, including cells outside the sphere and unloaded cells. */
    public int advance(TickBudget budget) {
        if (regions.isEmpty()) return 0;
        List<Region> work = new ArrayList<>(regions.values());
        int consumed = 0;
        while (budget.remaining(TickBudget.Kind.SCAN_CELL) > 0) {
            Region region = work.get(Math.floorMod(nextRegion++, work.size()));
            if (region.cursor.complete()) { region.cursor.reset(); region.passes++; }
            int slice = Math.min(128, Math.min(region.cursor.remaining(), budget.remaining(TickBudget.Kind.SCAN_CELL)));
            if (!budget.tryAcquire(TickBudget.Kind.SCAN_CELL, slice)) break;
            region.cursor.advance(slice, (x, y, z) -> region.observe(world, region.scanPosition.set(x, y, z)));
            consumed += slice;
        }
        return consumed;
    }

    public int pendingCells() { return regions.values().stream().mapToInt(region -> region.cursor.remaining()).sum(); }
    public boolean firstPassComplete() { return !regions.isEmpty() && regions.values().stream().allMatch(r -> r.passes > 0 || r.cursor.complete()); }

    /** Counts of indexed observations, not a claim that those blocks are ripe, reachable or still present. */
    public Map<Kind, Integer> observedCounts(BlockPos anchor) {
        Region region = regions.get(anchor);
        var counts = new EnumMap<Kind, Integer>(Kind.class);
        for (Kind kind : Kind.values()) counts.put(kind, region == null ? 0 : region.positions.get(kind).size());
        return Map.copyOf(counts);
    }

    /** Bounded loaded-world confirmation. A false result during discovery is not proof of no water. */
    public boolean observedWater(ServerWorld expectedWorld, BlockPos anchor) {
        Region region = world == expectedWorld ? regions.get(anchor) : null;
        if (region == null) return false;
        for (BlockPos pos : region.candidateBatch(Kind.WATER))
            if (LiveEcology.hasWater(world, pos)) return true;
        return false;
    }

    public interface Scope extends AutoCloseable { @Override void close(); }
    public Scope activate() {
        LiveResourceIndex previous = ACTIVE.get();
        ACTIVE.set(this);
        return () -> { if (previous == null) ACTIVE.remove(); else ACTIVE.set(previous); };
    }

    /** Active colony searches use the bounded index; direct adapter/command calls retain full search. */
    static Iterable<BlockPos> candidates(ServerWorld world, BlockPos origin, int radius, Kind kind) {
        LiveResourceIndex index = ACTIVE.get();
        Region region = index != null && index.world == world ? index.regions.get(origin) : null;
        if (region != null && radius <= 24) return region.candidateBatch(kind);
        int height = LiveEcology.VERTICAL_RANGE;
        return BlockPos.iterate(origin.add(-radius, -height, -radius), origin.add(radius, height, radius));
    }

    /** Autonomous planning never falls back to an unbudgeted region scan when no index is active. */
    static List<BlockPos> observedCandidates(ServerWorld world, BlockPos origin, Kind kind) {
        LiveResourceIndex index = ACTIVE.get();
        Region region = index != null && index.world == world ? index.regions.get(origin) : null;
        return region == null ? List.of() : region.candidateBatch(kind);
    }

    private static int classify(BlockState state) {
        // A waterlogged leaf is both water and a leaf; observing one must not hide the other.
        int kinds = LiveEcology.hasWater(state) ? bit(Kind.WATER) : 0;
        if (state.isOf(Blocks.OAK_LOG)) return kinds | bit(Kind.OAK_LOG);
        if (state.isOf(Blocks.OAK_LEAVES)) return kinds | bit(Kind.OAK_LEAVES);
        if (state.isOf(Blocks.SWEET_BERRY_BUSH)) return kinds | bit(Kind.BERRIES);
        if (state.isOf(Blocks.WHEAT)) return kinds | bit(Kind.WHEAT);
        if (state.isOf(Blocks.SHORT_GRASS) || state.isOf(Blocks.TALL_GRASS)
                && state.get(TallPlantBlock.HALF) == DoubleBlockHalf.LOWER) return kinds | bit(Kind.SEED_GRASS);
        if (MINERALS.contains(state.getBlock())) return kinds | bit(Kind.MINERAL);
        return kinds;
    }

    private static int bit(Kind kind) { return 1 << kind.ordinal(); }

    private static final class Region {
        private final BlockPos origin;
        private final CuboidScanCursor cursor;
        private final Map<Kind, LinkedHashSet<BlockPos>> positions = new EnumMap<>(Kind.class);
        private final Map<BlockPos, Integer> types = new LinkedHashMap<>();
        private final BlockPos.Mutable scanPosition = new BlockPos.Mutable();
        private long passes;
        private Region(BlockPos origin) {
            this.origin = origin;
            cursor = new CuboidScanCursor(origin.getX() - 24, origin.getY() - 12, origin.getZ() - 24,
                    origin.getX() + 24, origin.getY() + 12, origin.getZ() + 24);
            for (Kind kind : Kind.values()) positions.put(kind, new LinkedHashSet<>());
        }
        private void observe(ServerWorld world, BlockPos pos) {
            if (pos.getSquaredDistance(origin) > 24 * 24) return;
            int actual = world.isInBuildLimit(pos) && world.isChunkLoaded(pos) ? classify(world.getBlockState(pos)) : 0;
            // The supported quarry policy does not excavate below the stockpile's ground level.
            if (pos.getY() < origin.getY()) actual &= ~bit(Kind.MINERAL);
            int previous = types.getOrDefault(pos, 0);
            if (actual == previous) return;
            BlockPos immutable = actual == 0 ? null : pos.toImmutable();
            for (Kind kind : Kind.values()) {
                if (((previous ^ actual) & bit(kind)) == 0) continue;
                if ((actual & bit(kind)) == 0) positions.get(kind).remove(pos);
                else positions.get(kind).add(immutable);
            }
            if (actual == 0) types.remove(pos);
            else types.put(immutable, actual);
        }
        private List<BlockPos> candidateBatch(Kind kind) {
            var known = positions.get(kind);
            if (known.size() <= 256) return List.copyOf(known);
            // Keep the cursor by rotating in insertion order. A dense region cannot starve cells
            // beyond the first batch; absence in this batch only means try again on a later choice.
            var batch = new ArrayList<BlockPos>(256);
            for (int i = 0; i < 256; i++) {
                BlockPos pos = known.removeFirst();
                known.add(pos);
                batch.add(pos);
            }
            return batch;
        }
    }
}
