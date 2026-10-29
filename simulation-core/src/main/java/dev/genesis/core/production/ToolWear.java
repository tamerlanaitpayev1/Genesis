package dev.genesis.core.production;

/** Durability is an action result to journal, not a timer or a navigation cost. */
public final class ToolWear {
    private ToolWear() { }

    public record Result(int remainingUses, boolean broken) { }

    public static Result use(int remainingUses) { return use(remainingUses, 1); }

    /** Charges only successful actions. A batch larger than the remaining durability must be split. */
    public static Result use(int remainingUses, int successfulActions) {
        validate(remainingUses);
        return spend(remainingUses, successfulActions);
    }

    public static Result use(String toolItemId, int remainingUses) { return use(toolItemId, remainingUses, 1); }

    /** Tool-aware validation prevents assigning iron durability to a wooden or unknown tool. */
    public static Result use(String toolItemId, int remainingUses, int successfulActions) {
        validate(toolItemId, remainingUses);
        return spend(remainingUses, successfulActions);
    }

    private static Result spend(int remainingUses, int successfulActions) {
        if (successfulActions < 0 || successfulActions > remainingUses) {
            throw new IllegalArgumentException("Tool cannot pay for this action count");
        }
        int after = remainingUses - successfulActions;
        return new Result(after, after == 0);
    }

    public static boolean needsReplacement(int remainingUses) {
        validate(remainingUses);
        return remainingUses == 0;
    }

    public static boolean needsReplacement(String toolItemId, int remainingUses) {
        validate(toolItemId, remainingUses);
        return remainingUses == 0;
    }

    private static void validate(String toolItemId, int remainingUses) {
        if (remainingUses < 0 || remainingUses > ToolCatalog.maxUses(toolItemId)) {
            throw new IllegalArgumentException("Invalid tool durability");
        }
    }

    private static void validate(int remainingUses) {
        if (remainingUses < 0 || remainingUses > ProductionCatalog.WOODEN_TOOL_MAX_USES) {
            throw new IllegalArgumentException("Invalid wooden tool durability");
        }
    }
}
