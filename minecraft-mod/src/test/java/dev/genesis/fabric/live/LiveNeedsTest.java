package dev.genesis.fabric.live;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LiveNeedsTest {
    @Test void profilesRoundTripAndLegacyRetainsExactRates() {
        var gson = new Gson();
        for (var profile : LiveNeeds.Profile.values()) {
            var config = new LiveNeeds.Config(1, profile);
            assertEquals(config, gson.fromJson(config.json(), LiveNeeds.Config.class));
        }
        var old = LiveNeeds.Config.legacy();
        assertEquals(0.012, old.hungerPerTick());
        assertEquals(0.015, old.thirstPerTick());
        assertEquals(0.008, old.fatiguePerTick());
        assertEquals(0.1, old.deprivationDamagePerTick());
        assertEquals(0.02, old.recoveryPerTick());
        assertEquals(1, old.restPerTick(true));
        assertEquals(0.5, old.restPerTick(false));
        assertFalse(old.experimental());
        assertTrue(new LiveNeeds.Config(1, LiveNeeds.Profile.NATIVE_LONG).experimental());
    }

    @Test void unsupportedPolicyVersionsAndMissingProfilesCannotBecomeAConfig() {
        assertThrows(IllegalArgumentException.class, () -> new LiveNeeds.Config(0, LiveNeeds.Profile.LEGACY));
        assertThrows(IllegalArgumentException.class, () -> new LiveNeeds.Config(2, LiveNeeds.Profile.NATIVE_LONG));
        assertThrows(NullPointerException.class, () -> new LiveNeeds.Config(1, null));
    }
}
