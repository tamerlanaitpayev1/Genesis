package dev.genesis.core.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/**
 * Executor-owned access affordance on an already visible barrel. This reports the current
 * managed-container boundary, never stock contents, capacity, a location to seek, or a goal.
 * It takes no world handle and cannot inspect other blocks, inventories, or loaded chunks.
 */
public final class AgentContainerAccess {
    public static final String PROPERTY = "genesis_inventory_access";
    public static final String AVAILABLE = "available", UNAVAILABLE = "unavailable";

    private AgentContainerAccess() { }

    /** Preserve the exact bounded visible cells, order and native block properties. */
    public static List<SeenBlock> decorate(List<SeenBlock> observed, Position managedStockpile) {
        if (observed == null || observed.size() > MAX_BLOCKS || managedStockpile == null)
            throw new IllegalArgumentException("Access annotation requires bounded cells and a managed stockpile");
        List<SeenBlock> input;
        try { input = List.copyOf(observed); }
        catch (NullPointerException invalid) { throw new IllegalArgumentException("Null observed cell", invalid); }
        if (input.size() > MAX_BLOCKS) throw new IllegalArgumentException("Observed cells grew beyond their limit");
        var result = new ArrayList<SeenBlock>(input.size());
        for (SeenBlock block : input) {
            if (!block.blockId().equals("minecraft:barrel")) { result.add(block); continue; }
            var properties = new LinkedHashMap<>(block.properties());
            properties.put(PROPERTY, block.position().equals(managedStockpile) ? AVAILABLE : UNAVAILABLE);
            // SeenBlock enforces the existing 16-property/64-character bounds. Never discard
            // a native property to make space; native barrels have only facing and open.
            result.add(new SeenBlock(block.position(), block.blockId(), properties));
        }
        return List.copyOf(result);
    }

    /** Missing, unknown or non-barrel markers do not invent a negative affordance. */
    public static boolean unavailable(SeenBlock block) {
        return block != null && block.blockId().equals("minecraft:barrel")
                && UNAVAILABLE.equals(block.properties().get(PROPERTY));
    }
}
