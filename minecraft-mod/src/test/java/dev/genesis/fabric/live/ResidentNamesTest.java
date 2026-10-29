package dev.genesis.fabric.live;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ResidentNamesTest {
    @Test void colonyPauseTakesPrecedenceOverAnUnfinishedTaskAndInactiveChunks() {
        assertEquals("genesis.activity.paused", ResidentNames.activityKey("BUILD_EXTRA",
                "BUILD_EXTRA at 4, 64, 8", true, "waiting for entity-ticking chunks"));
        assertEquals("genesis.activity.build", ResidentNames.activityKey("BUILD_EXTRA",
                "BUILD_EXTRA at 4, 64, 8", false, ""));
    }

    @Test void bothInactiveWorldStatesHideWorkWithoutClearingTheTask() {
        String task = "CRAFT";
        assertEquals("genesis.activity.waiting_chunks", ResidentNames.activityKey(task,
                "CRAFT at 4, 64, 8", false, "waiting for loaded chunks"));
        assertEquals("genesis.activity.waiting_entities", ResidentNames.activityKey(task,
                "CRAFT at 4, 64, 8", false, "waiting for entity-ticking chunks"));
        assertEquals("genesis.activity.craft", ResidentNames.activityKey(task,
                "CRAFT at 4, 64, 8", false, ""));
    }

    @Test void historicalIdleReasonDoesNotOverrideWorkAfterTheResidentResumes() {
        String previous = "Waiting for workshop or first farm tool; optional construction deferred";
        assertEquals("genesis.activity.waiting_bootstrap", ResidentNames.activityKey("IDLE", previous, false, ""));
        assertEquals("genesis.activity.harvest", ResidentNames.activityKey("WOOD", previous, false, ""));
        assertEquals("genesis.activity.haul", ResidentNames.activityKey("DEPOSIT", previous, false, ""));
    }

    @Test void onlyExactKnownReasonsAreLocalizedAndUnknownIdleDoesNotInventCropProgress() {
        String known = "Surveying loaded terrain for food, water and materials";
        assertFalse(ResidentNames.decisionTextKey(known).isEmpty());
        assertEquals("genesis.activity.surveying", ResidentNames.activityKey("IDLE", known, false, ""));
        assertEquals("", ResidentNames.decisionTextKey(known + "; interrupted"));
        assertEquals("", ResidentNames.decisionTextKey("Waiting for wheat to ripen"));
        assertEquals("genesis.activity.idle", ResidentNames.activityKey("IDLE", "Unknown future reason", false, ""));
    }
}
