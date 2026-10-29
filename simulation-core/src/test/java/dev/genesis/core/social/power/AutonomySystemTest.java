package dev.genesis.core.social.power;

import org.junit.jupiter.api.Test;

import static dev.genesis.core.social.power.AutonomySystem.*;
import static org.junit.jupiter.api.Assertions.*;

class AutonomySystemTest {
    @Test
    void neutralContextPreservesEconomicPreferenceAndItsReason() {
        Decision willing = evaluate(Context.neutral(), 1, 0, 5, true, Reason.BENEFICIAL_EXCHANGE, true);
        Decision unwilling = evaluate(Context.neutral(), 2, 0, 5, false, Reason.PROTECTING_RESERVE, true);
        assertEquals(Choice.VOLUNTARY, willing.choice());
        assertTrue(willing.economicallyWilling());
        assertEquals(Reason.BENEFICIAL_EXCHANGE, willing.reason());
        assertEquals(Choice.REFUSAL, unwilling.choice());
        assertEquals(Reason.PROTECTING_RESERVE, unwilling.reason());
        assertFalse(unwilling.transfersResources());
    }

    @Test
    void pressureComplianceIsDistinctFromPreferenceAndAttributedToItsSource() {
        Context pressure = context(0, 0.9, 0.9, 0);
        Decision decision = evaluate(pressure, 1, 0, 3, false, Reason.PROTECTING_RESERVE, true);
        assertEquals(Choice.PRESSURED_COMPLIANCE, decision.choice());
        assertEquals(Reason.PRESSURE_WITHOUT_SUPPORT, decision.reason());
        assertFalse(decision.economicallyWilling());
        assertEquals(pressure, decision.contextAtDecision());
        assertTrue(decision.transfersResources());
        assertEquals(Choice.REFUSAL,
                evaluate(pressure, 2, 1, 3, false, Reason.PROTECTING_RESERVE, true).choice(),
                "A resident's relationship with one actor cannot grant pressure to every other actor");
    }

    @Test
    void economicBenefitDoesNotEstablishFreeAgreementWhenThreatIsPresent() {
        Decision mixed = evaluate(context(0, 0.9, 0.9, 0), 1, 0, 3,
                true, Reason.BENEFICIAL_EXCHANGE, true);
        assertEquals(Choice.PRESSURED_COMPLIANCE, mixed.choice());
        assertEquals(Reason.PRESSURE_PRESENT, mixed.reason());
        assertTrue(mixed.economicallyWilling());
        assertEquals(Choice.VOLUNTARY, evaluate(context(1, 0.9, 0.9, 0), 1, 0, 3,
                true, Reason.BENEFICIAL_EXCHANGE, true).choice());
        assertEquals(Choice.VOLUNTARY, evaluate(context(0, 0.3, 0, 0.5), 1, 0, 3,
                true, Reason.BENEFICIAL_EXCHANGE, true).choice(),
                "Ordinary interdependence is not automatically forced compliance");
    }

    @Test
    void perceivedSupportChangesResponseToSeekingHelpWithoutTransferringAnything() {
        Decision unsupported = evaluate(context(0, 0.9, 0.9, 0), 1, 0, 0,
                false, Reason.PROTECTING_RESERVE, true);
        Decision supported = evaluate(context(0, 0.9, 0.9, 0.9), 1, 0, 0,
                false, Reason.PROTECTING_RESERVE, true);
        assertEquals(Choice.PRESSURED_COMPLIANCE, unsupported.choice());
        assertEquals(Choice.SEEK_SUPPORT, supported.choice());
        assertFalse(supported.transfersResources());
    }

    @Test
    void independenceConfidenceAndResistanceChangeRefusalCapacity() {
        Context lowerCapacity = new Context(0, 0, 0, 0.6, 0.6, 0, 0.5, 0);
        Context higherCapacity = new Context(0, 1, 1, 0.6, 0.6, 0, 0.5, 1);
        assertEquals(Choice.PRESSURED_COMPLIANCE,
                evaluate(lowerCapacity, 1, 0, 0, false, Reason.NO_SURPLUS, true).choice());
        assertEquals(Choice.REFUSAL,
                evaluate(higherCapacity, 1, 0, 0, false, Reason.NO_SURPLUS, true).choice());
    }

    @Test
    void authorityTrustCannotOverridePersonalReserveOrUnfavourableBarter() {
        Context trusted = new Context(0, 0.5, 0.5, 0, 0, 0.5, 1, 0.5);
        for (Reason reason : new Reason[]{Reason.PROTECTING_RESERVE, Reason.NO_SURPLUS, Reason.UNFAVOURABLE_EXCHANGE})
            assertEquals(Choice.REFUSAL, evaluate(trusted, 1, 0, 0, false, reason, true).choice());
        Decision particularTrust = evaluate(trusted, 1, 0, 0, false, Reason.LOW_COOPERATION, true);
        assertEquals(Choice.VOLUNTARY, particularTrust.choice());
        assertEquals(Reason.TRUSTED_REQUEST, particularTrust.reason());
    }

    @Test
    void infeasibleRequestCannotBeApprovedEvenUnderExtremePressure() {
        Decision decision = evaluate(context(0, 1, 1, 0), 1, 0, 0,
                false, Reason.PROTECTING_RESERVE, false);
        assertEquals(Choice.REFUSAL, decision.choice());
        assertEquals(Reason.INFEASIBLE, decision.reason());
        assertFalse(decision.transfersResources());
    }

    @Test
    void contextRejectsUnattributedPressureAndInvalidScalars() {
        assertThrows(IllegalArgumentException.class,
                () -> new Context(-1, 0.5, 0.5, 0, 0.1, 0.5, 0.5, 0.5));
        assertThrows(IllegalArgumentException.class,
                () -> new Context(0, Double.NaN, 0.5, 0, 0, 0.5, 0.5, 0.5));
        assertThrows(IllegalArgumentException.class, () -> context(32, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> context(0, 1.1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Decision(1, 0, 0, Choice.NONE,
                Reason.NONE, Context.neutral(), false));
        assertThrows(IllegalArgumentException.class, () -> new Decision(1, 0, 0, Choice.VOLUNTARY,
                Reason.BENEFICIAL_EXCHANGE, context(0, 0.9, 0.9, 0), true));
        assertThrows(IllegalArgumentException.class, () -> new Decision(1, 0, 0, Choice.PRESSURED_COMPLIANCE,
                Reason.PRESSURE_WITHOUT_SUPPORT, new Context(0, 0.5, 0.5, 0, 0, 0.5, 0.5, 0.5), false));
    }

    private static Context context(int source, double dependency, double threat, double support) {
        return new Context(source, 0.5, 0.5, dependency, threat, support, 0.5, 0.5);
    }
}
