package dev.genesis.fabric.factory;

import dev.genesis.core.factory.power.VoltageRules;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceRuntime;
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

/** Session-owned topology discovery. Incomplete observations never authorize an energy transfer. */
public final class FactoryPowerNetwork {
    public static final int MAX_CONDUCTORS = 128;
    public static final int MAX_PENDING = 16;
    public static final int MAX_CACHED = 64;
    public static final int MAX_ALIASES = MAX_CONDUCTORS * MAX_CACHED;
    public static final int POLE_REACH = 6;
    private static final Set<String> SOURCES = Set.of("factory_generator", "steam_engine", "steam_turbine", "solar_panel", "accumulator", "nuclear_reactor");
    private final LinkedHashMap<BlockPos, Search> pending = new LinkedHashMap<>();
    private final LinkedHashMap<BlockPos, Component> cached = new LinkedHashMap<>(16, 0.75F, true);
    private final Map<BlockPos, BlockPos> aliases = new HashMap<>();
    private ServerWorld observedWorld;
    private long observedEpoch;

    /** Null means pending/unloaded/oversized/incompatible; an empty list means no enabled source or an insulating origin. */
    public List<BlockPos> discover(ServerWorld world, BlockPos origin, PerformanceRuntime runtime) {
        long epoch = FactoryRuntime.topologyEpoch(world);
        if (observedWorld != world || observedEpoch != epoch) {
            pending.clear(); cached.clear(); aliases.clear(); observedWorld = world; observedEpoch = epoch;
        }
        // A converter is an isolated two-port device, never a searchable conductor or an alias
        // shared by its two sides. A cable/machine between converters gives each port a real origin.
        if (world.isChunkLoaded(origin) && VoltageRules.isTransformer(FactoryContent.kind(world.getBlockState(origin)))) return List.of();
        Component found = component(origin);
        if (found != null) return enabledSources(world, found);
        if (runtime != null && runtime.budget().remaining(TickBudget.Kind.STRUCTURE_NODE) == 0) return null;
        Search search = pending.get(origin);
        if (search == null) {
            // At most sixteen set lookups: a discovered member resumes its component's existing frontier.
            for (Search candidate : pending.values()) if (candidate.conductors.contains(origin)) { search = candidate; break; }
        }
        if (search == null) {
            if (pending.size() == MAX_PENDING) {
                // An unloaded boundary cannot make all new, independent networks wait for that chunk.
                var suspended = pending.entrySet().iterator();
                while (suspended.hasNext()) if (suspended.next().getValue().suspended) { suspended.remove(); break; }
            }
            if (pending.size() == MAX_PENDING) {
                // Preserve useful work under many callers instead of evicting every partial search.
                advance(world, pending.values().iterator().next(), runtime);
                found = component(origin);
                return found == null ? null : enabledSources(world, found);
            }
            search = new Search(origin.toImmutable()); pending.put(search.origin, search);
        }
        advance(world, search, runtime);
        found = component(origin);
        return found == null ? null : enabledSources(world, found);
    }

    public int pendingCount() { return pending.size(); }
    public int cachedCount() { return cached.size(); }
    public int aliasCount() { return aliases.size(); }
    /** Only a fully observed, compatible component has a usable voltage. */
    public VoltageRules.Tier tier(BlockPos origin) {
        Component found = component(origin);
        if (found == null || found.oversized || found.voltageMismatch || observedWorld == null
                || FactoryRuntime.topologyEpoch(observedWorld) != observedEpoch) return null;
        for (BlockPos pos : found.positions) if (!observedWorld.isChunkLoaded(pos)) return null;
        for (BlockPos pos : found.endpoints) if (!observedWorld.isChunkLoaded(pos)) return null;
        return found.tier;
    }
    public String status(BlockPos origin) {
        Component result = component(origin);
        if (result != null) return result.oversized ? "oversized" : result.voltageMismatch ? "voltage_mismatch" : "complete";
        Search search = pending.get(origin);
        if (search == null) for (Search candidate : pending.values()) if (candidate.conductors.contains(origin)) { search = candidate; break; }
        return search == null ? "not_observed" : search.suspended ? "unloaded" : "pending";
    }

    private Component component(BlockPos pos) {
        BlockPos root = aliases.get(pos);
        return root == null ? null : cached.get(root);
    }

