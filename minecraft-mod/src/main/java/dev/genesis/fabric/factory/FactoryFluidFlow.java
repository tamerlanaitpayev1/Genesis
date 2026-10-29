package dev.genesis.fabric.factory;

import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.FactoryRecipe;
import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Local pressure transfers; one transaction edge per node per twenty ticks, without a world-wide pipe scan. */
final class FactoryFluidFlow {
    private static final Set<String> TRANSPORT = Set.of("pipe", "underground_pipe", "fluid_tank", "fluid_pump", "offshore_pump");

    private FactoryFluidFlow() { }

    static boolean process(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, String kind) {
        return switch (kind) {
            case "pipe", "fluid_tank" -> { passive(batch, pos, node); yield true; }
            case "underground_pipe" -> { underground(batch, pos, node); yield true; }
            case "fluid_filler", "fluid_emptier" -> { FactoryFluidContainers.process(batch, pos, node, kind.equals("fluid_filler")); yield true; }
            case "fluid_pump" -> { pump(batch, pos, node); yield true; }
            case "offshore_pump" -> { offshore(batch, pos, node); yield true; }
            case "boiler" -> { boiler(batch, pos, node); yield true; }
            default -> false;
        };
    }

    /** Filled containers are explicit input items and their empties must fit before any liquid is admitted. */
    static void fillContainers(FactorySession.Batch batch, FactoryNodeState node, FactoryRecipe recipe) {
        for (String fluid : recipe.fluidInputs().keySet()) {
            String filled, empty;
            if (fluid.equals("genesis:crude_oil")) { filled = "genesis:crude_oil_canister"; empty = "genesis:empty_canister"; }
            else if (fluid.equals("genesis:water")) { filled = "minecraft:water_bucket"; empty = "minecraft:bucket"; }
            else continue;
            if (node.fluidAmount() > FactoryNodeState.FLUID_CAPACITY - 1_000) continue;
            var after = FactorySession.copy(node.items);
            if (!FactorySession.remove(after, FactoryProduction.INPUT, filled, 1)
                    || !FactoryProduction.insertAll(after, FactoryProduction.OUTPUT, Map.of(empty, 1))) continue;
            FactoryStatistics.record(batch, "item", Map.of(empty, 1), Map.of(filled, 1));
            FactoryStatistics.record(batch, "fluid", Map.of(fluid, 1000), Map.of());
            node.items = after; node.fluids.merge(fluid, 1_000, Math::addExact); batch.operation(); return;
        }
    }

    private static void passive(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        long now = FactoryProduction.now(batch);
        if (node.readyAt > now || node.fluids.size() > 1) return;
        Direction[] directions = ordered(batch.facing(pos), node.turn);
        for (Direction direction : directions) {
            BlockPos otherPos = pos.offset(direction);
            if (!FactoryProduction.observe(batch, otherPos)) continue;
            String kind = batch.kind(otherPos);
            FactoryNodeState other = batch.node(otherPos);
            if (other == null || !portsAllow(batch, otherPos, pos, kind) || transportWaiting(other, kind, now)) continue;
            if (transfer(batch, pos, node, otherPos, other, 100, false, false)
                    || transfer(batch, otherPos, other, pos, node, 100, false, false)) {
                node.turn = (node.turn + 1) % 4; return;
            }
        }
    }

    private static void underground(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (node.readyAt > FactoryProduction.now(batch) || node.fluids.size() > 1) return;
        Direction facing = batch.facing(pos);
        for (int distance = 2; distance <= 8; distance++) {
            BlockPos candidate = pos.offset(facing, distance);
            if (!FactoryProduction.observe(batch, candidate)) return;
            if (!batch.kind(candidate).equals("underground_pipe") || batch.facing(candidate) != facing) continue;
            var other = batch.node(candidate);
            if (other != null && !transportWaiting(other, "underground_pipe", FactoryProduction.now(batch)))
                transfer(batch, pos, node, candidate, other, 400, true, false);
            return;
        }
        passive(batch, pos, node);
    }

