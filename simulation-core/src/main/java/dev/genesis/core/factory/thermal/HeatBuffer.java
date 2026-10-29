package dev.genesis.core.factory.thermal;

/** Abstract game heat, never a temperature or a real engineering measurement. */
public record HeatBuffer(int capacity, int stored) {
    public static final int MAX_CAPACITY = 128_000;

    public HeatBuffer {
        if (capacity < 1 || capacity > MAX_CAPACITY || stored < 0 || stored > capacity)
            throw new IllegalArgumentException("Invalid bounded game heat buffer");
    }

    public int room() { return capacity - stored; }
}
