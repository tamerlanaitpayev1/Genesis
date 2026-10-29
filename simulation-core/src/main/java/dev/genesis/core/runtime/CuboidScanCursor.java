package dev.genesis.core.runtime;

import java.util.Objects;

/** Allocation-free x/y/z cursor. Skipped/unloaded cells still consume one scan operation. */
public final class CuboidScanCursor {
    @FunctionalInterface
    public interface CellVisitor { void visit(int x, int y, int z); }

    private final int minX, minY, minZ, width, height, total;
    private int next;

    public CuboidScanCursor(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        long width = (long) maxX - minX + 1;
        long height = (long) maxY - minY + 1;
        long depth = (long) maxZ - minZ + 1;
        if (width < 1 || height < 1 || depth < 1 || width > 1_000_000 || height > 1_000_000
                || depth > 1_000_000 || width * height > 1_000_000 || width * height * depth > 1_000_000) {
            throw new IllegalArgumentException("Scan must contain 1..1000000 cells");
        }
        this.minX = minX; this.minY = minY; this.minZ = minZ;
        this.width = (int) width; this.height = (int) height;
        this.total = (int) (width * height * depth);
    }

    /** Does not allocate a coordinate object, load chunks, or retain visitor/world references. */
    public int advance(int maximum, CellVisitor visitor) {
        if (maximum < 0) throw new IllegalArgumentException("Negative scan limit");
        Objects.requireNonNull(visitor, "visitor");
        int count = Math.min(maximum, remaining());
        int end = next + count;
        while (next < end) {
            int index = next;
            visitor.visit(minX + index % width, minY + (index / width) % height,
                    minZ + index / (width * height));
            next++; // If observation fails, resume at that cell rather than silently skipping it.
        }
        return count;
    }

    public int remaining() { return total - next; }
    public boolean complete() { return next == total; }
    public void reset() { next = 0; }
}
