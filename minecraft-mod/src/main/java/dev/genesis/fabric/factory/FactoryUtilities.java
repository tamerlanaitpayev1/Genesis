package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.factory.ResearchPlanner;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.BlockState;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Small bounded utility operations; every payment and placement stays inside the shared batch WAL. */
public final class FactoryUtilities {
    public static final int RESEARCH_ENERGY_PER_PACK = 100;
    public static final int BUILD_ENERGY_PER_BLOCK = 200;
    private FactoryUtilities() { }

    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        FactoryNodeState node = batch.node(pos);
        if (node == null) return false;
        switch (batch.kind(pos)) {
            case "lab" -> research(batch, pos, node);
            case "blueprint_builder" -> build(batch, pos, node);
            // A station is an ordinary persistent inventory. Vanilla hoppers service real rail carts;
            // this adapter never teleports carts or mutates an entity outside the inventory WAL.
            case "circuit_controller", "train_station" -> { }
            default -> { return false; }
        }
        return true;
    }

    /** Pull-based adjacent gates avoid order-dependent saved booleans and unbounded circuit propagation. */
    public static boolean allows(FactorySession.Batch batch, BlockPos pos) {
        if (batch.kind(pos).equals("circuit_controller")) return true;
        for (Direction direction : Direction.values()) {
            BlockPos controllerPos = pos.offset(direction);
            if (!batch.kind(controllerPos).equals("circuit_controller")) continue;
            FactoryNodeState controller = batch.node(controllerPos);
            if (controller == null || !FactoryDefense.operational(controller)
                    || FactorySession.redstoneStopped(batch.world(), controllerPos)) return false;
            if (controller.conditionItem.isEmpty()) continue;
            var inventory = batch.inventory(controllerPos.offset(batch.facing(controllerPos).getOpposite()));
            if (inventory == null) return false;
            int count = 0;
            // Monitoring includes renamed/component-bearing items; no components are discarded or consumed.
            for (var item : inventory) if (!item.isEmpty()
                    && Registries.ITEM.getId(item.getItem()).toString().equals(controller.conditionItem))
                count = Math.addExact(count, item.getCount());
            if (count >= controller.conditionBelow) return false;
        }
        return true;
    }

    public static ResearchPlanner.State researchState(JsonObject global) {
        var unlocked = new TreeSet<String>();
        var technologies = global.getAsJsonObject("technologies");
        var science = global.getAsJsonObject("science");
        if (technologies == null || science == null || technologies.size() > 64 || science.size() > 64)
            throw new IllegalArgumentException("Invalid factory research maps");
        for (var entry : technologies.entrySet()) {
            var value = entry.getValue();
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean() || !value.getAsBoolean())
                throw new IllegalArgumentException("Unlocked technology must be true");
            unlocked.add(entry.getKey());
        }
        var paid = new TreeMap<String, Map<String, Integer>>();
        for (var entry : science.entrySet()) {
            if (!entry.getValue().isJsonObject() || entry.getValue().getAsJsonObject().size() > 64)
                throw new IllegalArgumentException("Invalid science payment map");
            var costs = new TreeMap<String, Integer>();
            var value = entry.getValue().getAsJsonObject();
            for (String item : value.keySet()) costs.put(item, Math.toIntExact(FactoryNodeState.integer(value, item)));
            paid.put(entry.getKey(), costs);
        }
        return new ResearchPlanner.State(unlocked, paid);
    }

    private static void research(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        FactoryResearchQueue.select(batch, node);
        if (node.recipe.isEmpty()) { FactoryProduction.clearJob(node); return; }
        var stock = FactorySession.counts(node.items, FactoryProduction.INPUT);
        var planned = ResearchPlanner.contribute(researchState(batch.global), node.recipe, stock, 1);
        if (planned.isEmpty()) { FactoryProduction.clearJob(node); return; }
        var plan = planned.get();
        var after = FactorySession.copy(node.items);
        int packs = 0;
        var consumed = new TreeMap<String, Integer>();
        for (var item : stock.entrySet()) {
            int paid = item.getValue() - plan.stockAfter().getOrDefault(item.getKey(), 0);
            if (paid > 0) {
                if (!FactorySession.remove(after, FactoryProduction.INPUT, item.getKey(), paid)) return;
                packs = Math.addExact(packs, paid);
                consumed.put(item.getKey(), paid);
            }
        }
        if (packs == 0 || !FactoryProduction.ready(node, "research/" + node.recipe, 20, FactoryProduction.now(batch))
                || !batch.spendEnergy(pos, Math.multiplyExact(packs, RESEARCH_ENERGY_PER_PACK))) return;
        var technologies = new JsonObject();
        plan.stateAfter().unlocked().forEach(id -> technologies.addProperty(id, true));
        var science = new JsonObject();
        plan.stateAfter().paid().forEach((technology, payment) -> {
            var value = new JsonObject(); payment.forEach(value::addProperty); science.add(technology, value);
        });
        node.items = after;
        FactoryStatistics.record(batch, "item", Map.of(), consumed);
        batch.global.add("technologies", technologies); batch.global.add("science", science);
        FactoryProduction.finished(batch, node, 0);
    }

    private static void build(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (FactorySession.count(node.items, FactoryProduction.AUX, "genesis:construction_robot") == 0
                || FactorySession.count(node.items, FactoryProduction.AUX, "genesis:blueprint") == 0) return;
        Identifier id = Identifier.tryParse(node.recipe);
        if (id == null || !Registries.BLOCK.containsId(id)) return;
        BlockState desired = Registries.BLOCK.get(id).getDefaultState();
        if (desired.isAir() || desired.hasBlockEntity() || desired.getBlock().asItem() == Items.AIR) return;
        String material = Registries.ITEM.getId(desired.getBlock().asItem()).toString();
        if (FactorySession.count(node.items, FactoryProduction.INPUT, material) == 0) return;
        int cursor = batch.scanCursor(pos, node) % 9;
        Direction facing = batch.facing(pos);
        BlockPos target = pos.offset(facing, 1 + cursor / 3).offset(facing.rotateYClockwise(), cursor % 3 - 1);
        if (!FactoryProduction.observe(batch, target)) return;
        batch.scanCursor(pos, node, (cursor + 1) % 9);
        if (!FactorySession.neighborhoodLoaded(batch.world(), target) || batch.changedBlock(target) || WorldMutationProtection.isProtected(batch.world(), target)
                || !batch.world().getBlockState(target).isAir() || !batch.world().isChunkLoaded(target.down())
                || !batch.world().getBlockState(target.down()).isSolidBlock(batch.world(), target.down())
                || !FactoryConstruction.supported(batch.world(), target, desired) || !desired.canPlaceAt(batch.world(), target)) return;
        var after = FactorySession.copy(node.items);
        if (!FactorySession.remove(after, FactoryProduction.INPUT, material, 1)
                || !batch.spendEnergy(pos, BUILD_ENERGY_PER_BLOCK)) return;
        batch.replace(target, desired);
        FactoryStatistics.record(batch, "item", Map.of(), Map.of(material, 1));
        node.cursor = (cursor + 1) % 9;
        node.items = after;
        FactoryProduction.finished(batch, node, 0);
    }
}
