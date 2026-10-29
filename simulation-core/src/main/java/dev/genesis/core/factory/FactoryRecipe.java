package dev.genesis.core.factory;

import java.util.Map;

/** A complete batch. Container returns are ordinary outputs and must fit with every other output. */
public record FactoryRecipe(String id, String machineId, Map<String, Integer> inputs,
                            Map<String, Integer> outputs, Map<String, Integer> fluidInputs,
                            Map<String, Integer> fluidOutputs, int energy, int ticks, String requiredTechnology) {
    public FactoryRecipe {
        FactoryValidation.id(id);
        FactoryValidation.id(machineId);
        inputs = FactoryValidation.counts(inputs, true, false);
        outputs = FactoryValidation.counts(outputs, true, false);
        fluidInputs = FactoryValidation.counts(fluidInputs, true, false);
        fluidOutputs = FactoryValidation.counts(fluidOutputs, true, false);
        if (inputs.isEmpty() && fluidInputs.isEmpty()) throw new IllegalArgumentException("A recipe needs an input");
        if (outputs.isEmpty() && fluidOutputs.isEmpty()) throw new IllegalArgumentException("A recipe needs an output");
        FactoryValidation.positive(energy, "energy");
        FactoryValidation.positive(ticks, "ticks");
        if (requiredTechnology != null) FactoryValidation.id(requiredTechnology);
        if (inputs.equals(outputs) && fluidInputs.equals(fluidOutputs)) throw new IllegalArgumentException("A recipe must transform its resources");
    }

    public FactoryRecipe(String id, String machineId, Map<String, Integer> inputs, Map<String, Integer> outputs,
                         int energy, int ticks, String requiredTechnology) {
        this(id, machineId, inputs, outputs, Map.of(), Map.of(), energy, ticks, requiredTechnology);
    }
}
