package dev.genesis.ai;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RenewalFoodLedgerV1Test {
    private static final Position PLOT = new Position(2, 64, 0);
    @Test void plantingIsPaidButNotCountedAsEatingAndFirstHarvestNeverProvesRenewalFood() {
        var ledger = new RenewalFoodLedgerV1(PLOT, 1, false);
        ledger.plant(PLOT, 1); ledger.verifyStock(0, 0);
        assertEquals(1, ledger.snapshot().planted()); assertEquals(0, ledger.snapshot().eaten());
        ledger.harvest(PLOT, 2); ledger.eat(3, 35); ledger.eat(4, 20);
        assertEquals(2, ledger.snapshot().usefulMeals()); assertEquals(0, ledger.snapshot().provenMeals());
        ledger.harvest(PLOT, 5); ledger.eat(6, 10);
        assertEquals(1, ledger.snapshot().provenMeals()); assertEquals(10, ledger.snapshot().provenRelief()); ledger.verifyStock(1, 0);
    }
    @Test void oldBerryInEitherCargoOrBarrelInvalidatesAWholeMixedBatchWithoutInventingFifo() {
        var ledger = new RenewalFoodLedgerV1(PLOT, 2, false); ledger.plant(PLOT, 1);
        ledger.harvest(PLOT, 2); ledger.eat(3, 35); ledger.eat(4, 35); ledger.verifyStock(0, 1);
        ledger.harvest(PLOT, 5); assertFalse(ledger.snapshot().certifiedStock());
        ledger.eat(6, 35); ledger.eat(7, 35); ledger.eat(8, 35); assertEquals(0, ledger.snapshot().provenMeals());
        ledger.harvest(PLOT, 9); ledger.eat(10, 6); assertEquals(1, ledger.snapshot().provenMeals());
    }
    @Test void providedBushCannotBecomePolicyPlantedJustByHarvestingItTwice() {
        var ledger = new RenewalFoodLedgerV1(PLOT, 0, true);
        ledger.harvest(PLOT, 1); ledger.eat(2, 35); ledger.eat(3, 35); ledger.harvest(PLOT, 4); ledger.eat(5, 35);
        assertEquals(0, ledger.snapshot().provenMeals()); assertFalse(ledger.snapshot().policyPlanted());
    }
    @Test void duplicatePaidMutationIsRejectedBeforeChangingTheLedgerAndReplayKeepsTheProof() {
        var ledger = new RenewalFoodLedgerV1(PLOT, 1, false); ledger.plant(PLOT, 1); var frozen = ledger.snapshot();
        assertThrows(IllegalArgumentException.class, () -> ledger.plant(PLOT, 1)); assertEquals(frozen, ledger.snapshot());
        var copy = RenewalFoodLedgerV1.restore(frozen);
        for (var candidate : new RenewalFoodLedgerV1[]{ledger, copy}) {
            candidate.harvest(PLOT, 2); candidate.eat(3, 35); candidate.eat(4, 35); candidate.harvest(PLOT, 5); candidate.eat(6, 4.999);
        }
        assertEquals(ledger.snapshot(), copy.snapshot()); assertEquals(0, ledger.snapshot().provenMeals());
        assertEquals(1, ledger.snapshot().wastedMeals());
        assertThrows(IllegalStateException.class, () -> ledger.verifyStock(2, 0));
    }
    @Test void restoredProofCannotExceedOneFreshBatchOrCountInitialAndFirstHarvestStock() {
        var tooLargeBatch = new RenewalFoodLedgerV1.Snapshot(RenewalFoodLedgerV1.CONTRACT, PLOT, 64, 3, 4, 1, 64,
                0, 64, 0, 0, 0, 67, 1, true, true, true, 2);
        assertThrows(IllegalArgumentException.class, () -> RenewalFoodLedgerV1.restore(tooLargeBatch));
        var tooManyProven = new RenewalFoodLedgerV1.Snapshot(RenewalFoodLedgerV1.CONTRACT, PLOT, 64, 0, 4, 1, 67,
                67, 0, 3, 2345, 105, 70, 1, true, true, false, 2);
        assertThrows(IllegalArgumentException.class, () -> RenewalFoodLedgerV1.restore(tooManyProven));
        var tooFewMutations = new RenewalFoodLedgerV1.Snapshot(RenewalFoodLedgerV1.CONTRACT, PLOT, 1, 4, 4, 1, 0,
                0, 0, 0, 0, 0, 2, 1, true, true, false, 2);
        assertThrows(IllegalArgumentException.class, () -> RenewalFoodLedgerV1.restore(tooFewMutations));
    }
}
