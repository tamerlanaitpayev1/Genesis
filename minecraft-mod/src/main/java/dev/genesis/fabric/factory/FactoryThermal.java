package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.core.factory.thermal.HeatBuffer;
import dev.genesis.core.factory.thermal.ThermalPlanner;
import dev.genesis.core.runtime.TickBudget;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.Map;
import java.util.Set;

/** Paid fictional heat and steam machinery. All writes use the existing factory transaction overlay. */
public final class FactoryThermal {
    public static final int REACTOR_CAPACITY = 128_000, PIPE_CAPACITY = 16_000, EXCHANGER_CAPACITY = 64_000;
    public static final int TRANSFER_INTERVAL = 20, BURN_TICKS = 200, CONVERSION_TICKS = 20;
    private static final String WATER = "genesis:water", STEAM = "genesis:steam";
    private static final String MODULE = "thermal";
    private static final Set<String> KINDS = Set.of("nuclear_reactor", "heat_pipe", "heat_exchanger", "steam_turbine");
    private static final Set<String> FIELDS = Set.of("version", "heat", "transferAt", "port");
    private static final Direction[] PORTS = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST, Direction.UP, Direction.DOWN};

    private FactoryThermal() { }

    /** Called before FactoryProduction, so the former direct-electric reactor never runs as a fallback. */
    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        if (!KINDS.contains(kind)) return false;
        FactoryNodeState node = batch.node(pos);
        if (node == null || FactorySession.redstoneStopped(batch.world(), pos) || !batch.condition(pos, node)) return true;
        if (kind.equals("steam_turbine")) { turbine(batch, node); return true; }
        read(node, capacity(kind)); // Fail closed on malformed or over-capacity persisted module data.
        if (kind.equals("nuclear_reactor")) reactor(batch, node);
        else if (kind.equals("heat_exchanger")) exchanger(batch, node);
        transfer(batch, pos, node, kind);
        return true;
    }

    /** Root module validation calls this on load, including machines that are currently idle. */
    public static void validate(JsonObject module) { decode(module); }

    /** Read-only inspection for commands and integration tests; absence represents a version-one empty buffer. */
    public static int storedHeat(FactoryNodeState node) { return read(node, HeatBuffer.MAX_CAPACITY).heat(); }

    public static int capacity(String kind) {
        return switch (kind) {
            case "nuclear_reactor" -> REACTOR_CAPACITY;
            case "heat_pipe" -> PIPE_CAPACITY;
            case "heat_exchanger" -> EXCHANGER_CAPACITY;
            default -> 0;
        };
    }

    private static void reactor(FactorySession.Batch batch, FactoryNodeState node) {
        if (!batch.technologies().contains(ResearchCatalog.NUCLEAR_PROCESSING)) return;
        State state = read(node, REACTOR_CAPACITY);
        var plan = ThermalPlanner.burn(new HeatBuffer(REACTOR_CAPACITY, state.heat()),
                FactorySession.count(node.items, FactoryProduction.AUX, "genesis:uranium_fuel_cell"),
                FactorySession.count(node.items, FactoryProduction.OUTPUT, "genesis:spent_fuel_cell"), 9 * 64);
        if (plan.isEmpty()) return;
        var after = FactorySession.copy(node.items);
        if (!FactorySession.remove(after, FactoryProduction.AUX, "genesis:uranium_fuel_cell", 1)
                || !FactoryProduction.insertAll(after, FactoryProduction.OUTPUT, Map.of("genesis:spent_fuel_cell", 1))) return;
        // Preserve a version-one reactor's already started deadline and its stored electrical charge.
        if (!FactoryProduction.ready(node, "reactor", BURN_TICKS, FactoryProduction.now(batch))) return;
        node.items = after;
        FactoryStatistics.record(batch, "item", Map.of("genesis:spent_fuel_cell", 1), Map.of("genesis:uranium_fuel_cell", 1));
        write(node, new State(plan.get().after().stored(), state.transferAt(), state.port()));
        FactoryProduction.finished(batch, node, 1);
    }

    private static void exchanger(FactorySession.Batch batch, FactoryNodeState node) {
        State state = read(node, EXCHANGER_CAPACITY);
        int water = node.fluids.getOrDefault(WATER, 0), steam = node.fluids.getOrDefault(STEAM, 0);
        var plan = ThermalPlanner.exchange(new HeatBuffer(EXCHANGER_CAPACITY, state.heat()), water, steam,
                FactoryNodeState.FLUID_CAPACITY, ThermalPlanner.MAX_CONVERSION);
        if (plan.isEmpty() || !FactoryProduction.ready(node, "thermal/exchanger", CONVERSION_TICKS, FactoryProduction.now(batch))) return;
        var exchange = plan.get();
        FactoryProduction.takeFluid(node.fluids, WATER, exchange.converted());
        node.fluids.merge(STEAM, exchange.converted(), Math::addExact);
        FactoryStatistics.record(batch, "fluid", Map.of(STEAM, exchange.converted()), Map.of(WATER, exchange.converted()));
        write(node, new State(exchange.after().stored(), state.transferAt(), state.port()));
        FactoryProduction.finished(batch, node, 0);
    }

    private static void turbine(FactorySession.Batch batch, FactoryNodeState node) {
        var plan = ThermalPlanner.generate(node.fluids.getOrDefault(STEAM, 0), node.energy,
                FactoryNodeState.ENERGY_CAPACITY, ThermalPlanner.MAX_CONVERSION);
        if (plan.isEmpty() || !FactoryProduction.ready(node, "thermal/turbine", CONVERSION_TICKS, FactoryProduction.now(batch))) return;
        FactoryProduction.takeFluid(node.fluids, STEAM, plan.get().consumed());
        FactoryStatistics.energy(batch, plan.get().energyAfter() - node.energy, 0);
        FactoryStatistics.record(batch, "fluid", Map.of(), Map.of(STEAM, plan.get().consumed()));
        node.energy = plan.get().energyAfter();
        FactoryProduction.finished(batch, node, 0);
    }

    /** At most six bounded observations and one conservative edge transfer per participating node/20 ticks. */
    private static void transfer(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, String kind) {
        long now = FactoryProduction.now(batch);
        State origin = read(node, capacity(kind));
        if (origin.transferAt() > now) return;
        for (int offset = 0; offset < PORTS.length; offset++) {
            int port = (origin.port() + offset) % PORTS.length;
            BlockPos otherPos = pos.offset(PORTS[port]);
            if (batch.runtime != null && !batch.runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) return;
            if (!batch.world().isInBuildLimit(otherPos) || !batch.world().isChunkLoaded(otherPos)) continue;
            String otherKind = batch.kind(otherPos); int otherCapacity = capacity(otherKind);
            if (otherCapacity == 0) continue;
            FactoryNodeState other = batch.node(otherPos);
            if (other == null || FactorySession.redstoneStopped(batch.world(), otherPos) || !batch.condition(otherPos, other)) continue;
            State target = read(other, otherCapacity);
            if (target.transferAt() > now) continue;
            HeatBuffer first = new HeatBuffer(capacity(kind), origin.heat()), second = new HeatBuffer(otherCapacity, target.heat());
            var outward = ThermalPlanner.transfer(first, second, ThermalPlanner.MAX_TRANSFER);
            boolean forward = outward.isPresent();
            var plan = forward ? outward : ThermalPlanner.transfer(second, first, ThermalPlanner.MAX_TRANSFER);
            if (plan.isEmpty()) continue;
            int originHeat = forward ? plan.get().sourceAfter().stored() : plan.get().targetAfter().stored();
            int targetHeat = forward ? plan.get().targetAfter().stored() : plan.get().sourceAfter().stored();
            long next = Math.addExact(now, TRANSFER_INTERVAL);
            write(node, new State(originHeat, next, (port + 1) % PORTS.length));
            write(other, new State(targetHeat, next, target.port()));
            batch.operation();
            return;
        }
    }

    private static State read(FactoryNodeState node, int capacity) {
        if (!node.data.has(MODULE)) return new State(0, 0, 0);
        if (!node.data.get(MODULE).isJsonObject()) throw new IllegalArgumentException("Thermal module must be an object");
        State state = decode(node.data.getAsJsonObject(MODULE));
        if (state.heat() > capacity) throw new IllegalArgumentException("Saved heat exceeds this machine's capacity");
        return state;
    }

    private static State decode(JsonObject module) {
        if (module == null || !module.keySet().equals(FIELDS) || FactoryNodeState.integer(module, "version") != 1)
            throw new IllegalArgumentException("Unknown thermal module schema");
        return new State(Math.toIntExact(FactoryNodeState.integer(module, "heat")), FactoryNodeState.integer(module, "transferAt"),
                Math.toIntExact(FactoryNodeState.integer(module, "port")));
    }

    private static void write(FactoryNodeState node, State state) {
        var module = new JsonObject(); module.addProperty("version", 1); module.addProperty("heat", state.heat());
        module.addProperty("transferAt", state.transferAt()); module.addProperty("port", state.port());
        node.data.add(MODULE, module);
    }

    private record State(int heat, long transferAt, int port) {
        private State {
            if (heat < 0 || heat > HeatBuffer.MAX_CAPACITY || transferAt < 0 || port < 0 || port >= PORTS.length)
                throw new IllegalArgumentException("Invalid thermal buffer or transfer state");
        }
    }
}