    private void advance(ServerWorld world, Search search, PerformanceRuntime runtime) {
        if (search.suspended) return;
        while (search.pole != null || !search.frontier.isEmpty()) {
            if (search.pole != null) {
                // This cursor is part of the unfinished component: a small budget must not restart the first pole forever.
                while (search.ray < Direction.values().length * POLE_REACH) {
                    int axis = search.ray / POLE_REACH, distance = search.ray % POLE_REACH + 1;
                    BlockPos sample = search.pole.offset(Direction.values()[axis], distance);
                    if (!world.isInBuildLimit(sample)) { search.ray = (axis + 1) * POLE_REACH; continue; }
                    if (!world.isChunkLoaded(sample)) { search.suspended = true; return; }
                    if (runtime != null && !runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) return;
                    if (FactoryContent.kind(world.getBlockState(sample)).equals("power_pole")) {
                        if (search.remotePoles.add(sample)) search.frontier.addLast(new Visit(sample, null));
                        search.ray = (axis + 1) * POLE_REACH;
                    } else search.ray++;
                }
                search.pole = null;
                continue;
            }
            Visit visit = search.frontier.peekFirst();
            BlockPos pos = visit.pos;
            if (!world.isInBuildLimit(pos)) { search.frontier.removeFirst(); continue; }
            if (!world.isChunkLoaded(pos)) { search.suspended = true; return; }
            String kind = FactoryContent.kind(world.getBlockState(pos));
            if (VoltageRules.isTransformer(kind)) {
                // Only its front contributes the buffered output; its rear and sides are insulating.
                // Keep the incoming edge, because a first encounter from its rear must not hide a
                // later front encounter through a different conductor in the same component.
                if (visit.from == null || !pos.offset(world.getBlockState(pos).get(FactoryNodeBlock.FACING)).equals(visit.from)
                        || search.endpoints.contains(pos)) { search.frontier.removeFirst(); continue; }
                if (search.conductors.size() + search.endpoints.size() == MAX_CONDUCTORS) { remember(search, true); return; }
                if (runtime != null && !runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) return;
                search.frontier.removeFirst(); search.endpoints.add(pos); search.sources.add(pos);
                VoltageRules.Tier output = VoltageRules.converter(kind).orElseThrow().output();
                if (search.tier != output) search.voltageMismatch = true;
                continue;
            }
            if (!FactorySession.conducts(kind)) { search.frontier.removeFirst(); continue; }
            if (search.conductors.contains(pos)) { search.frontier.removeFirst(); continue; }
            if (search.conductors.size() + search.endpoints.size() == MAX_CONDUCTORS) { remember(search, true); return; }
            if (runtime != null && !runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) return;
            search.frontier.removeFirst(); search.conductors.add(pos);
            VoltageRules.Tier tier = VoltageRules.conductorTier(kind);
            if (search.tier == null) search.tier = tier;
            else if (search.tier != tier) search.voltageMismatch = true;
            if (SOURCES.contains(kind)) search.sources.add(pos);
            for (Direction direction : Direction.values()) {
                BlockPos neighbor = pos.offset(direction);
                if (!world.isOutOfHeightLimit(neighbor)) search.frontier.addLast(new Visit(neighbor, pos));
            }
            if (kind.equals("power_pole")) { search.pole = pos; search.ray = 0; }
        }
        remember(search, false);
    }

    private void remember(Search search, boolean oversized) {
        pending.remove(search.origin);
        // A nonconducting queried origin also needs a bounded negative result instead of an endless retry.
        var positions = new LinkedHashSet<>(search.conductors);
        if (positions.isEmpty()) positions.add(search.origin);
        // Other origins may have started the same component before their frontiers met. Discard those
        // redundant partial searches once a complete answer (or the strict size failure) is available.
        pending.entrySet().removeIf(entry -> positions.contains(entry.getKey()));
        while (cached.size() >= MAX_CACHED || aliases.size() + positions.size() > MAX_ALIASES) {
            var oldest = cached.entrySet().iterator(); var entry = oldest.next(); oldest.remove();
            for (BlockPos pos : entry.getValue().positions) aliases.remove(pos, entry.getKey());
        }
        Component component = new Component(List.copyOf(positions), List.copyOf(search.endpoints),
                List.copyOf(search.sources), oversized, search.tier, search.voltageMismatch);
        cached.put(search.origin, component);
        for (BlockPos pos : positions) aliases.put(pos, search.origin);
    }

    private List<BlockPos> enabledSources(ServerWorld world, Component component) {
        if (component.oversized || component.voltageMismatch) return null;
        for (BlockPos pos : component.positions) if (!world.isChunkLoaded(pos)) return null;
        for (BlockPos pos : component.endpoints) if (!world.isChunkLoaded(pos)) return null;
        // Topology is cached, redstone is not: switching a generator off must stop output immediately.
        var enabled = new ArrayList<BlockPos>();
        for (BlockPos pos : component.sources) {
            if (!world.isChunkLoaded(pos)) return null;
            if (!FactorySession.redstoneStopped(world, pos)) enabled.add(pos);
        }
        return List.copyOf(enabled);
    }

    private static final class Search {
        final BlockPos origin;
        // At most six directed adjacency visits plus six remote pole links per processed conductor.
        // Directed visits allow one insulating converter to be met from rear and front without aliasing it.
        final ArrayDeque<Visit> frontier = new ArrayDeque<>();
        final Set<BlockPos> remotePoles = new HashSet<>();
        final Set<BlockPos> conductors = new LinkedHashSet<>();
        final Set<BlockPos> endpoints = new LinkedHashSet<>();
        final List<BlockPos> sources = new ArrayList<>();
        BlockPos pole;
        int ray;
        boolean suspended, voltageMismatch;
        VoltageRules.Tier tier;
        Search(BlockPos origin) { this.origin = origin; frontier.add(new Visit(origin, null)); }
    }

    private record Visit(BlockPos pos, BlockPos from) { }
    private record Component(List<BlockPos> positions, List<BlockPos> endpoints, List<BlockPos> sources,
                             boolean oversized, VoltageRules.Tier tier, boolean voltageMismatch) { }
}
