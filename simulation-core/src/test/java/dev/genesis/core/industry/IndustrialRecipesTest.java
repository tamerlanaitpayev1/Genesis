package dev.genesis.core.industry;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static dev.genesis.core.industry.IndustrialRecipes.*;
import static org.junit.jupiter.api.Assertions.*;

class IndustrialRecipesTest {
    @Test
    void furnaceChargesForEachDistinctSupportedMaterialAndCannotReprocessOutputs() {
        Map<String, String> expected = Map.of("minecraft:raw_iron", "minecraft:iron_ingot",
                "minecraft:raw_copper", "minecraft:copper_ingot", "minecraft:raw_gold", "minecraft:gold_ingot",
                "minecraft:sand", "minecraft:glass", "minecraft:cobblestone", "minecraft:stone",
                "genesis:raw_uranium", "genesis:uranium_ingot");
        expected.forEach((input, output) -> {
            Recipe found = recipe(ELECTRIC_FURNACE, input).orElseThrow();
            assertEquals(input, found.input());
            assertEquals(output, found.output());
            assertEquals(input.equals("genesis:raw_uranium") ? 800 : 400, found.energy());
            assertTrue(recipe(ELECTRIC_FURNACE, output).isEmpty());
            assertTrue(recipe(REFINERY, input).isEmpty());
            assertTrue(recipe(OIL_PUMP, input).isEmpty());
        });
        assertTrue(recipe(ELECTRIC_FURNACE, "minecraft:iron_ore").isEmpty(), "Raw material extraction must not be bypassed");
    }

    @Test
    void petroleumChainPaysEnergyAndReturnsExactlyTheOriginalContainerType() {
        Recipe extraction = recipe(OIL_PUMP, EMPTY_CANISTER).orElseThrow();
        Recipe refining = recipe(REFINERY, extraction.output()).orElseThrow();
        Fuel fuel = fuel(refining.output()).orElseThrow();
        assertEquals(CRUDE_OIL_CANISTER, extraction.output());
        assertEquals(400, extraction.energy());
        assertEquals(FUEL_CANISTER, refining.output());
        assertEquals(800, refining.energy());
        assertEquals(16_000, fuel.energy());
        assertEquals(extraction.input(), fuel.remainder());
        assertTrue(recipe(OIL_PUMP, CRUDE_OIL_CANISTER).isEmpty());
        assertTrue(recipe(REFINERY, EMPTY_CANISTER).isEmpty());
        assertTrue(recipe(REFINERY, FUEL_CANISTER).isEmpty());
        assertTrue(fuel(CRUDE_OIL_CANISTER).isEmpty(), "Crude petroleum cannot bypass its paid refining step");
        assertTrue(fuel(EMPTY_CANISTER).isEmpty());
    }

    @Test
    void onlySpecifiedFuelsProduceEnergyAndNuclearMaterialIsNotAFuelYet() {
        for (String item : new String[]{"minecraft:coal", "minecraft:charcoal"}) {
            Fuel fuel = fuel(item).orElseThrow();
            assertEquals(8_000, fuel.energy());
            assertNull(fuel.remainder());
        }
        for (String item : new String[]{"minecraft:coal_block", "minecraft:oak_log", "minecraft:lava_bucket",
                "genesis:raw_uranium", "genesis:uranium_ingot", "genesis:oil_deposit"}) assertTrue(fuel(item).isEmpty());
        assertTrue(recipe(null, "minecraft:raw_iron").isEmpty());
        assertTrue(recipe(ELECTRIC_FURNACE, null).isEmpty());
        assertTrue(recipe("minecraft:furnace", "minecraft:raw_iron").isEmpty());
        assertTrue(recipe("genesis:unknown", "minecraft:raw_iron").isEmpty());
        assertTrue(fuel(null).isEmpty());
    }

    @Test
    void publicRecordsRejectUnpayableOrMalformedRules() {
        for (int energy : new int[]{Integer.MIN_VALUE, -1, 0, MAX_BUFFER + 1, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new Recipe("minecraft:sand", "minecraft:glass", energy));
            assertThrows(IllegalArgumentException.class, () -> new Fuel(energy, null));
        }
        for (String invalid : new String[]{"", "sand", "minecraft:", "minecraft:Sand", "minecraft:raw iron", "minecraft:sand:extra"}) {
            assertThrows(IllegalArgumentException.class, () -> new Recipe(invalid, "minecraft:glass", 400));
            assertThrows(IllegalArgumentException.class, () -> new Recipe("minecraft:sand", invalid, 400));
            assertThrows(IllegalArgumentException.class, () -> new Fuel(400, invalid));
        }
        assertThrows(NullPointerException.class, () -> new Recipe(null, "minecraft:glass", 400));
        assertThrows(IllegalArgumentException.class, () -> new Recipe("minecraft:sand", "minecraft:sand", 400));
        assertEquals(MAX_BUFFER, new Fuel(MAX_BUFFER, EMPTY_CANISTER).energy());
    }
}
