package dev.genesis.core.agent;

import dev.genesis.core.production.ToolCatalog;

import java.util.EnumSet;
import java.util.Map;

/** Own observed equipment, not extra inventory or a request to create/repair any item. */
public final class AgentEquipment {
    public static final int MAX_EQUIPPED_TOOLS = 3;
    private static final Snapshot UNKNOWN = new Snapshot(false, Map.of());
    private AgentEquipment() { }

    /** Empty known equipment is different from legacy history that never recorded equipment. */
    public record Snapshot(boolean known, Map<String, Integer> remainingUses) {
        public Snapshot {
            if (remainingUses == null || remainingUses.size() > MAX_EQUIPPED_TOOLS)
                throw new IllegalArgumentException("Missing or excessive equipped tools");
            try { remainingUses = Map.copyOf(remainingUses); }
            catch (NullPointerException bad) { throw new IllegalArgumentException("Equipment cannot contain null", bad); }
            if (remainingUses.size() > MAX_EQUIPPED_TOOLS || !known && !remainingUses.isEmpty())
                throw new IllegalArgumentException("Unknown equipment cannot assert tool ownership");
            var kinds = EnumSet.noneOf(ToolCatalog.Kind.class);
            for (var entry : remainingUses.entrySet()) {
                var tool = ToolCatalog.require(entry.getKey());
                if (entry.getValue() < 1 || entry.getValue() > tool.maxUses() || !kinds.add(tool.kind()))
                    throw new IllegalArgumentException("Equipment requires one valid remaining-durability tool per kind");
            }
        }
    }

    public static Snapshot unknown() { return UNKNOWN; }
    public static Snapshot observed(Map<String, Integer> remainingUses) { return new Snapshot(true, remainingUses); }
}
