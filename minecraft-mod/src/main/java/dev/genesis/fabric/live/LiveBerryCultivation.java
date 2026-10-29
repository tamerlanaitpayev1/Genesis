package dev.genesis.fabric.live;

import net.minecraft.block.Blocks;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Bounded observations and food reserves for a small, paid berry garden; never edits the world. */
public final class LiveBerryCultivation {
    public static final String TAKE_TASK = "TAKE_BERRY";
    public static final String PLANT_TASK = "PLANT_BERRY";
    public static final int MAX_ROUTE_PROBES = 4;
    private static final int[] HEIGHTS = {0, 1, -1, 2, -2};
    private static final List<Offset> COLUMNS = columns();

    private LiveBerryCultivation() { }

    /** Keep two physical food items per living person, with a minimum reserve of two. */
    public static boolean maySpendBerry(int availableBerries, int availableFood, int livingPeople, boolean planterBusy) {
        return livingPeople > 0 && availableBerries > 0 && !planterBusy
                && (long) availableFood - 1 >= Math.max(2L, 2L * livingPeople);
    }

    public static int targetBushes(int livingPeople) {
        return livingPeople <= 0 ? 0 : Math.min(12, Math.max(2, livingPeople));
    }

    /**
     * Inspect 24 spaced columns, at five heights each, and probe at most four routes.
     * All garden columns must be loaded before counting existing bushes: missing
     * observations cannot justify planting past the cap. No chunk is requested.
     * The caller excludes infrastructure/other tasks and checks physical occupancy.
     */
    public static Optional<BlockPos> findSite(ServerWorld world, BlockPos stockpile, int livingPeople,
                                             Set<BlockPos> excluded, long activeTick,
                                             Predicate<BlockPos> permitted, Predicate<BlockPos> reachable) {
        int target = targetBushes(livingPeople);
        if (target == 0) return Optional.empty();
        int bushes = 0;
        var observed = new BlockPos[COLUMNS.size()][HEIGHTS.length];
        int start = (int) Math.floorMod(activeTick / 20, (long) COLUMNS.size());
        for (int i = 0; i < COLUMNS.size(); i++) {
            Offset offset = COLUMNS.get((start + i) % COLUMNS.size());
            BlockPos column = stockpile.add(offset.x, 0, offset.z);
            if (!world.isChunkLoaded(column)) return Optional.empty();
            for (int height = 0; height < HEIGHTS.length; height++) {
                BlockPos position = column.up(HEIGHTS[height]);
                if (!world.isInBuildLimit(position)) continue;
                observed[i][height] = position;
                if (world.getBlockState(position).isOf(Blocks.SWEET_BERRY_BUSH)) bushes++;
            }
        }
        if (bushes >= target) return Optional.empty();
        // A full garden needs no reservation scans, entity queries or navigation work.
        var candidates = new ArrayList<BlockPos>(COLUMNS.size());
        for (BlockPos[] column : observed) {
            for (BlockPos position : column) {
                if (position != null && isGardenSite(world, stockpile, position, excluded) && permitted.test(position)) {
                    candidates.add(position);
                    break;
                }
            }
        }
        for (int i = 0; i < Math.min(MAX_ROUTE_PROBES, candidates.size()); i++) {
            BlockPos candidate = candidates.get(i);
            if (reachable.test(candidate)) return Optional.of(candidate);
        }
        return Optional.empty();
    }

    /** Revalidate the real paid destination immediately before its WAL transaction. */
    public static boolean isGardenSite(ServerWorld world, BlockPos stockpile, BlockPos position, Set<BlockPos> excluded) {
        long dx = (long) position.getX() - stockpile.getX();
        long dz = (long) position.getZ() - stockpile.getZ();
        if (Math.abs((long) position.getY() - stockpile.getY()) > 2
                || Math.abs(dx) > 9 || Math.abs(dz) > 9 || dx % 3 != 0 || dz % 3 != 0
                || Math.abs(dx) != 9 && Math.abs(dz) != 9) return false;
        for (BlockPos reserved : excluded) {
            if (Math.abs((long) reserved.getX() - position.getX()) <= 1
                    && Math.abs((long) reserved.getZ() - position.getZ()) <= 1) return false;
        }
        return LiveEcology.planPlantBerries(world, position).isPresent();
    }

    private static List<Offset> columns() {
        var result = new ArrayList<Offset>(24);
        for (int x = -9; x <= 9; x += 3) result.add(new Offset(x, -9));
        for (int z = -6; z <= 9; z += 3) result.add(new Offset(9, z));
        for (int x = 6; x >= -9; x -= 3) result.add(new Offset(x, 9));
        for (int z = 6; z >= -6; z -= 3) result.add(new Offset(-9, z));
        return List.copyOf(result);
    }

    private record Offset(int x, int z) { }
}
