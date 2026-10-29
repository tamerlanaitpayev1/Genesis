package dev.genesis.core.runtime;

/** Fair admission for early native transport work sharing one server budget with later factory work. */
public final class TransportBudgetPolicy {
    private TransportBudgetPolicy() { }

    /** With one or two operations, leave phases 0 and 2 to later subsystems. */
    public static boolean admitted(int operations, long tick, int phase) {
        positive(operations, "operations");
        if (phase < 0 || phase > 3) throw new IllegalArgumentException("phase must be 0..3");
        return operations > 2 || Math.floorMod(tick, 4) == phase;
    }

    /** Advance on the four-tick phase cycle, so eligible phases cannot alias a fixed dimension. */
    public static int worldStart(long tick, int worlds) {
        positive(worlds, "worlds");
        return (int) Math.floorMod(Math.floorDiv(tick, 4), worlds);
    }

    public static int quota(int operations) {
        positive(operations, "operations");
        return Math.max(1, Math.min(4, operations / 4));
    }

    private static void positive(int value, String name) {
        if (value < 1) throw new IllegalArgumentException(name + " must be positive");
    }
}
