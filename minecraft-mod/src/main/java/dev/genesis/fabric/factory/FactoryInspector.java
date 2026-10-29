package dev.genesis.fabric.factory;

import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import java.util.Map;

/** Read-only diagnosis of the current snapshot. It never starts a job, spends resources or commits a batch. */
public final class FactoryInspector {
    private FactoryInspector() { }
    public record Result(String reason, String detail) {
        @Override public String toString() { return reason + ": " + detail; }
    }
    private static Result result(String reason, Object detail) { return new Result(reason, String.valueOf(detail)); }
    public static Result inspect(FactorySession session, BlockPos pos, PerformanceRuntime runtime) {
        if (session.pending()) return result("checkpoint_pending", "world changes await recovery");
        if (!session.isRunning()) return result("session_stopped", session.status());
        var batch = session.new Batch(runtime); var node = batch.node(pos);
        if (node == null) return result("unavailable", "machine, neighborhood or journal lease unavailable");
        String kind = batch.kind(pos);
        if (FactorySession.redstoneStopped(batch.world(), pos)) return result("redstone_stopped", "powered stop input");
        if (!FactoryDefense.operational(node)) return result("damaged", "100/100; paid repair required");
        if (!FactoryUtilities.allows(batch, pos)) return result("adjacent_gate_closed", "controller condition or monitored inventory unavailable");
        if (node.data.has(FactorySignalConfig.NAMESPACE)) {
            var config = FactorySignalConfig.get(node, kind);
            if (config.type().equals("gate")) {
                var input = batch.signals().input(batch, pos, config.channel());
                if (!input.known()) return result("signal_pending", batch.signals().diagnostics());
                if (!config.condition().test(input.signals())) return result("signal_gate_closed", config.channel());
            }
        }
        if (!node.conditionItem.isEmpty()) {
            var inventory = batch.inventory(pos.offset(batch.facing(pos).getOpposite()));
            if (inventory == null) return result("inventory_gate_pending", "rear inventory unavailable");
            int count = FactorySession.countObserved(inventory, node.conditionItem);
            if (count >= node.conditionBelow) return result("inventory_gate_closed", count + " >= " + node.conditionBelow);
        }
        var voltage = FactoryVoltage.inspect(batch, pos, node, kind);
        if (voltage != null) return voltage;
        if (FactoryProduction.isCrafter(kind)) return craft(batch, pos, node, kind);
        long remaining = Math.max(0, node.readyAt - FactoryProduction.now(batch));
        if (node.job.equals("transport/held")) {
            if (remaining > 0) return result("carrying", "paid cargo=" + node.cursor + "; travel ticks=" + remaining);
            BlockPos target;
            try { target = FactorySession.position(node.link); } catch (IllegalArgumentException invalid) { return result("delivery_invalid", "saved target is invalid"); }
            if (!batch.world().isChunkLoaded(target)) return result("delivery_unloaded", target.toShortString());
            if (pos.getManhattanDistance(target) > 2) return result("delivery_invalid", "target outside arm reach");
            int movable = batch.previewMove(pos, target, node.cursor, "");
            return result(movable > 0 ? "delivery_ready" : "delivery_blocked", "paid cargo=" + node.cursor + "; transferable=" + movable);
        }
        if (remaining > 0) return result("waiting", "ticks=" + remaining + "; job=" + node.job);
        return result("scheduled", "kind=" + kind + "; job=" + node.job + "; recipe=" + node.recipe
                + "; stored energy=" + node.energy + "; this machine's world action is evaluated during its queue visit");
    }
    private static Result craft(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, String kind) {
        var recipe = FactoryCatalog.recipe(node.recipe).orElse(null);
        if (recipe == null) return result("recipe_missing", node.recipe);
        if (!recipe.machineId().equals("genesis:" + FactoryAdvanced.recipeKind(kind))) return result("recipe_wrong_machine", recipe.machineId());
        if (recipe.requiredTechnology() != null && !batch.technologies().contains(recipe.requiredTechnology()))
            return result("research_missing", recipe.requiredTechnology());
        // Container decanting is a real preparatory operation performed before ingredient checks by production.
        if (node.fluidAmount() <= FactoryNodeState.FLUID_CAPACITY - 1000) for (String fluid : recipe.fluidInputs().keySet()) {
            String filled = fluid.equals("genesis:water") ? "minecraft:water_bucket" : fluid.equals("genesis:crude_oil") ? "genesis:crude_oil_canister" : null;
            if (filled == null) continue;
            String empty = fluid.equals("genesis:water") ? "minecraft:bucket" : "genesis:empty_canister";
            var preview = FactorySession.copy(node.items);
            if (FactorySession.remove(preview, FactoryProduction.INPUT, filled, 1)
                    && FactoryProduction.insertAll(preview, FactoryProduction.OUTPUT, Map.of(empty, 1))) return result("container_ready", filled + " -> 1000 " + fluid);
        }
        var after = FactorySession.copy(node.items);
        for (var input : recipe.inputs().entrySet()) if (!FactorySession.remove(after, FactoryProduction.INPUT, input.getKey(), input.getValue()))
            return result("ingredient_missing", input.getKey() + " needs " + input.getValue() + " ordinary items");
        long amount = node.fluidAmount();
        for (var input : recipe.fluidInputs().entrySet()) {
            if (node.fluids.getOrDefault(input.getKey(), 0) < input.getValue()) return result("fluid_missing", input.getKey() + " needs " + input.getValue());
            amount -= input.getValue();
        }
        for (int output : recipe.fluidOutputs().values()) amount += output;
        if (amount > FactoryNodeState.FLUID_CAPACITY) return result("fluid_output_full", amount + " > " + FactoryNodeState.FLUID_CAPACITY);
        int beacons = 0;
        for (Direction side : Direction.values()) if (batch.kind(pos.offset(side)).equals("beacon")
                && !FactorySession.redstoneStopped(batch.world(), pos.offset(side))) beacons++;
        if (batch.runtime != null && batch.runtime.budget().remaining(TickBudget.Kind.STRUCTURE_NODE) < beacons)
            return result("inspection_pending", "shared budget cannot inspect all adjacent beacon effects");
        var modules = FactoryProduction.modules(batch, pos, node);
        var outputs = FactoryProduction.outputPlan(recipe, node, modules).items();
        if (!FactoryProduction.insertAll(after, FactoryProduction.OUTPUT, outputs)) return result("output_full", outputs);
        int cost = modules.energy(recipe.energy());
        String job = "craft/" + recipe.id() + "/" + modules.signature();
        if (!node.job.equals(job)) return result("job_ready_to_start", "duration=" + modules.ticks(recipe.ticks()) + "; energy on completion=" + cost);
        long remaining = node.readyAt - FactoryProduction.now(batch);
        if (remaining > 0) return result("processing", "ticks=" + remaining + "; energy on completion=" + cost);
        if (cost == 0) return result("ready", "no energy required");
        var power = batch.inspectPower(pos);
        if (!power.complete()) return FactoryVoltage.pending(power);
        return result(power.available() < cost ? "energy_missing" : "ready", "available=" + power.available() + "; required=" + cost + "; output=" + outputs);
    }
}