    private static void pump(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (node.readyAt > FactoryProduction.now(batch) || node.fluids.size() > 1) return;
        Direction facing = batch.facing(pos);
        BlockPos front = pos.offset(facing), back = pos.offset(facing.getOpposite());
        if (!node.fluids.isEmpty()) {
            if (!FactoryProduction.observe(batch, front)) return;
            var target = batch.node(front);
            if (target != null && portsAllow(batch, front, pos, batch.kind(front))) transfer(batch, pos, node, front, target, 400, true, true);
            return;
        }
        if (!FactoryProduction.observe(batch, back)) return;
        var source = batch.node(back);
        if (source != null && portsAllow(batch, back, pos, batch.kind(back))
                && !transportWaiting(source, batch.kind(back), FactoryProduction.now(batch))) {
            transfer(batch, back, source, pos, node, 400, true, true); return;
        }
        // The pump can consume an existing finite oil block. AIR cannot be pumped a second time.
        for (BlockPos deposit : new BlockPos[]{back, pos.down()}) {
            if (!FactoryProduction.observe(batch, deposit) || batch.changedBlock(deposit)
                    || WorldMutationProtection.isProtected(batch.world(), deposit)
                    || !(batch.world().getBlockState(deposit).isOf(IndustryContent.OIL_DEPOSIT) || batch.world().getBlockState(deposit).isOf(IndustryContent.OIL_RESERVOIR))
                    || !node.filter.isEmpty() && !node.filter.equals("genesis:crude_oil")) continue;
            var depositState = batch.world().getBlockState(deposit);
            boolean pressurized = depositState.isOf(IndustryContent.OIL_RESERVOIR);
            int yield = pressurized ? dev.genesis.fabric.industry.OilReservoirBlock.yield(depositState) : 1000;
            if (node.fluidAmount() > FactoryNodeState.FLUID_CAPACITY - yield) return;
            if (!FactoryProduction.ready(node, "oil/" + deposit.getX() + "/" + deposit.getY() + "/" + deposit.getZ(), 40, FactoryProduction.now(batch))) return;
            if (!batch.spendEnergy(pos, 400)) return;
            int pressure = pressurized ? depositState.get(dev.genesis.fabric.industry.OilReservoirBlock.PRESSURE) : 1;
            batch.replace(deposit, pressure == 1 ? Blocks.AIR.getDefaultState() : depositState.with(dev.genesis.fabric.industry.OilReservoirBlock.PRESSURE, pressure - 1));
            node.fluids.merge("genesis:crude_oil", yield, Math::addExact);
            FactoryStatistics.record(batch, "fluid", Map.of("genesis:crude_oil", yield), Map.of());
            FactoryProduction.finished(batch, node, 1); node.readyAt = Math.addExact(FactoryProduction.now(batch), 20); return;
        }
    }

    private static void offshore(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (node.readyAt > FactoryProduction.now(batch) || node.fluids.size() > 1
                || !node.fluids.isEmpty() && !node.fluids.containsKey("genesis:water")
                || !node.filter.isEmpty() && !node.filter.equals("genesis:water")) return;
        boolean water = false;
        for (BlockPos source : new BlockPos[]{pos.down(), pos.offset(batch.facing(pos).getOpposite())}) {
            if (!FactoryProduction.observe(batch, source)) continue;
            if (batch.world().getBlockState(source).isOf(Blocks.WATER) && batch.world().getFluidState(source).isStill()) { water = true; break; }
        }
        boolean changed = false;
        if (water && node.fluidAmount() <= FactoryNodeState.FLUID_CAPACITY - 100) {
            // A real vanilla source is explicitly a renewable intake point; no remote water is assumed.
            node.fluids.merge("genesis:water", 100, Math::addExact); batch.operation();
            FactoryStatistics.record(batch, "fluid", Map.of("genesis:water", 100), Map.of());
            changed = true;
        }
        BlockPos front = pos.offset(batch.facing(pos));
        if (FactoryProduction.observe(batch, front)) {
            var target = batch.node(front);
            if (target != null) changed |= transfer(batch, pos, node, front, target, 100, true, false);
        }
        if (changed) node.readyAt = Math.addExact(FactoryProduction.now(batch), 20);
    }

    private static void boiler(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (node.fluids.getOrDefault("genesis:water", 0) < 100) return;
        if (!FactoryProduction.ready(node, "boiler", 20, FactoryProduction.now(batch))) return;
        var fuel = FactoryProduction.payFuel(node, FactorySession.copy(node.items), 400);
        if (fuel == null) return;
        var fluids = new TreeMap<>(node.fluids);
        FactoryProduction.takeFluid(fluids, "genesis:water", 100); fluids.merge("genesis:steam", 100, Math::addExact);
        FactoryProduction.recordFuel(batch, node, fuel, 400);
        FactoryStatistics.record(batch, "fluid", Map.of("genesis:steam", 100), Map.of("genesis:water", 100));
        node.items = fuel.items(); node.energy = fuel.energy(); node.fluids = fluids;
        FactoryProduction.finished(batch, node, 4);
    }

