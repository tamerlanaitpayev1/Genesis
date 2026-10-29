package dev.genesis.fabric.factory;

import dev.genesis.core.factory.circuit.CircuitLogic;
import dev.genesis.core.factory.circuit.CircuitLogic.Signals;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Session-owned circuit topology. All values read original batch snapshots and commit through its WAL. */
public final class FactorySignals {
    public static final int MAX_WIRES = 128, MAX_ENDPOINTS = 32, MAX_PENDING = 16, MAX_CACHED = 64, MAX_ALIASES = 8192;
    private static final Set<String> SOURCES = Set.of("constant_combinator", "arithmetic_combinator", "decider_combinator", "signal_reader");
    private final LinkedHashMap<Key, Search> pending = new LinkedHashMap<>();
    private final LinkedHashMap<Key, Component> cached = new LinkedHashMap<>(16, .75F, true);
    private final Map<Key, Key> aliases = new HashMap<>();
    private ServerWorld observedWorld;
    private long observedEpoch;
    private String lastUnavailable = "not sampled";

    public record Input(boolean known, Signals signals) {
        public static Input unknown() { return new Input(false, Signals.empty()); }
    }
    public FactorySignals() { }
    public static boolean isSignalBlock(String kind) { return kind.equals("signal_wire") || SOURCES.contains(kind); }

