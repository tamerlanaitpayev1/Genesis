package dev.genesis.core.factory.power;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VoltageRulesTest {
    @Test
    void legacyNetworksKeepTheirOriginalEnergySemantics() {
        for (String kind : List.of("factory_generator", "nuclear_reactor", "accumulator", "assembler",
                "ore_washer", "power_pole", "equipment_charger")) {
            assertEquals(VoltageRules.Tier.LOW, VoltageRules.conductorTier(kind));
            assertFalse(VoltageRules.isTransformer(kind));
            assertTrue(VoltageRules.converter(kind).isEmpty());
        }
        assertEquals(VoltageRules.Tier.MEDIUM, VoltageRules.conductorTier("mv_cable"));
        assertEquals(VoltageRules.Tier.HIGH, VoltageRules.conductorTier("hv_cable"));
        assertTrue(VoltageRules.converter(null).isEmpty());
        assertFalse(VoltageRules.isTransformer(null));
    }

    @Test
    void everySupportedDirectionConservesInputAsOutputAndPositiveLoss() {
        for (String name : List.of("lv_mv_transformer", "mv_lv_transformer", "mv_hv_transformer", "hv_mv_transformer")) {
            var converter = VoltageRules.converter(name).orElseThrow();
            assertTrue(VoltageRules.isTransformer(name));
            assertEquals(converter.inputEnergy(), converter.outputEnergy() + converter.lossEnergy());
            assertTrue(converter.lossEnergy() > 0 && converter.outputEnergy() > 0);
            assertTrue(converter.inputEnergy() <= 128_000);
            assertEquals(20, converter.ticks());
            assertEquals(converter.inputEnergy() / 50, converter.lossEnergy());
        }
        assertEquals(980, VoltageRules.converter("lv_mv_transformer").orElseThrow().outputEnergy());
        assertEquals(3920, VoltageRules.converter("hv_mv_transformer").orElseThrow().outputEnergy());
    }

    @Test
    void repeatedStepUpAndStepDownCannotCreateEnergyEvenWithUnconvertedRemainders() {
        for (String[] pair : List.of(new String[]{"lv_mv_transformer", "mv_lv_transformer"},
                new String[]{"mv_hv_transformer", "hv_mv_transformer"})) {
            var up = VoltageRules.converter(pair[0]).orElseThrow();
            var down = VoltageRules.converter(pair[1]).orElseThrow();
            assertEquals(up.input(), down.output());
            assertEquals(up.output(), down.input());
            int low = 128_000, high = 0, lost = 0;
            for (int round = 0; round < 100; round++) {
                if (low >= up.inputEnergy()) { low -= up.inputEnergy(); high += up.outputEnergy(); lost += up.lossEnergy(); }
                if (high >= down.inputEnergy()) { high -= down.inputEnergy(); low += down.outputEnergy(); lost += down.lossEnergy(); }
                assertEquals(128_000, low + high + lost);
                assertTrue(low >= 0 && high >= 0 && low + high <= 128_000);
            }
            assertTrue(lost > 0);
        }
    }

    @Test
    void invalidAndUnboundedConverterDefinitionsAreRejected() {
        var low = VoltageRules.Tier.LOW; var medium = VoltageRules.Tier.MEDIUM;
        assertThrows(IllegalArgumentException.class, () -> new VoltageRules.Converter(low, low, 1000, 20));
        assertThrows(IllegalArgumentException.class, () -> new VoltageRules.Converter(low, VoltageRules.Tier.HIGH, 1000, 20));
        assertThrows(IllegalArgumentException.class, () -> new VoltageRules.Converter(low, medium, 0, 20));
        assertThrows(IllegalArgumentException.class, () -> new VoltageRules.Converter(low, medium, 1001, 20));
        assertThrows(IllegalArgumentException.class, () -> new VoltageRules.Converter(low, medium, Integer.MAX_VALUE, 20));
        assertThrows(IllegalArgumentException.class, () -> new VoltageRules.Converter(low, medium, 1000, 0));
        assertThrows(IllegalArgumentException.class, () -> new VoltageRules.Converter(null, medium, 1000, 20));
    }
}