    private static boolean transfer(FactorySession.Batch batch, BlockPos fromPos, FactoryNodeState from,
                                    BlockPos toPos, FactoryNodeState to, int maximum, boolean pumped, boolean paid) {
        String fromKind = batch.kind(fromPos), toKind = batch.kind(toPos);
        if (from.fluids.isEmpty() || !portsAllow(batch, fromPos, toPos, fromKind) || !portsAllow(batch, toPos, fromPos, toKind)) return false;
        if (fromKind.equals("fluid_pump") && !toPos.equals(fromPos.offset(batch.facing(fromPos)))
                || toKind.equals("fluid_pump") && !fromPos.equals(toPos.offset(batch.facing(toPos).getOpposite()))) return false;
        if (fromKind.equals("fluid_pump") && (FactorySession.redstoneStopped(batch.world(), fromPos) || !batch.condition(fromPos, from))
                || toKind.equals("fluid_pump") && (FactorySession.redstoneStopped(batch.world(), toPos) || !batch.condition(toPos, to))) return false;
        if (TRANSPORT.contains(fromKind) && from.fluids.size() > 1 || TRANSPORT.contains(toKind) && to.fluids.size() > 1) return false;
        for (var entry : new TreeMap<>(from.fluids).entrySet()) {
            String fluid = entry.getKey();
            if (!canExtract(fromKind, from, fluid) || !canReceive(toKind, to, fluid)) continue;
            int pressure = entry.getValue() - to.fluids.getOrDefault(fluid, 0);
            int amount = Math.min(maximum, Math.min(entry.getValue(), FactoryNodeState.FLUID_CAPACITY - to.fluidAmount()));
            if (!pumped) amount = Math.min(amount, pressure / 2);
            if (amount <= 0) continue;
            BlockPos pump = fromKind.equals("fluid_pump") ? fromPos : toPos;
            if ((paid || fromKind.equals("fluid_pump") || toKind.equals("fluid_pump")) && !batch.spendEnergy(pump, 20)) return false;
            FactoryProduction.takeFluid(from.fluids, fluid, amount); to.fluids.merge(fluid, amount, Math::addExact);
            long next = Math.addExact(FactoryProduction.now(batch), 20);
            if (TRANSPORT.contains(fromKind)) from.readyAt = next;
            if (TRANSPORT.contains(toKind)) to.readyAt = next;
            batch.operation(); return true;
        }
        return false;
    }

    private static boolean canReceive(String kind, FactoryNodeState node, String fluid) {
        if (TRANSPORT.contains(kind) && !node.filter.isEmpty() && !node.filter.equals(fluid)) return false;
        if (TRANSPORT.contains(kind)) return !kind.equals("offshore_pump") && (node.fluids.isEmpty() || node.fluids.containsKey(fluid));
        if (kind.equals("boiler") || kind.equals("heat_exchanger")) return fluid.equals("genesis:water");
        if (kind.equals("steam_engine") || kind.equals("steam_turbine")) return fluid.equals("genesis:steam");
        if (kind.equals("flamethrower_turret")) return fluid.equals("genesis:light_oil") || fluid.equals("genesis:heavy_oil");
        if (kind.equals("fluid_filler")) return FactoryFluidContainers.canReceive(node, fluid);
        if (kind.equals("electric_drill") || kind.equals("quarry")) return fluid.equals("genesis:sulfuric_acid");
        var recipe = FactoryCatalog.recipe(node.recipe);
        return recipe.isPresent() && recipe.get().machineId().equals("genesis:" + FactoryAdvanced.recipeKind(kind)) && recipe.get().fluidInputs().containsKey(fluid);
    }

    private static boolean canExtract(String kind, FactoryNodeState node, String fluid) {
        if (kind.equals("flamethrower_turret")) return false;
        if (TRANSPORT.contains(kind) && !node.filter.isEmpty() && !node.filter.equals(fluid)) return false;
        if (TRANSPORT.contains(kind)) return true;
        if (kind.equals("boiler") || kind.equals("heat_exchanger")) return fluid.equals("genesis:steam");
        if (kind.equals("fluid_emptier")) return FactoryFluidContainers.canReceive(node, fluid);
        var recipe = FactoryCatalog.recipe(node.recipe);
        return recipe.isPresent() && recipe.get().machineId().equals("genesis:" + FactoryAdvanced.recipeKind(kind)) && recipe.get().fluidOutputs().containsKey(fluid);
    }

    private static boolean portsAllow(FactorySession.Batch batch, BlockPos node, BlockPos other, String kind) {
        if (!kind.equals("fluid_pump") && !kind.equals("offshore_pump")) return true;
        Direction facing = batch.facing(node);
        return other.equals(node.offset(facing)) || kind.equals("fluid_pump") && other.equals(node.offset(facing.getOpposite()));
    }

    private static boolean transportWaiting(FactoryNodeState node, String kind, long now) {
        return TRANSPORT.contains(kind) && node.readyAt > now;
    }

    private static Direction[] ordered(Direction facing, int turn) {
        Direction first = facing;
        for (int i = 0; i < turn; i++) first = first.rotateYClockwise();
        return new Direction[]{first, first.rotateYClockwise(), first.getOpposite(), first.rotateYCounterclockwise(), Direction.UP, Direction.DOWN};
    }
}
