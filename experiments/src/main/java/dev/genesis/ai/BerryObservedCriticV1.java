package dev.genesis.ai;

import dev.genesis.core.agent.AgentFood;
import dev.genesis.core.agent.WorldAgentProtocol.*;
import java.util.*;

/** Exactly24 features of the actor's issued R2 observation; never receives the fixture or its ledger. */
final class BerryObservedCriticV1 {
    static final String CONTRACT = "berry-observed-critic-v1-old16-all-food-plus8-visible-local-fields";
    static final int FEATURES = 24;
    static final List<String> EXTRA_FEATURES = List.of("visible_empty_berry_soil", "visible_berry_age0", "visible_berry_age1",
            "visible_berry_age2", "visible_berry_age3", "nearest_visible_bush_distance", "mean_visible_bush_age", "own_berries");
    static final List<String> FEATURE_NAMES = names();
    private BerryObservedCriticV1() { }
    private static List<String> names() {
        var names = new ArrayList<>(PhysicalAgentSupplyTrainingV3.STATE_FEATURE_NAMES); names.addAll(EXTRA_FEATURES); return List.copyOf(names);
    }
    static double[] features(Observation view) {
        Objects.requireNonNull(view);
        double[] result = Arrays.copyOf(PhysicalAgentSupplyTrainingV3.stateFeatures(view), FEATURES);
        result[6] = AgentFood.items().stream().mapToLong(item -> view.cargo().getOrDefault(item, 0)).sum() / 16.0;
        var cells = new HashMap<Position, SeenBlock>(); for (var block : view.blocks()) cells.put(block.position(), block);
        int bushes = 0; double ages = 0, nearest = 6;
        for (var block : view.blocks()) {
            Position p = block.position();
            if (block.blockId().equals("minecraft:air") && !p.equals(view.position()) && p.y() > -2048) {
                SeenBlock support = cells.get(new Position(p.x(), p.y() - 1, p.z()));
                if (support != null && Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:podzol", "minecraft:rooted_dirt").contains(support.blockId())) result[16] += 1.0 / 8;
            }
            if (block.blockId().equals("minecraft:sweet_berry_bush")) {
                int age;
                try { age = Integer.parseInt(block.properties().getOrDefault("age", "-1")); }
                catch (NumberFormatException ignored) { continue; }
                if (age < 0 || age > 3) continue;
                result[17 + age] += 1.0 / 8; bushes++; ages += age;
                double dx = (double) p.x() - view.position().x(), dy = (double) p.y() - view.position().y(), dz = (double) p.z() - view.position().z();
                nearest = Math.min(nearest, Math.sqrt(dx * dx + dy * dy + dz * dz));
            }
        }
        result[21] = nearest / 6; result[22] = bushes == 0 ? 0 : ages / (3 * bushes);
        result[23] = view.cargo().getOrDefault("minecraft:sweet_berries", 0) / 16.0;
        for (int i = 0; i < result.length; i++) result[i] = Math.max(0, Math.min(1, result[i]));
        return result;
    }
}
