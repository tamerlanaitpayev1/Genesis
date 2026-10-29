package dev.genesis.fabric.factory;

import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.FactoryPlanner;
import dev.genesis.core.factory.FactoryRecipe;
import dev.genesis.core.factory.MiningCatalog;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.core.industry.IndustrialRecipes;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Bounded paid machine work. Every mutation targets the batch overlay, never the live inventory. */
public final class FactoryProduction {
    static final int[] INPUT = FactorySession.range(0, 9), OUTPUT = FactorySession.range(9, 18), AUX = FactorySession.range(18, 27);
    private static final Set<String> PRODUCTIVITY = Set.of("iron_plate", "copper_plate", "steel_plate", "gear", "copper_wire",
            "copper_coil", "machine_frame", "circuit", "advanced_circuit", "electric_motor", "plastic", "sulfur", "battery");
    // Registration and diagnostics share the recipe catalog, so an added processor cannot
    // silently appear in the menu while remaining inert in the server queue.
    private static final Set<String> CRAFTERS = FactoryCatalog.all().values().stream()
            .map(FactoryRecipe::machineId).collect(java.util.stream.Collectors.toUnmodifiableSet());

    private FactoryProduction() { }

    static boolean isCrafter(String kind) {
        return CRAFTERS.contains("genesis:" + FactoryAdvanced.recipeKind(kind));
    }

    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        FactoryNodeState node = batch.node(pos);
        if (node == null) return false;
        if (isCrafter(kind)) { craft(batch, pos, node, kind); return true; }
        var drill = MiningCatalog.drill("genesis:" + kind);
        if (drill.isPresent()) { mine(batch, pos, node, drill.get()); return true; }
        switch (kind) {
            case "factory_generator" -> generator(batch, pos, node);
            case "nuclear_reactor" -> nuclear(batch, pos, node);
            case "solar_panel" -> solar(batch, pos, node);
            case "steam_engine" -> steamEngine(batch, pos, node);
            case "accumulator" -> accumulator(batch, pos, node);
            default -> { return FactoryFluidFlow.process(batch, pos, node, kind); }
        }
        return true;
    }

    private static void craft(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, String kind) {
        FactoryRecipe recipe = FactoryCatalog.recipe(node.recipe).orElse(null);
        if (recipe == null || !recipe.machineId().equals("genesis:" + FactoryAdvanced.recipeKind(kind))
                || recipe.requiredTechnology() != null && !batch.technologies().contains(recipe.requiredTechnology())) {
            clearJob(node); return;
        }
        FactoryFluidFlow.fillContainers(batch, node, recipe);
        Modules modules = modules(batch, pos, node);
        int cost = modules.energy(recipe.energy());
        // The pure planner checks all resource quantities before any energy can leave a real source.
        var quantityPlan = FactoryPlanner.planWithFluids(recipe, FactorySession.counts(node.items, INPUT),
                FactorySession.counts(node.items, OUTPUT), 9 * 64, node.fluids, Map.of(), FactoryNodeState.FLUID_CAPACITY,
                recipe.energy(), batch.technologies());
        if (quantityPlan.isEmpty()) return;
        var plan = quantityPlan.get();
        Map<String, Integer> afterFluids = new TreeMap<>(plan.fluidInputAfter());
        for (var fluid : plan.fluidOutputAfter().entrySet()) afterFluids.merge(fluid.getKey(), fluid.getValue(), Math::addExact);
        if (afterFluids.values().stream().mapToLong(Integer::longValue).sum() > FactoryNodeState.FLUID_CAPACITY) return;
        var outputPlan = outputPlan(recipe, node, modules);
        int progress = outputPlan.progress(); Map<String, Integer> outputs = outputPlan.items();
        var afterItems = FactorySession.copy(node.items);
        for (var ingredient : recipe.inputs().entrySet()) if (!FactorySession.remove(afterItems, INPUT, ingredient.getKey(), ingredient.getValue())) return;
        if (!insertAll(afterItems, OUTPUT, outputs)) return;
        String job = "craft/" + recipe.id() + "/" + modules.signature();
        if (!ready(node, job, modules.ticks(recipe.ticks()), now(batch))) return;
        if (!batch.spendEnergy(pos, cost)) return;
        FactoryStatistics.record(batch, "item", outputs, recipe.inputs());
        FactoryStatistics.record(batch, "fluid", recipe.fluidOutputs(), recipe.fluidInputs());
        node.items = afterItems; node.fluids = afterFluids; node.productivityProgress = progress;
        finished(batch, node, modules.efficiency == 0 ? 1 : 0);
    }

    private static void mine(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, MiningCatalog.Drill drill) {
        boolean full = true;
        for (int slot : OUTPUT) {
            ItemStack stack = node.items.get(slot);
            if (stack.isEmpty() || stack.getCount() < Math.min(64, stack.getMaxCount())) { full = false; break; }
        }
        if (full) return;
        Modules modules = modules(batch, pos, node);
        String prefix = "mine/";
        if (!node.job.isEmpty() && !node.job.startsWith(prefix)) clearJob(node);
        if (node.job.startsWith(prefix)) {
            String[] parts = node.job.split("/", -1);
            if (parts.length != 6 || !parts[5].equals(modules.signature())) { clearJob(node); return; }
            BlockPos target;
            try { target = new BlockPos(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3])); }
            catch (NumberFormatException invalid) { clearJob(node); return; }
            if (!inMiningBounds(pos, target, drill)) { clearJob(node); return; }
            if (!observe(batch, target)) return;
            String blockId = Registries.BLOCK.getId(batch.world().getBlockState(target).getBlock()).toString();
            if (!parts[4].equals(blockId) || !safeMineTarget(batch, target)) { clearJob(node); return; }
            var planned = MiningCatalog.plan(drill, blockId, FactorySession.counts(node.items, OUTPUT), 9 * 64, drill.energyPerBlock());
            if (planned.isEmpty()) { clearJob(node); return; }
            var baseDrops = MiningCatalog.ore(blockId).orElseThrow().drops();
            // Explicit recovery productivity: each consumed ore block advances a durable fractional yield.
            int recovery = drill == MiningCatalog.Drill.BURNER ? 0 : modules.productivity
                    + (batch.technologies().contains("genesis:orbital_engineering") ? 1 : 0);
            int progress = node.productivityProgress + recovery;
            var drops = new TreeMap<>(baseDrops);
            if (progress >= 10) baseDrops.forEach((id, quantity) -> drops.merge(id,quantity,Math::addExact));
            if (!node.filter.isEmpty() && !node.filter.equals(blockId) && !drops.containsKey(node.filter)) { clearJob(node); return; }
            boolean uranium = drops.containsKey("genesis:raw_uranium");
            if (uranium && node.fluids.getOrDefault("genesis:sulfuric_acid", 0) < 20) return;
            var afterItems = FactorySession.copy(node.items);
            if (!insertAll(afterItems, OUTPUT, drops) || now(batch) < node.readyAt) return;
            int energy = modules.energy(drill.energyPerBlock());
            FuelPayment fuel = null;
            if (drill == MiningCatalog.Drill.BURNER) {
                fuel = payFuel(node, afterItems, energy);
                if (fuel == null) return;
                afterItems = fuel.items;
            } else if (!batch.spendEnergy(pos, energy)) return;
            // Terrain and output are in the same journal transaction. No loot entities are spawned.
            batch.replace(target, Blocks.AIR.getDefaultState());
            FactoryStatistics.record(batch, "item", drops, Map.of());
            if (uranium) FactoryStatistics.record(batch, "fluid", Map.of(), Map.of("genesis:sulfuric_acid", 20));
            if (fuel != null) recordFuel(batch, node, fuel, energy);
            node.items = afterItems;
            node.productivityProgress = progress % 10;
            if (fuel != null) node.energy = fuel.energy;
            if (uranium) takeFluid(node.fluids, "genesis:sulfuric_acid", 20);
            finished(batch, node, drill == MiningCatalog.Drill.BURNER ? 4 : 1);
            return;
        }
        int side = drill.radius() * 2 + 1;
        int volume = side * side * side;
        int cursor = batch.scanCursor(pos, node) % volume;
        for (int scanned = 0; scanned < drill.maxNodes(); scanned++) {
            int index = cursor;
            BlockPos target = pos.add(index % side - drill.radius(), -1 - index / (side * side), (index / side) % side - drill.radius());
            // An unloaded cell is skipped, never requested from the world. Future bounded scans revisit it.
            if (!observe(batch, target)) {
                if (batch.runtime != null && batch.runtime.budget().remaining(TickBudget.Kind.SCAN_CELL) == 0) return;
                cursor = (index + 1) % volume; batch.scanCursor(pos, node, cursor); continue;
            }
            cursor = (index + 1) % volume; batch.scanCursor(pos, node, cursor);
            if (!safeMineTarget(batch, target)) continue;
            String blockId = Registries.BLOCK.getId(batch.world().getBlockState(target).getBlock()).toString();
            var ore = MiningCatalog.ore(blockId);
            if (ore.isEmpty() || ore.get().minTier() > drill.tier()
                    || !node.filter.isEmpty() && !node.filter.equals(blockId) && !ore.get().drops().containsKey(node.filter)) continue;
            var output = FactorySession.copy(node.items);
            if (!insertAll(output, OUTPUT, ore.get().drops())) continue;
            node.cursor = cursor;
            ready(node, prefix + target.getX() + "/" + target.getY() + "/" + target.getZ() + "/" + blockId + "/" + modules.signature(),
                    modules.ticks(drill.ticks()), now(batch));
            return;
        }
    }

    private static boolean inMiningBounds(BlockPos origin, BlockPos target, MiningCatalog.Drill drill) {
        int depth = origin.getY() - target.getY();
        return Math.abs((long) origin.getX() - target.getX()) <= drill.radius()
                && Math.abs((long) origin.getZ() - target.getZ()) <= drill.radius() && depth >= 1 && depth <= drill.radius() * 2 + 1;
    }

    private static boolean safeMineTarget(FactorySession.Batch batch, BlockPos pos) {
        return !batch.changedBlock(pos) && !WorldMutationProtection.isProtected(batch.world(), pos)
                && !batch.world().getBlockState(pos).hasBlockEntity() && batch.world().getFluidState(pos).isEmpty();
    }

    private static void generator(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        for (int slot : AUX) {
            ItemStack input = node.items.get(slot);
            if (!ordinary(input)) continue;
            var found = IndustrialRecipes.fuel(Registries.ITEM.getId(input.getItem()).toString());
            if (found.isEmpty()) continue;
            var fuel = found.get();
            if (node.energy > FactoryNodeState.ENERGY_CAPACITY - fuel.energy()) return;
            var after = FactorySession.copy(node.items);
            after.get(slot).decrement(1);
            if (fuel.remainder() != null && !insertAll(after, OUTPUT, Map.of(fuel.remainder(), 1))) return;
            if (!ready(node, "fuel/" + Registries.ITEM.getId(input.getItem()), 20, now(batch))) return;
            FactoryStatistics.record(batch, "item", fuel.remainder() == null ? Map.of() : Map.of(fuel.remainder(), 1), Map.of(Registries.ITEM.getId(input.getItem()).toString(), 1));
            FactoryStatistics.energy(batch, fuel.energy(), 0);
            node.items = after; node.energy += fuel.energy(); finished(batch, node, 8); return;
        }
    }

    private static void nuclear(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (!batch.technologies().contains(ResearchCatalog.NUCLEAR_PROCESSING) || node.energy > FactoryNodeState.ENERGY_CAPACITY - 64_000) return;
        var after = FactorySession.copy(node.items);
        if (!FactorySession.remove(after, AUX, "genesis:uranium_fuel_cell", 1)
                || !insertAll(after, OUTPUT, Map.of("genesis:spent_fuel_cell", 1))) return;
        if (!ready(node, "reactor", 200, now(batch))) return;
        node.items = after; node.energy += 64_000; finished(batch, node, 1);
    }

    private static void solar(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (now(batch) < node.readyAt || !observe(batch, pos.up()) || !batch.world().isDay()
                || batch.world().getTopY(Heightmap.Type.MOTION_BLOCKING, pos.getX(), pos.getZ()) > pos.getY() + 1
                || node.energy > FactoryNodeState.ENERGY_CAPACITY - 100) return;
        node.energy += 100; node.readyAt = Math.addExact(now(batch), 20); batch.operation(); FactoryStatistics.energy(batch, 100, 0);
    }

    private static void steamEngine(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (node.fluids.getOrDefault("genesis:steam", 0) < 100 || node.energy > FactoryNodeState.ENERGY_CAPACITY - 600) return;
        if (!ready(node, "steam_engine", 20, now(batch))) return;
        takeFluid(node.fluids, "genesis:steam", 100); node.energy += 600; finished(batch, node, 0);
        FactoryStatistics.record(batch, "fluid", Map.of(), Map.of("genesis:steam", 100)); FactoryStatistics.energy(batch, 600, 0);
    }

    private static void accumulator(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (now(batch) < node.readyAt || node.energy == FactoryNodeState.ENERGY_CAPACITY) return;
        var network = batch.power(pos);
        if (network == null) return;
        int room = Math.min(1_000, FactoryNodeState.ENERGY_CAPACITY - node.energy);
        int charged = 0;
        for (BlockPos source : network) {
            if (source.equals(pos) || batch.kind(source).equals("accumulator")) continue;
            FactoryNodeState other = batch.node(source);
            if (other == null || !FactoryDefense.operational(other)) continue;
            int amount = Math.min(room - charged, other.energy);
            if (amount <= 0) continue;
            other.energy -= amount; charged += amount;
            if (charged == room) break;
        }
        if (charged == 0) return;
        node.energy += charged; node.readyAt = Math.addExact(now(batch), 20); batch.operation();
    }

    /** Fuel is paid only in the caller's detached copy, including any empty canister output. */
    static FuelPayment payFuel(FactoryNodeState original, DefaultedList<ItemStack> after, int cost) {
        int energy = original.energy;
        for (int slot : AUX) {
            if (energy >= cost) break;
            ItemStack item = after.get(slot);
            if (!ordinary(item)) continue;
            var fuel = IndustrialRecipes.fuel(Registries.ITEM.getId(item.getItem()).toString());
            if (fuel.isEmpty()) continue;
            int required = (cost - energy + fuel.get().energy() - 1) / fuel.get().energy();
            int amount = Math.min(required, item.getCount());
            if ((long) energy + (long) amount * fuel.get().energy() > FactoryNodeState.ENERGY_CAPACITY) return null;
            item.decrement(amount);
            if (fuel.get().remainder() != null && !insertAll(after, OUTPUT, Map.of(fuel.get().remainder(), amount))) return null;
            energy += amount * fuel.get().energy();
        }
        return energy >= cost ? new FuelPayment(after, energy - cost) : null;
    }

    static void recordFuel(FactorySession.Batch batch, FactoryNodeState before, FuelPayment after, int spent) {
        var consumed = new TreeMap<String,Integer>(); var produced = new TreeMap<String,Integer>(); long generated = 0;
        var old = FactorySession.counts(before.items, AUX); var next = FactorySession.counts(after.items(), AUX);
        for (var entry : old.entrySet()) {
            int amount = entry.getValue() - next.getOrDefault(entry.getKey(), 0);
            var fuel = IndustrialRecipes.fuel(entry.getKey()); if (amount <= 0 || fuel.isEmpty()) continue;
            consumed.put(entry.getKey(), amount); generated += (long) fuel.get().energy() * amount;
            if (fuel.get().remainder() != null) produced.merge(fuel.get().remainder(), amount, Math::addExact);
        }
        FactoryStatistics.record(batch, "item", produced, consumed); FactoryStatistics.energy(batch, generated, spent);
    }

    static boolean insertAll(DefaultedList<ItemStack> inventory, int[] slots, Map<String, Integer> items) {
        for (var item : items.entrySet()) {
            Identifier id = Identifier.of(item.getKey());
            if (!Registries.ITEM.containsId(id)) return false;
            var example = new ItemStack(Registries.ITEM.get(id));
            if (FactorySession.insert(inventory, slots, example, item.getValue(), 64) != item.getValue()) return false;
        }
        return true;
    }

    static boolean ordinary(ItemStack stack) {
        return !stack.isEmpty() && ItemStack.areItemsAndComponentsEqual(stack, new ItemStack(stack.getItem()));
    }

    static boolean observe(FactorySession.Batch batch, BlockPos pos) {
        return batch.world().isInBuildLimit(pos) && batch.world().isChunkLoaded(pos)
                && (batch.runtime == null || batch.runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL));
    }

    static long now(FactorySession.Batch batch) { return Math.max(0, batch.world().getTime()); }

    static boolean ready(FactoryNodeState node, String job, int ticks, long now) {
        if (!node.job.equals(job)) { node.job = job; node.readyAt = Math.addExact(now, Math.max(1, ticks)); return false; }
        return now >= node.readyAt;
    }

    static void clearJob(FactoryNodeState node) { node.job = ""; node.readyAt = 0; }

    static void finished(FactorySession.Batch batch, FactoryNodeState node, int pollution) {
        clearJob(node); node.completed = Math.addExact(node.completed, 1); batch.operation(); if (pollution > 0) batch.pollution(node, pollution);
    }

    static void takeFluid(Map<String, Integer> fluids, String fluid, int amount) {
        int left = fluids.getOrDefault(fluid, 0) - amount;
        if (left < 0) throw new IllegalArgumentException("Insufficient factory fluid");
        if (left == 0) fluids.remove(fluid); else fluids.put(fluid, left);
    }

    static OutputPlan outputPlan(FactoryRecipe recipe, FactoryNodeState node, Modules modules) {
        int progress = node.productivityProgress; Map<String, Integer> outputs = new TreeMap<>(recipe.outputs());
        if (PRODUCTIVITY.contains(Identifier.of(recipe.id()).getPath()) && !outputs.isEmpty()) {
            progress += modules.productivity;
            if (progress >= 10) { outputs.replaceAll((item, count) -> Math.multiplyExact(count, 2)); progress -= 10; }
        }
        return new OutputPlan(java.util.Collections.unmodifiableMap(outputs), progress);
    }
    record OutputPlan(Map<String, Integer> items, int progress) { }
    static Modules modules(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        var effects = FactoryAdvanced.effects(batch, pos);
        int speed = effects.speed(), efficiency = effects.efficiency(), productivity = 0, left = 4;
        for (int slot : AUX) {
            ItemStack item = node.items.get(slot);
            if (!ordinary(item) || left == 0) continue;
            String id = Registries.ITEM.getId(item.getItem()).toString();
            int count = Math.min(left, item.getCount());
            switch (id) {
                case "genesis:speed_module" -> speed += count;
                case "genesis:efficiency_module" -> efficiency += count;
                case "genesis:productivity_module" -> productivity += count;
                default -> { continue; }
            }
            left -= count;
        }
        return new Modules(speed, efficiency, productivity);
    }

    record Modules(int speed, int efficiency, int productivity) {
        int energy(int base) { return Math.toIntExact(((long) base * Math.max(20, 100 + speed * 25 + productivity * 20 - efficiency * 20) + 99) / 100); }
        int ticks(int base) { return Math.max(1, (base * 100 + 99 + speed * 25) / (100 + speed * 25)); }
        String signature() { return speed + "," + efficiency + "," + productivity; }
    }

    record FuelPayment(DefaultedList<ItemStack> items, int energy) { }
}