    /** Called for an already budgeted queue visit. Does not reset or bypass the shared budget. */
    public boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        if (!isSignalBlock(kind)) return false;
        if (kind.equals("signal_wire")) return true;
        FactoryNodeState node = batch.node(pos);
        if (node == null) return true;
        FactorySignalConfig config = FactorySignalConfig.get(node, kind);
        if (!FactorySignalConfig.matchesKind(kind, config.type())) return true;
        Input input;
        try {
            input = switch (config.type()) {
                case "constant" -> new Input(true, config.evaluate(Signals.empty()));
                case "reader" -> readMachine(batch, pos.offset(batch.facing(pos).getOpposite()), config.readerMode());
                default -> {
                    Input previous = input(batch, pos, config.channel());
                    yield previous.known ? new Input(true, config.evaluate(previous.signals)) : Input.unknown();
                }
            };
        } catch (IllegalArgumentException | ArithmeticException error) {
            lastUnavailable = "signal capacity or invalid source"; input = Input.unknown();
        }
        // Preserve the last value for diagnosis, but never let downstream gates use it while unknown.
        FactorySignalConfig.put(node, config.withOutput(input.known ? input.signals : config.output(), input.known));
        return true;
    }

    public boolean allows(FactorySession.Batch batch, BlockPos pos) {
        FactoryNodeState current = batch.node(pos);
        if (current == null) return false;
        if (!current.data.has(FactorySignalConfig.NAMESPACE)) return true;
        FactoryNodeState original = batch.originalNode(pos);
        if (original == null) return false;
        if (!original.data.has(FactorySignalConfig.NAMESPACE)) return true;
        FactorySignalConfig config = FactorySignalConfig.get(original, batch.kind(pos));
        if (!config.type().equals("gate")) return true;
        Input input = input(batch, pos, config.channel());
        return input.known && config.condition().test(input.signals);
    }

    public Input input(FactorySession.Batch batch, BlockPos consumer, String channel) {
        return atWire(batch, consumer.offset(batch.facing(consumer).getOpposite()), channel);
    }
    public Input atWire(FactorySession.Batch batch, BlockPos origin, String channel) {
        if (!Set.of("red", "green").contains(channel)) throw new IllegalArgumentException("Unknown circuit channel");
        Component component = discover(batch.world(), origin, channel, batch.runtime);
        if (component == null || component.failed) return Input.unknown();
        if (!availableWires(batch.world(), component)) return unavailable("wire unavailable or awaiting checkpoint");
        var outputs = new ArrayList<Signals>();
        for (BlockPos pos : component.sources) {
            if (!FactorySession.neighborhoodLoaded(batch.world(), pos)) return unavailable("source neighborhood unloaded");
            if (WorldMutationProtection.isProtected(batch.world(), pos) || LiveInventoryProtection.isProtected(batch.world(), pos))
                return unavailable("source awaits checkpoint");
            FactoryNodeState original = batch.originalNode(pos);
            if (original == null) return unavailable("source snapshot unavailable");
            FactorySignalConfig config = FactorySignalConfig.get(original, batch.kind(pos));
            if (!config.channel().equals(channel) || !FactorySignalConfig.matchesKind(batch.kind(pos), config.type()))
                return unavailable("source configuration changed");
            if (!FactoryDefense.operational(original) || FactorySession.redstoneStopped(batch.world(), pos)) continue;
            if (config.type().equals("reader") && !FactorySession.neighborhoodLoaded(batch.world(), pos.offset(batch.facing(pos).getOpposite())))
                return unavailable("reader target unloaded");
            if (!config.known()) {
                // Repairing a feedback loop must not deadlock on its own invalid previous frame.
                // A confirmed complete upstream graph restarts unknown combinators from zero, never stale cargo.
                if (!restartable(batch, pos, config, new HashSet<>())) return unavailable("source has no confirmed previous frame");
                outputs.add(Signals.empty());
            } else outputs.add(config.output());
        }
        try { return new Input(true, CircuitLogic.combine(outputs)); }
        catch (IllegalArgumentException error) { return unavailable("network exceeds 32 signal channels"); }
    }

    private Input readMachine(FactorySession.Batch batch, BlockPos target, String mode) {
        if (!FactorySession.neighborhoodLoaded(batch.world(), target)) return unavailable("reader target unloaded");
        FactoryNodeState machine = batch.originalNode(target);
        var values = new TreeMap<String, Integer>();
        if (mode.equals("items") || mode.equals("all")) {
            var inventory = batch.originalInventory(target);
            if (inventory == null) return unavailable("reader inventory unavailable");
            for (var stack : inventory) if (!stack.isEmpty())
                values.merge("item:" + Registries.ITEM.getId(stack.getItem()), stack.getCount(), (a, b) -> a + b);
        }
        if (mode.equals("fluids") || mode.equals("all")) {
            if (machine == null) return unavailable("reader fluid storage unavailable");
            machine.fluids.forEach((fluid, amount) -> values.put("fluid:" + fluid, amount));
        }
        if (mode.equals("energy") || mode.equals("all")) {
            if (machine == null) return unavailable("reader energy storage unavailable");
            if (machine.energy != 0) values.put("energy:genesis:energy", Math.toIntExact(machine.energy));
        }
        return new Input(true, new Signals(values));
    }
    private Input unavailable(String reason) { lastUnavailable = reason; return Input.unknown(); }
    private boolean restartable(FactorySession.Batch batch, BlockPos pos, FactorySignalConfig config, Set<BlockPos> visited) {
        if (config.type().equals("reader")) return false;
        if (config.type().equals("constant")) return true;
        if (visited.contains(pos)) return true;
        if (visited.size() >= MAX_ENDPOINTS) return false;
        visited.add(pos);
        Component input = discover(batch.world(), pos.offset(batch.facing(pos).getOpposite()), config.channel(), batch.runtime);
        if (input == null || input.failed || !availableWires(batch.world(), input)) return false;
        var values = new ArrayList<Signals>();
        for (BlockPos source : input.sources) {
            if (!FactorySession.neighborhoodLoaded(batch.world(), source)
                    || WorldMutationProtection.isProtected(batch.world(), source) || LiveInventoryProtection.isProtected(batch.world(), source)) return false;
            FactoryNodeState original = batch.originalNode(source); if (original == null) return false;
            FactorySignalConfig upstream = FactorySignalConfig.get(original, batch.kind(source));
            if (!upstream.channel().equals(config.channel())) return false;
            if (!FactoryDefense.operational(original) || FactorySession.redstoneStopped(batch.world(), source)) continue;
            if (upstream.type().equals("reader") && !FactorySession.neighborhoodLoaded(batch.world(), source.offset(batch.facing(source).getOpposite()))) return false;
            if (!upstream.known() && !restartable(batch, source, upstream, visited)) return false;
            values.add(upstream.known() ? upstream.output() : Signals.empty());
        }
        try { CircuitLogic.combine(values); return true; } catch (IllegalArgumentException error) { return false; }
    }
    private static boolean availableWires(ServerWorld world, Component component) {
        for (BlockPos pos : component.positions) if (!world.isChunkLoaded(pos)
                || WorldMutationProtection.isProtected(world, pos) || LiveInventoryProtection.isProtected(world, pos)) return false;
        return true;
    }
    public String diagnostics() { return "circuit pending=" + pending.size() + "/16; cached=" + cached.size()
            + "/64; aliases=" + aliases.size() + "/8192; lastUnavailable=" + lastUnavailable; }
    public int pendingCount() { return pending.size(); }
    public int cachedCount() { return cached.size(); }
    public int aliasCount() { return aliases.size(); }

    private Component discover(ServerWorld world, BlockPos origin, String channel, PerformanceRuntime runtime) {
        long epoch = FactoryRuntime.topologyEpoch(world);
        if (observedWorld != world || observedEpoch != epoch) {
            pending.clear(); cached.clear(); aliases.clear(); observedWorld = world; observedEpoch = epoch;
        }
        Key key = new Key(origin.toImmutable(), channel); Component found = component(key);
        if (found != null) return found;
        if (runtime == null) { lastUnavailable = "no scheduled circuit budget"; return null; }
        if (runtime.budget().remaining(TickBudget.Kind.STRUCTURE_NODE) == 0) return null;
        Search search = pending.get(key);
        if (search == null) for (Search candidate : pending.values())
            if (candidate.origin.channel.equals(channel) && candidate.wires.contains(origin)) { search = candidate; break; }
        if (search == null) {
            if (pending.size() == MAX_PENDING) {
                var iterator = pending.entrySet().iterator();
                while (iterator.hasNext()) if (iterator.next().getValue().suspended) { iterator.remove(); break; }
            }
            if (pending.size() == MAX_PENDING) {
                advance(world, pending.values().iterator().next(), runtime); return component(key);
            }
            search = new Search(key); pending.put(key, search);
        }
        advance(world, search, runtime); return component(key);
    }
    private Component component(Key key) { Key root = aliases.get(key); return root == null ? null : cached.get(root); }
    private void advance(ServerWorld world, Search search, PerformanceRuntime runtime) {
        if (search.suspended) return;
        while (!search.frontier.isEmpty()) {
            BlockPos pos = search.frontier.peekFirst();
            if (!world.isInBuildLimit(pos)) { search.frontier.removeFirst(); continue; }
            if (!world.isChunkLoaded(pos)) { search.suspended = true; lastUnavailable = "wire boundary unloaded"; return; }
            if (WorldMutationProtection.isProtected(world, pos) || LiveInventoryProtection.isProtected(world, pos)) return;
            if (!runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) return;
            search.frontier.removeFirst();
            String kind = FactoryContent.kind(world.getBlockState(pos));
            if (kind.equals("signal_wire")) {
                if (!(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity)) { search.suspended = true; return; }
                FactorySignalConfig config = FactorySignalConfig.get(entity.snapshot(), kind);
                if (!config.type().equals("wire") || !config.channel().equals(search.origin.channel)) continue;
                if (search.wires.size() == MAX_WIRES) { lastUnavailable = "network exceeds 128 wires"; remember(search, true); return; }
                search.wires.add(pos);
                for (Direction direction : Direction.values()) {
                    BlockPos neighbor = pos.offset(direction);
                    if (search.observed.add(neighbor)) search.frontier.addLast(neighbor);
                }
            } else if (SOURCES.contains(kind)) {
                // A combinator never joins its input and output networks. Only its facing-side wire receives output.
                search.candidates.put(pos, pos.offset(world.getBlockState(pos).get(FactoryNodeBlock.FACING)));
            }
        }
        for (var entry : search.candidates.entrySet()) if (search.wires.contains(entry.getValue())) {
            if (!(world.getBlockEntity(entry.getKey()) instanceof FactoryNodeEntity source)) { remember(search, true); return; }
            var config = FactorySignalConfig.get(source.snapshot(), FactoryContent.kind(source.getCachedState()));
            if (!config.channel().equals(search.origin.channel)) continue;
            if (search.sources.size() == MAX_ENDPOINTS) { lastUnavailable = "network exceeds 32 endpoints"; remember(search, true); return; }
            search.sources.add(entry.getKey());
        }
        remember(search, search.wires.isEmpty());
    }
    private void remember(Search search, boolean failed) {
        pending.remove(search.origin);
        var positions = new LinkedHashSet<>(search.wires);
        if (positions.isEmpty()) positions.add(search.origin.pos);
        pending.entrySet().removeIf(entry -> entry.getKey().channel.equals(search.origin.channel) && positions.contains(entry.getKey().pos));
        while (cached.size() >= MAX_CACHED || aliases.size() + positions.size() > MAX_ALIASES) {
            var oldest = cached.entrySet().iterator(); var entry = oldest.next(); oldest.remove();
            for (BlockPos pos : entry.getValue().positions) aliases.remove(new Key(pos, entry.getKey().channel), entry.getKey());
        }
        Component component = new Component(List.copyOf(positions), List.copyOf(search.sources), failed);
        cached.put(search.origin, component);
        for (BlockPos pos : positions) aliases.put(new Key(pos, search.origin.channel), search.origin);
    }
    private record Key(BlockPos pos, String channel) { }
    private record Component(List<BlockPos> positions, List<BlockPos> sources, boolean failed) { }
    private static final class Search {
        final Key origin;
        final ArrayDeque<BlockPos> frontier = new ArrayDeque<>();
        final Set<BlockPos> observed = new HashSet<>(), wires = new LinkedHashSet<>();
        final Map<BlockPos, BlockPos> candidates = new LinkedHashMap<>();
        final List<BlockPos> sources = new ArrayList<>();
        boolean suspended;
        Search(Key origin) { this.origin = origin; frontier.add(origin.pos); observed.add(origin.pos); }
    }
}
