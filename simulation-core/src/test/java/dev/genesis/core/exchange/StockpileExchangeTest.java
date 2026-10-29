package dev.genesis.core.exchange;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static dev.genesis.core.exchange.StockpileExchange.Direction.EXPORT;
import static dev.genesis.core.exchange.StockpileExchange.Direction.IMPORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StockpileExchangeTest {
    private static final String LOG = "minecraft:oak_log";
    private static final String SEED = "minecraft:wheat_seeds";

    @Test
    void allSupportedItemsUseTheSameConservedExchangeBoundary() {
        for (String item : StockpileExchange.supportedItems()) {
            var imported = StockpileExchange.plan(IMPORT, Map.of(), Map.of(item, 2), item, 1, 64, 0);
            assertEquals(Map.of(item, 1), imported.stockAfter());
            assertEquals(Map.of(item, 1), imported.externalAfter());
            var exported = StockpileExchange.plan(EXPORT, imported.stockAfter(), imported.externalAfter(), item, 1, 64, 0);
            assertEquals(Map.of(), exported.stockAfter());
            assertEquals(Map.of(item, 2), exported.externalAfter());
        }
        assertThrows(IllegalArgumentException.class,
                () -> StockpileExchange.plan(IMPORT, Map.of(), Map.of("minecraft:charcoal", 1), "minecraft:charcoal", 1, 64, 0));
    }

    @Test
    void importConservesBothInventoriesAndIgnoresExportReserve() {
        var plan = StockpileExchange.plan(IMPORT, Map.of(LOG, 3, SEED, 1), Map.of(LOG, 8), LOG, 5, 64, 100);
        assertEquals(5, plan.amount());
        assertEquals(Map.of(LOG, 8, SEED, 1), plan.stockAfter());
        assertEquals(Map.of(LOG, 3), plan.externalAfter());
        assertEquals(11, plan.stockAfter().get(LOG) + plan.externalAfter().get(LOG));
    }

    @Test
    void exportPreservesExactReserveAndUnrelatedItems() {
        var plan = StockpileExchange.plan(EXPORT, Map.of(LOG, 11, SEED, 4), Map.of(LOG, 2), LOG, 64, 64, 7);
        assertEquals(4, plan.amount());
        assertEquals(Map.of(LOG, 7, SEED, 4), plan.stockAfter());
        assertEquals(Map.of(LOG, 6), plan.externalAfter());
        assertEquals(13, plan.stockAfter().get(LOG) + plan.externalAfter().get(LOG));
        for (int available : new int[]{0, 6, 7}) {
            assertEquals(0, StockpileExchange.plan(EXPORT, Map.of(LOG, available), Map.of(), LOG, 64, 64, 7).amount());
        }
    }

    @Test
    void requestSourceAndTargetCapacityIndependentlyLimitTransfer() {
        for (var direction : StockpileExchange.Direction.values()) {
            assertEquals(3, StockpileExchange.plan(direction, Map.of(LOG, 10), Map.of(LOG, 10), LOG, 3, 8, 0).amount());
            assertEquals(2, StockpileExchange.plan(direction, Map.of(LOG, 10), Map.of(LOG, 10), LOG, 8, 2, 0).amount());
            assertEquals(10, StockpileExchange.plan(direction, Map.of(LOG, 10), Map.of(LOG, 10), LOG, 20, 20, 0).amount());
            assertEquals(0, StockpileExchange.plan(direction, Map.of(LOG, 10), Map.of(LOG, 10), LOG, 8, 0, 0).amount());
            assertEquals(0, StockpileExchange.plan(direction, Map.of(LOG, 10), Map.of(LOG, 10), LOG, 0, 8, 0).amount());
        }
    }

    @Test
    void transferredLastItemRemovesSourceKeyAndCannotBeImportedTwice() {
        var first = StockpileExchange.plan(IMPORT, Map.of(), Map.of(LOG, 4), LOG, 64, 64, 0);
        assertEquals(Map.of(), first.externalAfter());
        var second = StockpileExchange.plan(IMPORT, first.stockAfter(), first.externalAfter(), LOG, 64, 64, 0);
        assertEquals(0, second.amount());
        assertEquals(first.stockAfter(), second.stockAfter());
        var returned = StockpileExchange.plan(EXPORT, first.stockAfter(), first.externalAfter(), LOG, 64, 64, 0);
        assertEquals(Map.of(), returned.stockAfter());
        assertEquals(Map.of(LOG, 4), returned.externalAfter());
    }

    @Test
    void relocationMaterialsCanBeImportedAndExportedWithoutDuplicatingThem() {
        for (String item : java.util.List.of("minecraft:oak_slab", "minecraft:barrel")) {
            var imported = StockpileExchange.plan(IMPORT, Map.of(LOG, 3), Map.of(item, 4), item, 4, 64, 0);
            assertEquals(4, imported.amount());
            assertEquals(Map.of(LOG, 3, item, 4), imported.stockAfter());
            assertEquals(Map.of(), imported.externalAfter());
            var exported = StockpileExchange.plan(EXPORT, imported.stockAfter(), imported.externalAfter(),
                    item, 64, 64, 1);
            assertEquals(3, exported.amount());
            assertEquals(Map.of(LOG, 3, item, 1), exported.stockAfter());
            assertEquals(Map.of(item, 3), exported.externalAfter());
        }
    }

    @Test
    void plansAreImmutableIndependentOfTheirInputsAndCanonical() {
        Map<String, Integer> stock = new LinkedHashMap<>(Map.of(SEED, 2, LOG, 3));
        Map<String, Integer> external = new LinkedHashMap<>(Map.of(LOG, 4));
        var plan = StockpileExchange.plan(IMPORT, stock, external, LOG, 1, 64, 0);
        assertEquals(Map.of(SEED, 2, LOG, 3), stock);
        assertEquals(Map.of(LOG, 4), external);
        stock.clear(); external.clear();
        assertEquals(Map.of(LOG, 4, SEED, 2), plan.stockAfter());
        assertEquals(Map.of(LOG, 3), plan.externalAfter());
        assertThrows(UnsupportedOperationException.class, () -> plan.stockAfter().put(LOG, 5));
        assertThrows(UnsupportedOperationException.class, () -> plan.externalAfter().clear());
        assertThrows(UnsupportedOperationException.class, () -> StockpileExchange.supportedItems().clear());
        assertEquals("[minecraft:oak_log, minecraft:wheat_seeds]", plan.stockAfter().keySet().toString());
    }

    @Test
    void malformedInputsAndNegativeLimitsAreRejectedEvenForNoOp() {
        for (int[] limits : new int[][]{{-1, 0, 0}, {0, -1, 0}, {0, 0, -1}}) {
            assertThrows(IllegalArgumentException.class,
                    () -> StockpileExchange.plan(IMPORT, Map.of(), Map.of(), LOG, limits[0], limits[1], limits[2]));
        }
        for (Map<String, Integer> invalid : java.util.List.of(Map.of(LOG, -1), Map.of("oak_log", 1))) {
            assertThrows(IllegalArgumentException.class, () -> StockpileExchange.plan(IMPORT, invalid, Map.of(), LOG, 0, 0, 0));
            assertThrows(IllegalArgumentException.class, () -> StockpileExchange.plan(EXPORT, Map.of(), invalid, LOG, 0, 0, 0));
        }
        assertThrows(IllegalArgumentException.class,
                () -> StockpileExchange.plan(IMPORT, Map.of(), Map.of(), "minecraft:diamond", 0, 0, 0));
    }

    @Test
    void integerOverflowFailsBeforeChangingEitherInput() {
        Map<String, Integer> stock = new LinkedHashMap<>(Map.of(LOG, Integer.MAX_VALUE));
        Map<String, Integer> external = new LinkedHashMap<>(Map.of(LOG, 1));
        assertThrows(ArithmeticException.class, () -> StockpileExchange.plan(IMPORT, stock, external, LOG, 1, 1, 0));
        assertEquals(Map.of(LOG, Integer.MAX_VALUE), stock);
        assertEquals(Map.of(LOG, 1), external);
    }
}
