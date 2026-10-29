package dev.genesis.core.production;

/** Seeds reserved for crops cannot be diverted to other uses; planting converts them into living crops. */
public final class CropPolicy {
    private CropPolicy() { }

    public record SeedPlan(int reserve, int plantableSeeds, int surplus, int missingSeeds) { }

    public static int seedReserve(int plannedEmptyPlots) {
        nonnegative(plannedEmptyPlots, "empty plots");
        return Math.max(1, plannedEmptyPlots);
    }

    public static SeedPlan plan(int availableSeeds, int plannedEmptyPlots) {
        nonnegative(availableSeeds, "seed stock");
        int reserve = seedReserve(plannedEmptyPlots);
        return new SeedPlan(reserve, Math.min(plannedEmptyPlots, availableSeeds),
                Math.max(0, availableSeeds - reserve), Math.max(0, reserve - availableSeeds));
    }

    public static boolean canPlant(int availableSeeds, int plannedEmptyPlots) {
        return plan(availableSeeds, plannedEmptyPlots).plantableSeeds() > 0;
    }

    public static int availableBeyondReserve(int availableSeeds, int plannedEmptyPlots) {
        return plan(availableSeeds, plannedEmptyPlots).surplus();
    }

    private static void nonnegative(int value, String name) {
        if (value < 0) throw new IllegalArgumentException(name + " must not be negative");
    }
}
