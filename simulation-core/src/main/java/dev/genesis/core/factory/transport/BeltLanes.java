package dev.genesis.core.factory.transport;

import java.util.OptionalInt;

/**
 * Deterministic two-lane belt layout and junction policy, independent of Minecraft.
 * Headings are 0 north, 1 east, 2 south and 3 west. Lane 0 is left when looking
 * along the belt's heading; lane 1 is right. This class never moves inventory contents.
 */
public final class BeltLanes {
    public static final int LANE_COUNT = 2;
    public static final int SLOTS_PER_LANE = 4;
    public static final int SLOT_CAPACITY = 8;
    public static final int INVENTORY_SIZE = 27;
    public static final int LEGACY_SLOT = 8;

    private BeltLanes() { }

    /** Four cells in output-front-first order. New cargo enters only the final cell. */
    public static int[] laneSlots(int lane) {
        checkLane(lane);
        return new int[]{lane, lane + 2, lane + 4, lane + 6};
    }

    /** Only this cell can leave the belt automatically. */
    public static int headSlot(int lane) { checkLane(lane); return lane; }

    /** Only this cell can receive new cargo on the lane. */
    public static int tailSlot(int lane) { checkLane(lane); return lane + 6; }

    public static int[] insertionSlots() { return new int[]{6, 7}; }

    /**
     * External extraction can recover every saved slot, including legacy/manual overflow.
     * This is not the automatic belt-output order, which uses headSlot instead.
     */
    public static int[] extractionSlots() {
        int[] slots = new int[INVENTORY_SIZE];
        for (int slot = 0; slot < slots.length; slot++) slots[slot] = slot;
        return slots;
    }

    /** Returns -1 for saved overflow slots 8..26, which belong to neither lane. */
    public static int laneOfSlot(int slot) {
        if (slot < 0 || slot >= INVENTORY_SIZE) throw new IllegalArgumentException("Invalid belt inventory slot: " + slot);
        return slot < LEGACY_SLOT ? slot % LANE_COUNT : -1;
    }

    /**
     * The nearest lane for a lateral source. sideFromTarget points from the target
     * toward the source; front and rear are not lateral and return empty.
     */
    public static OptionalInt laneForSide(int targetHeading, int sideFromTarget) {
        checkHeading(targetHeading);
        checkHeading(sideFromTarget);
        return switch ((sideFromTarget - targetHeading + 4) % 4) {
            case 3 -> OptionalInt.of(0);
            case 1 -> OptionalInt.of(1);
            default -> OptionalInt.empty();
        };
    }

    /**
     * Selects a target lane for cargo moving along incomingHeading. The movement
     * heading can differ from the source block's facing, as on a splitter output.
     * incomingSidesMask has bit 1&lt;&lt;side for each observed upstream side, pointing
     * FROM the target TO its source. A sole perpendicular input is a natural turn
     * and preserves the lane. Other lateral junctions load their nearest lane.
     * An empty/incomplete mask does not establish a sole input and uses side-loading.
     * Straight input preserves its lane; opposed input is always refused.
     */
    public static OptionalInt destinationLane(int sourceLane, int incomingHeading, int targetHeading,
                                              int incomingSidesMask) {
        checkLane(sourceLane);
        checkHeading(incomingHeading);
        checkHeading(targetHeading);
        if ((incomingSidesMask & ~15) != 0) throw new IllegalArgumentException("Invalid incoming-side mask: " + incomingSidesMask);
        int relative = (incomingHeading - targetHeading + 4) % 4;
        if (relative == 0) return OptionalInt.of(sourceLane);
        if (relative == 2) return OptionalInt.empty();
        int sourceSide = (incomingHeading + 2) % 4;
        if (incomingSidesMask == (1 << sourceSide)) return OptionalInt.of(sourceLane);
        return laneForSide(targetHeading, sourceSide);
    }

    private static void checkLane(int lane) {
        if (lane < 0 || lane >= LANE_COUNT) throw new IllegalArgumentException("Invalid belt lane: " + lane);
    }

    private static void checkHeading(int heading) {
        if (heading < 0 || heading > 3) throw new IllegalArgumentException("Invalid cardinal heading: " + heading);
    }
}
