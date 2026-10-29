package dev.genesis.fabric.factory;

import dev.genesis.core.factory.power.VoltageRules;
import net.minecraft.util.math.BlockPos;

import java.util.Set;

/** Directed paid buffer conversion in the existing factory transaction; no independent block ticker. */
public final class FactoryVoltage {
    private FactoryVoltage() { }

    public static boolean isCable(String kind) { return kind.equals("mv_cable") || kind.equals("hv_cable"); }

    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        if (isCable(kind)) return true;
        var converter = VoltageRules.converter(kind).orElse(null);
        if (converter == null) return false;
        var node = batch.node(pos);
        if (node == null || !FactoryDefense.operational(node) || FactorySession.redstoneStopped(batch.world(), pos)
                || node.readyAt > FactoryProduction.now(batch)
                || FactoryNodeState.ENERGY_CAPACITY - node.energy < converter.outputEnergy()) return true;
        BlockPos input = pos.offset(batch.facing(pos).getOpposite());
        if (!FactorySession.conducts(batch.kind(input)) || batch.power(input) == null
                || batch.powerTier(input) != converter.input()) return true;
        // The input and output share the same detached Batch and WAL. Own output can never fund itself.
        if (!batch.transferEnergyExcluding(input, converter.inputEnergy(), Set.of(pos))) return true;
        node.energy = Math.addExact(node.energy, converter.outputEnergy());
        node.readyAt = Math.addExact(FactoryProduction.now(batch), converter.ticks());
        node.job = "voltage/transfer";
        node.completed = Math.addExact(node.completed, 1);
        FactoryStatistics.energy(batch, 0, converter.lossEnergy());
        batch.operation();
        return true;
    }

    /** Same voltage/input/room checks as execution, without changing the observed state. */
    static FactoryInspector.Result inspect(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, String kind) {
        var converter = VoltageRules.converter(kind).orElse(null);
        if (converter == null && !isCable(kind)) return null;
        if (converter == null) {
            var reading = batch.inspectPower(pos);
            if (!reading.complete()) return pending(reading);
            return new FactoryInspector.Result("voltage_network", batch.powerTier(pos) + "; available=" + reading.available());
        }
        if (FactoryNodeState.ENERGY_CAPACITY - node.energy < converter.outputEnergy())
            return new FactoryInspector.Result("transformer_buffer_full", "stored=" + node.energy);
        long remaining = node.readyAt - FactoryProduction.now(batch);
        if (remaining > 0) return new FactoryInspector.Result("transformer_cooling", "ticks=" + remaining);
        BlockPos input = pos.offset(batch.facing(pos).getOpposite());
        if (!FactorySession.conducts(batch.kind(input)))
            return new FactoryInspector.Result("transformer_input_missing", "rear=" + input.toShortString());
        var reading = batch.inspectPower(input);
        if (!reading.complete()) return pending(reading);
        if (batch.powerTier(input) != converter.input())
            return new FactoryInspector.Result("voltage_mismatch", "input requires " + converter.input());
        return new FactoryInspector.Result(reading.available() < converter.inputEnergy() ? "energy_missing" : "transformer_ready",
                converter.input() + " -> " + converter.output() + "; input=" + converter.inputEnergy()
                        + "; output=" + converter.outputEnergy() + "; available=" + reading.available());
    }

    static FactoryInspector.Result pending(FactorySession.Batch.PowerReading reading) {
        return new FactoryInspector.Result(reading.topology().equals("voltage_mismatch") ? "voltage_mismatch" : "power_pending",
                reading.topology());
    }
}
