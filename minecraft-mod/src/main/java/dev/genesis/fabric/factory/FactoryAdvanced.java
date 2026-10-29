package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.core.runtime.TickBudget;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import java.util.Map;
import java.util.Set;

/** Paid late-game machines. Beacon service is a bounded lease, launch output is journaled once. */
public final class FactoryAdvanced {
    private FactoryAdvanced() { }
    public record Effects(int speed, int efficiency) { }
    public static String recipeKind(String kind) {
        return kind.equals("assembler_2") || kind.equals("assembler_3") ? "assembler" : kind;
    }
    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        if (!kind.equals("beacon") && !kind.equals("rocket_silo")) return false;
        var node = batch.node(pos); if (node == null) return true;
        if (kind.equals("beacon")) beacon(batch, pos, node); else launch(batch, pos, node);
        return true;
    }
    private static void beacon(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        long now = FactoryProduction.now(batch);
        var old = node.data.getAsJsonObject("beacon");
        if (old != null && old.get("until").getAsLong() > now) return;
        int speed = 0, efficiency = 0, remaining = 2;
        for (int slot : FactoryProduction.AUX) {
            var item = node.items.get(slot); if (!FactoryProduction.ordinary(item)) continue;
            String id = Registries.ITEM.getId(item.getItem()).toString();
            int amount = Math.min(remaining, item.getCount());
            if (id.equals("genesis:speed_module")) speed += amount;
            else if (id.equals("genesis:efficiency_module")) efficiency += amount;
            else continue;
            remaining -= amount; if (remaining == 0) break;
        }
        if (speed + efficiency == 0 || !batch.spendEnergy(pos, 100)) return;
        var data = new JsonObject(); data.addProperty("version", 1); data.addProperty("until", Math.addExact(now, 40));
        data.addProperty("speed", speed); data.addProperty("efficiency", efficiency);
        node.data.add("beacon", data); batch.operation();
    }
    public static Effects effects(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        int speed = kind.equals("assembler_3") ? 4 : kind.equals("assembler_2") ? 2 : 0, efficiency = 0;
        for (Direction side : Direction.values()) {
            BlockPos other = pos.offset(side);
            if (!batch.world().isChunkLoaded(other) || !batch.kind(other).equals("beacon")
                    || FactorySession.redstoneStopped(batch.world(), other)) continue;
            if (batch.runtime != null && !batch.runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) break;
            var source = batch.originalNode(other);
            if (source == null || !FactoryDefense.operational(source) || !source.data.has("beacon")) continue;
            var data = source.data.getAsJsonObject("beacon");
            if (data.get("until").getAsLong() <= FactoryProduction.now(batch)) continue;
            speed += data.get("speed").getAsInt(); efficiency += data.get("efficiency").getAsInt();
        }
        return new Effects(speed, efficiency);
    }
    private static void launch(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (!batch.technologies().contains("genesis:rocket_engineering")) return;
        var after = FactorySession.copy(node.items);
        if (!FactorySession.remove(after, FactoryProduction.INPUT, "genesis:rocket_part", 100)
                || !FactorySession.remove(after, FactoryProduction.INPUT, "genesis:rocket_fuel", 10)
                || !FactorySession.remove(after, FactoryProduction.INPUT, "genesis:satellite", 1)
                || !FactoryProduction.insertAll(after, FactoryProduction.OUTPUT, Map.of("genesis:science_space", 100))) return;
        if (!FactoryProduction.ready(node, "rocket/launch", 1200, FactoryProduction.now(batch))
                || !batch.spendEnergy(pos, 120_000)) return;
        node.items = after;
        FactoryStatistics.record(batch, "item", Map.of("genesis:science_space", 100), Map.of("genesis:rocket_part", 100, "genesis:rocket_fuel", 10, "genesis:satellite", 1));
        FactoryStatistics.event(batch, "genesis:rocket_launch", 1);
        FactoryProduction.finished(batch, node, 100);
    }
    public static void validateBeacon(JsonObject data) {
        if (!data.keySet().equals(Set.of("version", "until", "speed", "efficiency"))
                || FactoryModuleData.integer(data, "version", 1, 1) != 1) throw new IllegalArgumentException("Invalid beacon data");
        FactoryModuleData.integer(data, "until", 0, Long.MAX_VALUE);
        long speed = FactoryModuleData.integer(data, "speed", 0, 2), efficiency = FactoryModuleData.integer(data, "efficiency", 0, 2);
        if (speed + efficiency > 2) throw new IllegalArgumentException("Too many beacon modules");
    }
}
