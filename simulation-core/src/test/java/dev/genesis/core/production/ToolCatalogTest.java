package dev.genesis.core.production;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ToolCatalogTest {
    @Test
    void supportedToolsKeepPinnedMaterialDurabilityAndPickaxeTiers() {
        assertEquals(9, ToolCatalog.tools().size());
        for (var entry : Map.of("wooden", 59, "stone", 131, "iron", 250).entrySet()) {
            int rank = entry.getKey().equals("wooden") ? 0 : entry.getKey().equals("stone") ? 1 : 2;
            for (String kind : java.util.List.of("pickaxe", "axe", "hoe")) {
                String item = "minecraft:" + entry.getKey() + "_" + kind;
                var tool = ToolCatalog.require(item);
                assertEquals(entry.getValue(), tool.maxUses());
                assertEquals(rank, tool.rank());
                assertEquals(rank, tool.tier().rank());
                assertEquals(kind.equals("pickaxe"), ToolCatalog.pickaxeTier(item).isPresent());
                if (kind.equals("pickaxe")) assertEquals(rank, ToolCatalog.pickaxeTier(item).orElseThrow());
            }
        }
        assertTrue(ToolCatalog.find(null).isEmpty());
        assertTrue(ToolCatalog.pickaxeTier("minecraft:diamond_pickaxe").isEmpty());
        assertTrue(ToolCatalog.pickaxeTier("minecraft:stick").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> ToolCatalog.maxUses("minecraft:diamond_pickaxe"));
    }

    @Test
    void strongestAvailableToolMustBeTheRightKindAndHaveUsesRemaining() {
        Map<String, Integer> available = new HashMap<>(Map.of(
                "minecraft:wooden_pickaxe", 59, "minecraft:stone_pickaxe", 1,
                "minecraft:iron_pickaxe", 0, "minecraft:iron_axe", 250));
        assertEquals("minecraft:stone_pickaxe", ToolCatalog.bestAvailable(ToolCatalog.Kind.PICKAXE, available).orElseThrow().itemId());
        available.put("minecraft:iron_pickaxe", 1);
        assertEquals("minecraft:iron_pickaxe", ToolCatalog.bestAvailable(ToolCatalog.Kind.PICKAXE, available).orElseThrow().itemId());
        assertEquals("minecraft:iron_axe", ToolCatalog.bestAvailable(ToolCatalog.Kind.AXE, available).orElseThrow().itemId());
        assertTrue(ToolCatalog.bestAvailable(ToolCatalog.Kind.HOE, available).isEmpty());
        assertEquals(1, available.get("minecraft:iron_pickaxe"), "Selection cannot equip or consume a tool by itself");
        assertThrows(IllegalArgumentException.class,
                () -> ToolCatalog.bestAvailable(ToolCatalog.Kind.PICKAXE, Map.of("minecraft:iron_pickaxe", -1)));
    }

    @Test
    void stoneAndIronWearBreakExactlyOnTheLastPaidActionAndRejectCrossMaterialDurability() {
        for (var tool : ToolCatalog.tools().values()) {
            int remaining = tool.maxUses();
            for (int use = 1; use < tool.maxUses(); use++) {
                var result = ToolWear.use(tool.itemId(), remaining);
                assertFalse(result.broken());
                remaining = result.remainingUses();
            }
            assertEquals(1, remaining);
            assertEquals(new ToolWear.Result(0, true), ToolWear.use(tool.itemId(), remaining));
            assertTrue(ToolWear.needsReplacement(tool.itemId(), 0));
            assertEquals(new ToolWear.Result(tool.maxUses(), false), ToolWear.use(tool.itemId(), tool.maxUses(), 0));
            assertThrows(IllegalArgumentException.class, () -> ToolWear.use(tool.itemId(), 0));
            assertThrows(IllegalArgumentException.class, () -> ToolWear.use(tool.itemId(), 1, 2));
            assertThrows(IllegalArgumentException.class, () -> ToolWear.use(tool.itemId(), tool.maxUses() + 1));
        }
        assertThrows(IllegalArgumentException.class, () -> ToolWear.use("minecraft:wooden_pickaxe", 131));
        assertThrows(IllegalArgumentException.class, () -> ToolWear.use("minecraft:stone_pickaxe", 250));
        assertThrows(IllegalArgumentException.class, () -> ToolWear.use("minecraft:stick", 1));
    }

    @Test
    void toolCatalogCannotBeRewrittenOrConstructedWithConflictingMaterials() {
        assertThrows(UnsupportedOperationException.class, () -> ToolCatalog.tools().clear());
        assertThrows(UnsupportedOperationException.class, () -> ToolCatalog.supportedItems().clear());
        assertThrows(IllegalArgumentException.class, () -> new ToolCatalog.Tool("minecraft:wooden_pickaxe",
                ToolCatalog.Kind.PICKAXE, ToolCatalog.Tier.IRON, 250));
        assertThrows(IllegalArgumentException.class, () -> new ToolCatalog.Tool("minecraft:iron_pickaxe",
                ToolCatalog.Kind.PICKAXE, ToolCatalog.Tier.IRON, 59));
    }
}
