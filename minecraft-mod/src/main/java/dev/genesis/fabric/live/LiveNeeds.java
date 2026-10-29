package dev.genesis.fabric.live;

import com.google.gson.JsonObject;

import java.util.Objects;

/** Versioned physical physiology only; native world growth, work, food amounts and family time are separate. */
public final class LiveNeeds {
    public static final int VERSION = 1;

    public enum Profile { LEGACY, NATIVE_LONG }

    public record Config(int version, Profile profile) {
        public Config {
            if (version != VERSION) throw new IllegalArgumentException("Unknown physical needs version");
            Objects.requireNonNull(profile, "Physical needs profile is required");
        }

        public static Config legacy() { return new Config(VERSION, Profile.LEGACY); }

        // Divide the original constants, preserving the exact LEGACY floating-point operations.
        private int divisor() { return profile == Profile.LEGACY ? 1 : 20; }
        public double hungerPerTick() { return 0.012 / divisor(); }
        public double thirstPerTick() { return 0.015 / divisor(); }
        public double fatiguePerTick() { return 0.008 / divisor(); }
        public double deprivationDamagePerTick() { return 0.1 / divisor(); }
        public double recoveryPerTick() { return 0.02 / divisor(); }
        public double restPerTick(boolean sheltered) { return (sheltered ? 1.0 : 0.5) / divisor(); }
        public boolean experimental() { return profile == Profile.NATIVE_LONG; }

        public JsonObject json() {
            var value = new JsonObject();
            value.addProperty("version", version);
            value.addProperty("profile", profile.name());
            return value;
        }

        public String description() { return profile.name() + " v" + version + (experimental() ? " (experimental)" : ""); }
    }

    private LiveNeeds() { }
}
