package dev.genesis.ai;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Pure growth-rule contract only; native BlockState.randomTick parity is a separate GameTest. */
class BerryGrowthClockV1Test {
    @Test void lightDrawAndMaturityBoundariesNeverCreateAnUnplantedBush() {
        assertEquals(-1, BerryGrowthClockV1.nextAge(-1, 15, 0));
        assertEquals(0, BerryGrowthClockV1.nextAge(0, 8, 0));
        assertEquals(1, BerryGrowthClockV1.nextAge(0, 9, 0));
        for (int draw = 1; draw < 5; draw++) assertEquals(1, BerryGrowthClockV1.nextAge(1, 15, draw));
        assertEquals(3, BerryGrowthClockV1.nextAge(3, 15, 0));
        assertEquals(1, BerryGrowthClockV1.harvestAge(3));
        assertThrows(IllegalArgumentException.class, () -> BerryGrowthClockV1.harvestAge(2));
    }
    @Test void missingEarlierGrowthCallsDoNotShiftTheLaterCellOpportunity() {
        var p = new Position(2, 64, 0); int expected = BerryGrowthClockV1.draw(23, p, 19);
        for (int i = 1; i < 19; i++) BerryGrowthClockV1.draw(23, new Position(9, 64, 0), i);
        assertEquals(expected, BerryGrowthClockV1.draw(23, p, 19));
        assertThrows(IllegalArgumentException.class, () -> BerryGrowthClockV1.draw(23, p, 2401));
    }
}
