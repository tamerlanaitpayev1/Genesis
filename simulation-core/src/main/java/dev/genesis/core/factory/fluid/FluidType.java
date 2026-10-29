package dev.genesis.core.factory.fluid;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/** Game resources, measured in integer units; one bucket is exactly 1,000 units. */
public enum FluidType {
    WATER("water"), STEAM("steam"), CRUDE_OIL("crude_oil"), HEAVY_OIL("heavy_oil"),
    LIGHT_OIL("light_oil"), PETROLEUM("petroleum"), LUBRICANT("lubricant"), SULFURIC_ACID("sulfuric_acid");

    public static final int BUCKET = 1_000;
    private final String id;

    FluidType(String path) { id = "genesis:" + path; }

    public String id() { return id; }

    public static Optional<FluidType> fromId(String id) {
        Objects.requireNonNull(id, "fluid id");
        return Arrays.stream(values()).filter(type -> type.id.equals(id)).findFirst();
    }
}
