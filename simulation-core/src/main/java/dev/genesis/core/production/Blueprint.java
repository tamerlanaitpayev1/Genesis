package dev.genesis.core.production;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Ordered, material-backed block placements relative to a ground-level origin. */
public record Blueprint(Type type, List<Placement> placements) {
    public enum Type { WORKSHOP, GRANARY }

    public record Placement(int x, int y, int z, String blockId, String itemId) {
        public Placement {
            if (y < 0 || blockId == null || blockId.isBlank() || itemId == null || itemId.isBlank()) {
                throw new IllegalArgumentException("Invalid blueprint placement");
            }
        }
    }

    public Blueprint {
        Objects.requireNonNull(type, "blueprint type");
        placements = List.copyOf(placements);
        if (placements.isEmpty()) throw new IllegalArgumentException("Blueprint must contain blocks");
        var occupied = new HashSet<Offset>();
        for (Placement placement : placements) {
            if (!occupied.add(new Offset(placement.x(), placement.y(), placement.z()))) {
                throw new IllegalArgumentException("Two blueprint blocks occupy the same position");
            }
        }
    }

    public Map<String, Integer> materials() {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (Placement placement : placements) result.merge(placement.itemId(), 1, Math::addExact);
        return Collections.unmodifiableMap(result);
    }

    public static Blueprint of(Type type) {
        return switch (type) {
            case WORKSHOP -> workshop();
            case GRANARY -> granary();
        };
    }

    /** Open-front shelter; its final workbench placement is the completion marker. */
    public static Blueprint workshop() {
        var blocks = new ArrayList<Placement>();
        for (int x : new int[] {-1, 1}) {
            for (int y = 0; y <= 1; y++) blocks.add(block(x, y, 1, ProductionCatalog.OAK_LOG));
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = 0; z <= 1; z++) blocks.add(block(x, 2, z, ProductionCatalog.OAK_PLANKS));
        }
        blocks.add(block(0, 0, 0, ProductionCatalog.CRAFTING_TABLE));
        return new Blueprint(Type.WORKSHOP, blocks);
    }

    /** Covers the existing barrel at the origin; introduces no barrel or second inventory. */
    public static Blueprint granary() {
        var blocks = new ArrayList<Placement>();
        for (int x : new int[] {-1, 1}) {
            for (int z : new int[] {-1, 1}) {
                for (int y = 0; y <= 1; y++) blocks.add(block(x, y, z, ProductionCatalog.OAK_LOG));
            }
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) blocks.add(block(x, 2, z, ProductionCatalog.OAK_PLANKS));
        }
        return new Blueprint(Type.GRANARY, blocks);
    }

    private static Placement block(int x, int y, int z, String item) {
        return new Placement(x, y, z, item, item);
    }

    private record Offset(int x, int y, int z) { }
}
