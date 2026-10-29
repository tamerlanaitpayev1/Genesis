package dev.genesis.fabric.factory;

import net.minecraft.util.math.BlockPos;
import java.util.LinkedHashMap;
import java.util.Map;

/** One canister owns exactly 1,000 units. Both conversion directions preflight items and fluids. */
public final class FactoryFluidContainers {
    public static final int AMOUNT = 1_000;
    public static final String EMPTY = "genesis:empty_canister";
    public static final Map<String, String> FILLED;
    static {
        var entries = new LinkedHashMap<String, String>();
        for (String fluid : new String[]{"water", "steam", "crude_oil", "heavy_oil", "light_oil", "petroleum", "lubricant", "sulfuric_acid"})
            entries.put("genesis:" + fluid, "genesis:" + fluid + "_canister");
        FILLED = java.util.Collections.unmodifiableMap(entries);
    }
    private FactoryFluidContainers() { }
    static boolean canReceive(FactoryNodeState node, String fluid) {
        return FILLED.containsKey(fluid) && (node.filter.isEmpty() || node.filter.equals(fluid))
                && (node.fluids.isEmpty() || node.fluids.containsKey(fluid));
    }
    static void process(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, boolean filling) {
        for (var type : FILLED.entrySet()) {
            String fluid = type.getKey(); if (!canReceive(node, fluid)) continue;
            if (filling ? node.fluids.getOrDefault(fluid, 0) < AMOUNT : node.fluidAmount() > FactoryNodeState.FLUID_CAPACITY - AMOUNT) continue;
            var after = FactorySession.copy(node.items);
            if (!FactorySession.remove(after, FactoryProduction.INPUT, filling ? EMPTY : type.getValue(), 1)
                    || !FactoryProduction.insertAll(after, FactoryProduction.OUTPUT, Map.of(filling ? type.getValue() : EMPTY, 1))) continue;
            if (!FactoryProduction.ready(node, (filling ? "fill/" : "empty/") + fluid, 20, FactoryProduction.now(batch))
                    || !batch.spendEnergy(pos, 40)) return;
            node.items = after;
            FactoryStatistics.record(batch, "item", Map.of(filling ? type.getValue() : EMPTY, 1), Map.of(filling ? EMPTY : type.getValue(), 1));
            FactoryStatistics.record(batch, "fluid", filling ? Map.of() : Map.of(fluid, AMOUNT), filling ? Map.of(fluid, AMOUNT) : Map.of());
            if (filling) FactoryProduction.takeFluid(node.fluids, fluid, AMOUNT); else node.fluids.merge(fluid, AMOUNT, Math::addExact);
            FactoryProduction.finished(batch, node, 0); return;
        }
    }
}
