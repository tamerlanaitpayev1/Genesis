package dev.genesis.core.social.power;

import org.junit.jupiter.api.Test;

import static dev.genesis.core.social.power.OratorySystem.*;
import static org.junit.jupiter.api.Assertions.*;

class OratorySystemTest {
    @Test
    void sameSpeechProducesSupportAndObjectionFromDifferentPersonalEvidence() {
        Speech speech = new Speech(1, 0, 1, 1);
        Result supporter = hear(ListenerState.neutral(1), speech, new Appraisal(1, 1, 1, 0.5));
        Result opponent = hear(ListenerState.neutral(2), speech, new Appraisal(0, 1, 0, 0.5));
        assertEquals(Response.SUPPORT, supporter.response());
        assertEquals(Response.OBJECT, opponent.response());
        assertTrue(supporter.change() > 0);
        assertTrue(opponent.change() < 0);
    }

    @Test
    void styleIsCappedAndCannotOverrideStrongContraryEvidence() {
        ListenerState listener = ListenerState.neutral(1);
        Appraisal appraisal = new Appraisal(0, 1, 0, 1);
        Result plain = hear(listener, new Speech(1, 0, 1, 0), appraisal);
        Result polished = hear(listener, new Speech(1, 0, 1, 1), appraisal);
        assertEquals(Response.OBJECT, polished.response());
        assertTrue(Math.abs(polished.styleContribution()) <= MAX_STYLE_EFFECT);
        assertTrue(Math.abs(polished.state().support() - plain.state().support()) <= MAX_STYLE_EFFECT);
        assertTrue(Math.abs(polished.change()) <= MAX_CHANGE);
    }

    @Test
    void repeatingOrReorderingSpeechCannotAccumulateCreditAfterStateReconstruction() {
        Speech speech = new Speech(3, 0, 1, 1);
        Appraisal appraisal = new Appraisal(0.5, 0, 0.5, 1);
        Result first = hear(ListenerState.neutral(1), speech, appraisal);
        ListenerState restored = new ListenerState(first.state().listenerId(),
                first.state().lastSpeechId(), first.state().support());
        assertEquals(Response.REPEATED, hear(restored, speech, appraisal).response());
        assertEquals(restored, hear(restored, speech, appraisal).state());
        assertEquals(restored, hear(restored, new Speech(2, 0, 0, 1), appraisal).state());
    }

    @Test
    void distrustAndLackOfEvidenceCanLeaveListenerUndecided() {
        Result result = hear(ListenerState.neutral(1), new Speech(1, 0, 1, 1),
                new Appraisal(0.5, 0, 0.5, 0));
        assertEquals(0.5, result.state().support());
        assertEquals(Response.UNDECIDED, result.response());
        assertEquals(0, result.styleContribution());
    }

    @Test
    void speechAndListenerInputsAreFiniteAndSelfCreditIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Speech(0, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Appraisal(0, Double.NaN, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new ListenerState(1, 0, Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> hear(ListenerState.neutral(0),
                new Speech(1, 0, 1, 1), new Appraisal(1, 1, 1, 1)));
    }
}
