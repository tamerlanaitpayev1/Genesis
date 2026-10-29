package dev.genesis.core.industry;

import org.junit.jupiter.api.Test;

import static dev.genesis.core.industry.IndustrialRecipes.*;
import static org.junit.jupiter.api.Assertions.*;

class EnergyBufferTest {
    @Test
    void oneCoalPaysForTwentyOrdinarySmeltsAndCannotProduceATwentyFirst() {
        var empty = new EnergyBuffer(0);
        var charged = empty.charge(fuel("minecraft:coal").orElseThrow().energy()).orElseThrow();
        int cost = recipe(ELECTRIC_FURNACE, "minecraft:raw_iron").orElseThrow().energy();
        var current = charged;
        for (int count = 0; count < 20; count++) current = current.spend(cost).orElseThrow();
        assertEquals(0, current.stored());
        assertTrue(current.spend(cost).isEmpty());
        assertEquals(0, empty.stored());
        assertEquals(8_000, charged.stored(), "Earlier snapshots must not change when planning later work");
    }

    @Test
    void uraniumCostsTwiceTheEnergyAndOneUnitShortCannotComplete() {
        int cost = recipe(ELECTRIC_FURNACE, "genesis:raw_uranium").orElseThrow().energy();
        var shortAccount = new EnergyBuffer(cost - 1);
        assertTrue(shortAccount.spend(cost).isEmpty());
        assertEquals(cost - 1, shortAccount.stored());
        assertEquals(0, new EnergyBuffer(cost).spend(cost).orElseThrow().stored());
        var account = new EnergyBuffer(8_000);
        for (int count = 0; count < 10; count++) account = account.spend(cost).orElseThrow();
        assertTrue(account.spend(cost).isEmpty());
    }

    @Test
    void fuelCannotBePartiallyBurnedIntoAnOverfullBufferAndArithmeticCannotWrap() {
        int fuelEnergy = fuel(FUEL_CANISTER).orElseThrow().energy();
        var halfFull = new EnergyBuffer(fuelEnergy);
        assertEquals(MAX_BUFFER, halfFull.charge(fuelEnergy).orElseThrow().stored());
        var oneOverHalf = new EnergyBuffer(fuelEnergy + 1);
        assertTrue(oneOverHalf.charge(fuelEnergy).isEmpty());
        assertEquals(fuelEnergy + 1, oneOverHalf.stored());
        assertTrue(new EnergyBuffer(MAX_BUFFER).charge(1).isEmpty());
        assertTrue(new EnergyBuffer(1).charge(Integer.MAX_VALUE).isEmpty());
        assertTrue(new EnergyBuffer(MAX_BUFFER).spend(Integer.MAX_VALUE).isEmpty());
    }

    @Test
    void invalidSavedBalancesAndNonpositiveOperationsAreRejected() {
        for (int value : new int[]{Integer.MIN_VALUE, -1, MAX_BUFFER + 1, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new EnergyBuffer(value));
        }
        var account = new EnergyBuffer(100);
        for (int value : new int[]{Integer.MIN_VALUE, -1, 0}) {
            assertThrows(IllegalArgumentException.class, () -> account.charge(value));
            assertThrows(IllegalArgumentException.class, () -> account.spend(value));
        }
    }
}
