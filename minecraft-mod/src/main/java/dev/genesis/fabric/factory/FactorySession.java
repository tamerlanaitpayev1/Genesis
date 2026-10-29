package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.core.factory.transport.BeltLanes;
import dev.genesis.fabric.live.CheckedWorldFlush;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Shared exact-item/fluid/energy ledger for an entire bounded factory batch. No background world access. */
public final class FactorySession implements AutoCloseable {
    public static final int MAX_NODES = 4096;
    private final ServerWorld world;
    private final WorldTransactionStore store;
    private final String owner;
    private final ArrayDeque<BlockPos> queue = new ArrayDeque<>();
    private final Set<BlockPos> members = new LinkedHashSet<>(), frozen = new HashSet<>();
    private final Access access = new Access();
    private final FactoryPowerNetwork powerNetwork = new FactoryPowerNetwork();
    private final FactorySignals signals = new FactorySignals();
    private final Map<BlockPos, ScanCursor> scanCursors = new HashMap<>();
    private JsonObject state;
    private String failure;
    private Map<String, Integer> pollutionView = Map.of();
    private long pollutionIndexBuilds;
    private boolean closed;
    private long rejected;
    public static FactorySession open(ServerWorld world, Path path) throws IOException {
        return new FactorySession(world, Files.exists(path) ? WorldTransactionStore.open(path)
                : WorldTransactionStore.create(path, empty(world)), path);
    }
    private FactorySession(ServerWorld world, WorldTransactionStore store, Path path) throws IOException {
        this.world = world; this.store = store; owner = path.toAbsolutePath().normalize().toString();
        state = store.state(); validateState(state); rebuildPollutionView();
        if (store.pending().size() > 512) throw new IOException("Factory pending batch is too large");
        try (var permit = WorldMutationProtection.permit(owner)) {
            for (var change : store.pending()) {
                BlockPos pos = position(change.key());
                if (!world.isInBuildLimit(pos) || WorldMutationProtection.isBlocked(world, pos)) throw new IOException("Factory recovery position is unavailable");
                for (String value : change.allowedValues()) validateValue(change.key(), value);
                if (LiveInventoryProtection.isBound(world, pos)) {
                    if (!WorldMutationProtection.isProtected(world, pos) || !LiveInventoryProtection.isFrozen(world, pos))
                        throw new IOException("Factory recovery inventory belongs to another system");
                    frozen.add(pos);
                }
            }
        }
        for (var change : store.pending()) lock(change.key());
    }
    public void track(BlockPos pos) {
        if (members.contains(pos)) return;
        if (members.size() >= MAX_NODES) { rejected++; return; }
        members.add(pos.toImmutable()); queue.addLast(pos.toImmutable());
    }
    public int queued() { return members.size(); }
    public void unload(net.minecraft.util.math.ChunkPos chunk) {
        members.removeIf(pos -> new net.minecraft.util.math.ChunkPos(pos).equals(chunk));
        queue.removeIf(pos -> new net.minecraft.util.math.ChunkPos(pos).equals(chunk));
        scanCursors.keySet().removeIf(pos -> new net.minecraft.util.math.ChunkPos(pos).equals(chunk));
    }
    public boolean pending() { return !store.pending().isEmpty(); }
    public boolean isRunning() { return failure == null && !state.get("paused").getAsBoolean() && !pending(); }
    /**
     * Local, committed observation. A missing tile in a healthy existing session is known clean;
     * pending recovery, failure, closure and unloaded chunks are unknown. Pausing production does
     * not erase pollution already present. This never creates a batch, copies the ledger or loads a chunk.
     */
    public OptionalInt pollutionAt(BlockPos pos) {
        Objects.requireNonNull(pos);
        if (closed || failure != null || pending() || !world.isInBuildLimit(pos) || !world.isChunkLoaded(pos))
            return OptionalInt.empty();
        String key = Math.floorDiv(pos.getX(), 16) + "," + Math.floorDiv(pos.getZ(), 16);
        return OptionalInt.of(pollutionView.getOrDefault(key, 0));
    }

    /** Build the bounded index on state publication, so every observer performs only one hash lookup. */
    private void rebuildPollutionView() {
        pollutionIndexBuilds++;
        if (!state.has("environment")) { pollutionView = Map.of(); return; }
        Map<String, Integer> values = new HashMap<>();
        state.getAsJsonObject("environment").getAsJsonObject("tiles").entrySet()
                .forEach(entry -> values.put(entry.getKey(), entry.getValue().getAsInt()));
        pollutionView = Collections.unmodifiableMap(values);
    }
    /** Bounded diagnostic counter: unrelated machine and inventory commits must not rebuild the air index. */
    long pollutionIndexBuilds() { return pollutionIndexBuilds; }
    /** Read-only eligibility for native controllers; callers must first claim their machine-operation budget.
     * Signal discovery uses that same bounded runtime. No payment, mutation, or checkpoint occurs here. */
    public boolean allowsExternal(BlockPos pos, PerformanceRuntime runtime) {
        Objects.requireNonNull(runtime);
        if (!isRunning() || !neighborhoodLoaded(world, pos) || redstoneStopped(world, pos)
                || LiveInventoryProtection.isBound(world, pos) || WorldMutationProtection.isProtected(world, pos)) return false;
        var batch = new Batch(runtime);
        var node = batch.node(pos);
        return node != null && batch.condition(pos, node);
    }
    public JsonObject snapshot() { return state.deepCopy(); }
    /** Small immutable research view for an open menu; avoids copying pollution/statistics. */
    public dev.genesis.core.factory.ResearchPlanner.State researchView() { return FactoryUtilities.researchState(state); }
    public String status() { return "Factory " + (failure != null ? "STOPPED: " + failure : state.get("paused").getAsBoolean() ? "paused" : "running")
            + "; nodes=" + queued() + "; operations=" + state.get("operations") + "; pollution=" + state.get("pollution")
            + "; rejected=" + rejected + "; pending=" + store.pending().size(); }
    public void pause(boolean paused) throws IOException {
        var next = state.deepCopy(); next.addProperty("paused", paused); store.updateState(next); state = next;
    }
    public boolean recover() throws IOException {
        var affected = store.pending().stream().map(c -> position(c.key())).distinct().toList();
        for (var change : store.pending()) {
            BlockPos pos = position(change.key());
            if (!world.isChunkLoaded(pos) || !change.key().startsWith("block/") && !neighborhoodLoaded(world, pos)) return false;
        }
        store.recover(access);
        if (pending()) store.checkpoint(access);
        state = store.state(); validateState(state); rebuildPollutionView(); release(); failure = null;
        publishBelts(affected, false); FactoryRuntime.topologyChanged(world); return true;
    }
    public void cycle(PerformanceRuntime runtime) throws IOException {
        if (failure != null || state.get("paused").getAsBoolean()) return;
        try {
            if (pending() && !recover()) return;
            var batch = new Batch(runtime);
            int attempts = Math.min(64, queue.size());
            for (int i = 0; i < attempts; i++) {
                if (!runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION)) break;
                BlockPos pos = queue.removeFirst();
                if (!world.isChunkLoaded(pos)) { queue.addLast(pos); continue; }
                if (!(world.getBlockEntity(pos) instanceof FactoryNodeEntity)) { members.remove(pos); scanCursors.remove(pos); continue; }
                queue.addLast(pos);
                if (redstoneStopped(world, pos) || WorldMutationProtection.isProtected(world, pos)) continue;
                FactoryNodeState node = batch.node(pos);
                if (node == null) continue;
                FactoryDefense.contact(batch, pos, node);
                if (!batch.condition(pos, node)) continue;
                if (signals.process(batch, pos)) continue;
                if (FactoryDefense.process(batch, pos)) continue;
                if (FactoryEnvironment.process(batch, pos)) continue;
                if (FactoryVoltage.process(batch, pos)) continue;
                if (dev.genesis.fabric.factory.equipment.FactoryEquipment.process(batch, pos)) continue;
                if (FactoryThermal.process(batch, pos)) continue;
                if (FactoryAdvanced.process(batch, pos)) continue;
                if (FactoryProduction.process(batch, pos)) continue;
                if (FactoryLogistics.process(batch, pos)) continue;
                if (FactoryConstruction.process(batch, pos)) continue;
                FactoryUtilities.process(batch, pos);
            }
            FactoryEnvironment.tick(batch);
            batch.commit();
        } catch (IOException | RuntimeException exception) {
            state = store.state(); failure = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
            throw exception;
        }
    }
    public void configure(BlockPos pos, java.util.function.Consumer<FactoryNodeState> change) throws IOException {
        if (pending() && !recover()) throw new IOException("Load pending factory chunks first");
        var batch = new Batch(null); FactoryNodeState node = batch.node(pos);
        if (node == null) throw new IllegalArgumentException("Expected an available Genesis factory machine");
        String previousRecipe = node.recipe;
        change.accept(node);
        if (!previousRecipe.equals(node.recipe)) node.productivityProgress = 0;
        node.validate(); batch.commit(); scanCursors.remove(pos);
    }
    @Override public void close() { closed = true; pollutionView = Map.of(); if (!pending()) release(); }

    public final class Batch {
        public final PerformanceRuntime runtime;
        public final JsonObject global = state.deepCopy();
        private final Map<BlockPos, FactoryNodeState> nodes = new LinkedHashMap<>(), originals = new LinkedHashMap<>();
        private final Map<FactoryNodeState, BlockPos> nodePositions = new IdentityHashMap<>();
        private final Map<BlockPos, DefaultedList<ItemStack>> barrels = new LinkedHashMap<>(), originalBarrels = new LinkedHashMap<>();
        private final Map<BlockPos, FactoryVanillaInventory.Snapshot> vanillaOriginals = new LinkedHashMap<>();
        private final Map<BlockPos, int[]> transferable = new HashMap<>();
        private final Map<BlockPos, WorldTransactionStore.Change> blocks = new LinkedHashMap<>();
        private long completed;
        private boolean environmentChanged;
        private final List<Runnable> effectsAfterCommit = new ArrayList<>();
        Batch(PerformanceRuntime runtime) { this.runtime = runtime; }
        public ServerWorld world() { return world; }
        /** FactoryEnvironment is the sole production writer of the environment subtree. */
        void environmentChanged() { environmentChanged = true; }
        public FactorySignals signals() { return signals; }
        public boolean canScheduleEffect() { return effectsAfterCommit.size() < 16; }
        /** Non-replayed entity effects. Payment is durable first; a crash may lose an effect, never repeat it. */
        public void afterCommit(Runnable effect) {
            if (effect == null || effectsAfterCommit.size() >= 16) throw new IllegalArgumentException("Factory effect budget exceeded");
            effectsAfterCommit.add(effect);
        }
        public List<BlockPos> knownNodes() { return List.copyOf(members); }
        /** Observational cursors have no resource ownership and need not flush a chunk during idle scans. */
        public int scanCursor(BlockPos pos, FactoryNodeState node) {
            ScanCursor found = scanCursors.get(pos);
            return found != null && found.identity.equals(node.identity) && found.filter.equals(node.filter) && found.recipe.equals(node.recipe)
                    ? found.cursor : node.cursor;
        }
        public void scanCursor(BlockPos pos, FactoryNodeState node, int cursor) {
            if (cursor < 0 || cursor > 65535) throw new IllegalArgumentException("Invalid observation cursor");
            if (!scanCursors.containsKey(pos) && scanCursors.size() >= MAX_NODES) return;
            scanCursors.put(pos.toImmutable(), new ScanCursor(node.identity, node.filter, node.recipe, cursor));
        }
        public String kind(BlockPos pos) { return world.isChunkLoaded(pos) ? FactoryContent.kind(world.getBlockState(pos)) : ""; }
        public Direction facing(BlockPos pos) { return world.getBlockState(pos).get(FactoryNodeBlock.FACING); }
        public FactoryNodeState node(BlockPos pos) {
            if (blocks.containsKey(pos) && blocks.get(pos).key().startsWith("cell/")) return null;
            if (nodes.containsKey(pos)) return nodes.get(pos);
            if (nodes.size() + barrels.size() >= 256 || !neighborhoodLoaded(world, pos) || LiveInventoryProtection.isBound(world, pos)
                    || WorldMutationProtection.isProtected(world, pos) || !(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity)) return null;
            FactoryNodeState original = entity.snapshot(); originals.put(pos.toImmutable(), original);
            FactoryNodeState copy = original.copy(); nodes.put(pos.toImmutable(), copy); nodePositions.put(copy, pos.toImmutable()); return copy;
        }
        /** Immutable-to-caller snapshot from before this batch, used for delayed signal evaluation. */
        public FactoryNodeState originalNode(BlockPos pos) {
            return node(pos) == null ? null : originals.get(pos).copy();
        }
        public DefaultedList<ItemStack> inventory(BlockPos pos) {
            if (blocks.containsKey(pos) && blocks.get(pos).key().startsWith("cell/")) return null;
            FactoryNodeState node = node(pos);
            if (node != null) return node.items;
            if (barrels.containsKey(pos)) return barrels.get(pos);
            if (nodes.size() + barrels.size() >= 256 || !neighborhoodLoaded(world, pos) || LiveInventoryProtection.isBound(world, pos)
                    || WorldMutationProtection.isProtected(world, pos)) return null;
            DefaultedList<ItemStack> copy;
            if (world.getBlockEntity(pos) instanceof BarrelBlockEntity barrel) {
                if (barrel.getLootTable() != null) return null;
                copy = DefaultedList.ofSize(27, ItemStack.EMPTY);
                for (int i = 0; i < 27; i++) copy.set(i, barrel.getStack(i).copy());
            } else {
                var snapshot = FactoryVanillaInventory.capture(world, pos); if (snapshot == null) return null;
                copy = FactoryVanillaInventory.items(world, snapshot); vanillaOriginals.put(pos.toImmutable(), snapshot);
            }
            originalBarrels.put(pos.toImmutable(), copy(copy)); barrels.put(pos.toImmutable(), copy); return copy;
        }
        public DefaultedList<ItemStack> originalInventory(BlockPos pos) {
            if (inventory(pos) == null) return null;
            return copy(originals.containsKey(pos) ? originals.get(pos).items : originalBarrels.get(pos));
        }
        public int[] slots(BlockPos pos, boolean output) {
            String kind = kind(pos);
            if (kind.isEmpty()) { var inventory = inventory(pos); return inventory == null ? new int[0] : range(0, inventory.size()); }
            if (Set.of("provider_chest", "requester_chest", "storage_chest", "buffer_chest", "active_provider_chest", "train_station").contains(kind)) return range(0, 27);
            if (isBelt(kind)) return output ? new int[]{0, 1} : BeltLanes.insertionSlots();
            if (kind.contains("inserter") || kind.equals("roboport")) return range(0, 9);
            if (!output && Set.of("factory_generator", "burner_drill", "boiler", "nuclear_reactor").contains(kind)) return range(18, 27);
            return output ? range(9, 18) : range(0, 9);
        }
        public int move(BlockPos source, BlockPos target, int maximum, String filter) {
            return transfer(source, target, maximum, filter, false);
        }
        public int previewMove(BlockPos source, BlockPos target, int maximum, String filter) {
            return transfer(source, target, maximum, filter, true);
        }
        public record Pickup(int slot, int amount) { }
        /** One exact source variant per swing; a different component stack cannot substitute for the preflight. */
        public Pickup planPickup(BlockPos source, BlockPos hand, BlockPos target, int maximum, String filter) {
            for (int slot : slots(source, true)) {
                int amount = transferSelected(source, target, maximum, filter, new int[]{slot}, destinationSlots(hand,target), true, hand);
                if (amount > 0) amount = transferSelected(source, hand, amount, filter, new int[]{slot}, slots(hand,false), true);
                if (amount > 0) return new Pickup(slot, amount);
            }
            return new Pickup(0,0);
        }
        public int pickup(BlockPos source, BlockPos hand, Pickup planned, String filter) {
            return transferSelected(source,hand,planned.amount(),filter,new int[]{planned.slot()},slots(hand,false),false);
        }
        private int transfer(BlockPos source, BlockPos target, int maximum, String filter, boolean preview) {
            if (maximum <= 0 || source.equals(target)) return 0;
            return transferSelected(source, target, maximum, filter, slots(source, true), destinationSlots(source,target), preview);
        }
        private int[] destinationSlots(BlockPos source, BlockPos target) {
            int[] destination = slots(target, false);
            if (isBelt(kind(target))) {
                Direction side = horizontalDirection(target, source);
                Direction heading = facing(target);
                if (side == heading) return new int[0]; // Never insert through the moving front.
                if (side != null && side.getAxis().isHorizontal()) {
                    var lane = BeltLanes.laneForSide(heading(heading), heading(side));
                    if (lane.isPresent()) destination = new int[]{BeltLanes.tailSlot(lane.getAsInt())};
                }
            }
            return destination;
        }
        /** Each lane crosses a block boundary independently; a jam cannot redirect cargo to the other lane. */
        public int moveBeltLane(BlockPos source, BlockPos target, int lane, int maximum) {
            if (maximum <= 0 || source.equals(target)) return 0;
            int[] destination = slots(target, false);
            if (isBelt(kind(target))) {
                if (node(target) == null) return 0;
                Direction movement = horizontalDirection(source, target);
                if (movement == null) return 0;
                var targetLane = BeltLanes.destinationLane(lane, heading(movement), heading(facing(target)), incomingBeltSides(target));
                if (targetLane.isEmpty()) return 0;
                destination = new int[]{BeltLanes.tailSlot(targetLane.getAsInt())};
            }
            return transferSelected(source, target, maximum, "", new int[]{BeltLanes.headSlot(lane)}, destination, false);
        }
        private int incomingBeltSides(BlockPos target) {
            int sides = 0;
            for (Direction side : Direction.Type.HORIZONTAL) {
                BlockPos neighbor = target.offset(side);
                String kind = kind(neighbor);
                if (!isBelt(kind)) continue;
                Direction facing = facing(neighbor);
                boolean feeds = kind.equals("splitter") ? facing.getAxis() != side.getAxis() : facing == side.getOpposite();
                if (feeds) sides |= 1 << heading(side);
            }
            return sides;
        }
        /** Front-to-back iteration and spent original-slot credits enforce at most one cell hop per batch. */
        public void advanceBelt(BlockPos pos, int maximum) {
            if (node(pos) == null) return;
            for (int lane = 0; lane < 2; lane++) {
                int[] cells = BeltLanes.laneSlots(lane);
                for (int cell = 0; cell < 3; cell++)
                    transferSelected(pos, pos, maximum, "", new int[]{cells[cell + 1]}, new int[]{cells[cell]}, false);
                // Version-one saves may contain cargo in any of 27 slots, even stacks above the new cap.
                // Preserve it exactly and admit it through the tail; no schema rewrite or truncation.
                transferSelected(pos, pos, maximum, "", range(8, 27), new int[]{cells[3]}, false);
            }
        }
        private int transferSelected(BlockPos source, BlockPos target, int maximum, String filter,
                                     int[] sourceSlots, int[] targetSlots, boolean preview) {
            return transferSelected(source,target,maximum,filter,sourceSlots,targetSlots,preview,null);
        }
        private int transferSelected(BlockPos source, BlockPos target, int maximum, String filter,
                                     int[] sourceSlots, int[] targetSlots, boolean preview, BlockPos via) {
            if (maximum <= 0) return 0;
            var from = inventory(source); var to = inventory(target);
            if (from == null || to == null) return 0;
            Direction sourceSide = FactoryVanillaInventory.side(source, via==null?target:via), targetSide = FactoryVanillaInventory.side(target, via==null?source:via);
            if (vanillaOriginals.containsKey(source)) { int[] allowed=FactoryVanillaInventory.slots(world,source,sourceSide);sourceSlots=Arrays.stream(sourceSlots).filter(slot->Arrays.stream(allowed).anyMatch(s->s==slot)).toArray(); }
            if (vanillaOriginals.containsKey(target)) { int[] allowed=FactoryVanillaInventory.slots(world,target,targetSide);targetSlots=Arrays.stream(targetSlots).filter(slot->Arrays.stream(allowed).anyMatch(s->s==slot)).toArray(); }
            FactoryNodeState sourceNode = nodes.get(source), targetNode = nodes.get(target);
            if (!source.equals(target)) {
                int limit = FactoryPorts.slotLimit(targetNode);
                targetSlots = Arrays.stream(targetSlots).filter(slot -> slot < limit).toArray();
            }
            if (preview) { from = copy(from); to = copy(to); }
            int[] available = transferable.computeIfAbsent(source.toImmutable(), ignored -> {
                var initial = originals.containsKey(source) ? originals.get(source).items : originalBarrels.get(source);
                int[] counts = new int[initial.size()]; for (int i = 0; i < initial.size(); i++) counts[i] = initial.get(i).getCount(); return counts;
            });
            if (preview) available = available.clone();
            int moved = 0;
            var initial = originals.containsKey(source) ? originals.get(source).items : originalBarrels.get(source);
            for (int slot : sourceSlots) {
                ItemStack item = from.get(slot);
                if (item.isEmpty() || available[slot] == 0 || !ItemStack.areItemsAndComponentsEqual(item, initial.get(slot))
                        || !filter.isEmpty() && !Registries.ITEM.getId(item.getItem()).toString().equals(filter)) continue;
                if (vanillaOriginals.containsKey(source) && !FactoryVanillaInventory.canExtract(world, source, slot, item, sourceSide)) continue;
                int amount = Math.min(maximum - moved, Math.min(item.getCount(), available[slot]));
                if (!source.equals(target)) {
                    amount = FactoryPorts.canExtract(sourceNode, from, item, amount);
                    amount = FactoryPorts.canInsert(targetNode, to, item, amount);
                }
                int[] permitted = vanillaOriginals.containsKey(target) ? Arrays.stream(targetSlots)
                        .filter(destination -> FactoryVanillaInventory.canInsert(world, target, destination, item, targetSide)).toArray() : targetSlots;
                int inserted;
                if (vanillaOriginals.containsKey(target)) {
                    inserted = 0;
                    for (int destination : permitted) {
                        inserted += insert(to, new int[]{destination}, item, amount - inserted,
                                FactoryVanillaInventory.slotCapacity(world, target, destination, item));
                        if (inserted == amount) break;
                    }
                } else inserted = insert(to, permitted, item, amount, isBelt(kind(target)) ? BeltLanes.SLOT_CAPACITY : 64);
                item.decrement(inserted); available[slot] -= inserted;
                moved += inserted;
                if (moved == maximum) break;
            }
            if (moved > 0 && !preview) completed++;
            return moved;
        }
        public boolean spendEnergy(BlockPos consumer, int amount) {
            return spendEnergyExcluding(consumer, amount, Set.of());
        }
        public int availableEnergy(BlockPos consumer) {
            var network = power(consumer); if (network == null) return 0;
            long total = 0;
            for (BlockPos pos : network) { FactoryNodeState node = node(pos); if (node != null && FactoryDefense.operational(node)) total += node.energy; }
            return (int) Math.min(Integer.MAX_VALUE, total);
        }
        /** Observational only: unresolved topology is distinct from a complete but empty network. */
        public record PowerReading(boolean complete, int available, String topology) { }
        public PowerReading inspectPower(BlockPos consumer) {
            var network = power(consumer);
            if (network == null) return new PowerReading(false, 0, powerNetwork.status(consumer));
            long total = 0;
            for (BlockPos pos : network) {
                var source = node(pos);
                if (source == null) return new PowerReading(false, 0, "source_unavailable");
                if (FactoryDefense.operational(source)) total += source.energy;
            }
            return new PowerReading(true, (int) Math.min(Integer.MAX_VALUE, total), "complete");
        }
        public boolean spendEnergyExcluding(BlockPos consumer, int amount, Set<BlockPos> excluded) {
            return withdrawEnergy(consumer, amount, excluded, true);
        }
        /** Transfer into another journaled buffer; the caller records only conversion losses as consumption. */
        public boolean transferEnergyExcluding(BlockPos origin, int amount, Set<BlockPos> excluded) {
            return withdrawEnergy(origin, amount, excluded, false);
        }
        private boolean withdrawEnergy(BlockPos consumer, int amount, Set<BlockPos> excluded, boolean consumed) {
            if (amount < 0 || amount > FactoryNodeState.ENERGY_CAPACITY) throw new IllegalArgumentException("Invalid energy request");
            if (amount == 0) return true;
            var network = power(consumer); if (network == null) return false;
            long total = 0;
            for (BlockPos pos : network) { FactoryNodeState node = node(pos); if (node != null && FactoryDefense.operational(node) && !excluded.contains(pos)) total += node.energy; }
            if (total < amount) return false;
            if (consumed) FactoryStatistics.energy(this, 0, amount);
            for (BlockPos pos : network) {
                if (excluded.contains(pos)) continue;
                FactoryNodeState node = node(pos); if (node == null || !FactoryDefense.operational(node)) continue;
                int use = Math.min(node.energy, amount); node.energy -= use; amount -= use; if (amount == 0) break;
            }
            return true;
        }
        /** Incomplete observed networks fail closed. BFS is capped independently of queued machine count. */
        public List<BlockPos> power(BlockPos origin) {
            return powerNetwork.discover(world, origin, runtime);
        }
        /** Call after power/inspectPower completes; a pending or incompatible component has no usable tier. */
        public dev.genesis.core.factory.power.VoltageRules.Tier powerTier(BlockPos origin) {
            return powerNetwork.tier(origin);
        }
        public boolean condition(BlockPos pos, FactoryNodeState node) {
            if (!FactoryDefense.operational(node) || !FactoryUtilities.allows(this, pos) || !signals.allows(this, pos)) return false;
            if (node.conditionItem.isEmpty()) return true;
            var inventory = inventory(pos.offset(facing(pos).getOpposite()));
            return inventory != null && countObserved(inventory, node.conditionItem) < node.conditionBelow;
        }
        public void replace(BlockPos pos, BlockState after) {
            if (!world.isChunkLoaded(pos) || WorldMutationProtection.isProtected(world, pos)) throw new IllegalArgumentException("Unavailable factory terrain");
            if (blocks.containsKey(pos)) throw new IllegalArgumentException("Duplicate factory terrain mutation");
            blocks.put(pos.toImmutable(), new WorldTransactionStore.Change(key("block", pos), blockState(world.getBlockState(pos)), blockState(after)));
        }
        public boolean changedBlock(BlockPos pos) { return blocks.containsKey(pos); }
        /** Creation/removal journals the block and inventory identity together, never as independent keys. */
        public void replaceCell(BlockPos pos, BlockState block, FactoryNodeState next) {
            if (!neighborhoodLoaded(world, pos) || WorldMutationProtection.isProtected(world, pos)
                    || LiveInventoryProtection.isBound(world, pos) || blocks.containsKey(pos) || barrels.containsKey(pos))
                throw new IllegalArgumentException("Unavailable construction cell");
            if (nodes.containsKey(pos) && !nodes.get(pos).sameAs(originals.get(pos)))
                throw new IllegalArgumentException("Construction cell already changed in this batch");
            try {
                var before = FactoryCellCodec.read(world, pos);
                if (before.node() != null && !FactoryCellCodec.empty(before.node()))
                    throw new IllegalArgumentException("Unload this machine before dismantling it");
                var after = new FactoryCellCodec.Cell(block, next);
                blocks.put(pos.toImmutable(), new WorldTransactionStore.Change(key("cell", pos),
                        FactoryCellCodec.encode(world, before), FactoryCellCodec.encode(world, after)));
                nodes.remove(pos); originals.remove(pos); transferable.remove(pos);
            } catch (IOException error) { throw new IllegalArgumentException("Unavailable construction cell", error); }
        }
        public void operation() { completed = Math.addExact(completed, 1); }
        public void pollution(int amount) { global.addProperty("pollution", Math.addExact(FactoryNodeState.integer(global, "pollution"), amount)); }
        public void pollution(FactoryNodeState node, int amount) {
            BlockPos pos = nodePositions.get(node);
            if (pos == null) throw new IllegalArgumentException("Emission must belong to a batch machine");
            pollution(amount); FactoryEnvironment.emit(this, pos, amount);
        }
        public Set<String> technologies() {
            var result = new HashSet<String>(); global.getAsJsonObject("technologies").keySet().forEach(result::add); return result;
        }
        public void commit() throws IOException {
            var changes = new ArrayList<WorldTransactionStore.Change>(blocks.values());
            for (var entry : nodes.entrySet()) {
                if (entry.getValue().sameAs(originals.get(entry.getKey()))) continue;
                String before = originals.get(entry.getKey()).encode(world.getRegistryManager());
                String after = entry.getValue().encode(world.getRegistryManager());
                if (!before.equals(after)) changes.add(new WorldTransactionStore.Change(key("node", entry.getKey()), before, after));
            }
            for (var entry : barrels.entrySet()) {
                if (FactoryNodeState.sameItems(entry.getValue(), originalBarrels.get(entry.getKey()))) continue;
                if (vanillaOriginals.containsKey(entry.getKey())) {
                    var original = vanillaOriginals.get(entry.getKey());
                    changes.add(new WorldTransactionStore.Change(key("container", entry.getKey()), FactoryVanillaInventory.encode(original),
                            FactoryVanillaInventory.encode(FactoryVanillaInventory.after(world, original, entry.getValue()))));
                    continue;
                }
                String before = encodeInventory(originalBarrels.get(entry.getKey())); String after = encodeInventory(entry.getValue());
                if (!before.equals(after)) changes.add(new WorldTransactionStore.Change(key("inventory", entry.getKey()), before, after));
            }
            global.addProperty("operations", Math.addExact(FactoryNodeState.integer(global, "operations"), completed));
            if (changes.isEmpty() && global.equals(state)) return;
            if (changes.size() > 512) throw new IOException("Factory batch exceeds journal limit");
            long characters = 0;
            for (var change : changes) {
                validateValue(change.key(), change.before()); validateValue(change.key(), change.after());
                characters += (long) change.before().length() + change.after().length();
                if (characters > 4_194_304) throw new IOException("Factory batch metadata exceeds the 4 MiB limit; reduce large item components before resuming");
            }
            validateState(global);
            try {
                for (var change : changes) lock(change.key());
                CheckedWorldFlush.flush(world, changes.stream().map(c -> position(c.key())).toList());
                store.transact(global, changes, access); store.checkpoint(access); state = store.state();
                if (environmentChanged) rebuildPollutionView();
            } finally { if (!pending()) release(); }
            publishBelts(nodes.keySet(), true);
            for (Runnable effect : effectsAfterCommit) try { effect.run(); }
            catch (RuntimeException error) { org.slf4j.LoggerFactory.getLogger("genesis-factory").warn("Paid factory entity effect failed; it will not be replayed", error); }
            effectsAfterCommit.clear();
        }
    }
    private void publishBelts(Collection<BlockPos> positions, boolean animate) {
        for (BlockPos pos : positions) if (world.isChunkLoaded(pos) && world.getBlockEntity(pos) instanceof FactoryNodeEntity node)
            node.publishBeltView(animate);
    }
    private static int heading(Direction direction) {
        return switch (direction) { case NORTH -> 0; case EAST -> 1; case SOUTH -> 2; case WEST -> 3;
            default -> throw new IllegalArgumentException("Belt heading must be horizontal"); };
    }
    private static Direction horizontalDirection(BlockPos from, BlockPos to) {
        long x = (long) to.getX() - from.getX(), z = (long) to.getZ() - from.getZ();
        if (x == 0 && z != 0) return z < 0 ? Direction.NORTH : Direction.SOUTH;
        if (z == 0 && x != 0) return x < 0 ? Direction.WEST : Direction.EAST;
        return null;
    }
    public static boolean isBelt(String kind) { return Set.of("transport_belt", "fast_belt", "express_belt", "splitter", "underground_belt").contains(kind); }
    /** Vanilla redstone inspects solid neighbours and their neighbours; guard that footprint first. */
    public static boolean redstoneStopped(ServerWorld world, BlockPos pos) {
        return !neighborhoodLoaded(world, pos) || world.isReceivingRedstonePower(pos);
    }
    public static boolean neighborhoodLoaded(ServerWorld world, BlockPos pos) {
        for (int x : new int[]{-2, 2}) for (int z : new int[]{-2, 2})
            if (!world.isChunkLoaded(pos.add(x, 0, z))) return false;
        return true;
    }
    public static boolean conducts(String kind) {
        return !kind.isEmpty() && !dev.genesis.core.factory.power.VoltageRules.isTransformer(kind)
                && !isBelt(kind) && !Set.of("pipe", "underground_pipe", "heat_pipe", "signal_wire", "fluid_tank", "offshore_pump", "provider_chest", "requester_chest", "storage_chest", "buffer_chest", "active_provider_chest", "burner_drill", "burner_inserter").contains(kind);
    }
    public static int[] range(int start, int end) { return java.util.stream.IntStream.range(start, end).toArray(); }
    /** Observation groups every component variant by item ID; recipe payment still uses ordinary items only. */
    public static int countObserved(DefaultedList<ItemStack> items, String id) {
        int amount = 0;
        for (var item : items) if (!item.isEmpty() && Registries.ITEM.getId(item.getItem()).toString().equals(id))
            amount = Math.addExact(amount, item.getCount());
        return amount;
    }
    public static int count(DefaultedList<ItemStack> items, int[] slots, String id) {
        int amount = 0;
        for (int slot : slots) {
            ItemStack item = items.get(slot);
            if (!item.isEmpty() && Registries.ITEM.getId(item.getItem()).toString().equals(id)
                    && ItemStack.areItemsAndComponentsEqual(item, new ItemStack(item.getItem()))) amount = Math.addExact(amount, item.getCount());
        }
        return amount;
    }
    public static Map<String, Integer> counts(DefaultedList<ItemStack> items, int[] slots) {
        var result = new LinkedHashMap<String, Integer>();
        for (int slot : slots) {
            var item = items.get(slot);
            if (!item.isEmpty() && ItemStack.areItemsAndComponentsEqual(item, new ItemStack(item.getItem())))
                result.merge(Registries.ITEM.getId(item.getItem()).toString(), item.getCount(), Math::addExact);
        }
        return result;
    }
    public static boolean remove(DefaultedList<ItemStack> items, int[] slots, String id, int amount) {
        if (amount < 0 || count(items, slots, id) < amount) return false;
        for (int slot : slots) {
            var item = items.get(slot);
            if (item.isEmpty() || !Registries.ITEM.getId(item.getItem()).toString().equals(id)
                    || !ItemStack.areItemsAndComponentsEqual(item, new ItemStack(item.getItem()))) continue;
            int take = Math.min(amount, item.getCount()); item.decrement(take); amount -= take; if (amount == 0) break;
        }
        return true;
    }
    public static int insert(DefaultedList<ItemStack> items, int[] slots, ItemStack example, int amount, int slotLimit) {
        if (amount <= 0 || example.isEmpty()) return 0;
        int remaining = amount;
        for (int pass = 0; pass < 2; pass++) for (int slot : slots) {
            var item = items.get(slot);
            if (pass == 0 && (item.isEmpty() || !ItemStack.areItemsAndComponentsEqual(item, example)) || pass == 1 && !item.isEmpty()) continue;
            int size = item.isEmpty() ? 0 : item.getCount(); int take = Math.min(remaining, Math.max(0, Math.min(slotLimit, example.getMaxCount()) - size));
            if (take > 0) items.set(slot, example.copyWithCount(size + take)); remaining -= take;
            if (remaining == 0) return amount;
        }
        return amount - remaining;
    }
    public static DefaultedList<ItemStack> copy(DefaultedList<ItemStack> items) {
        var result = DefaultedList.ofSize(items.size(), ItemStack.EMPTY);
        for (int i = 0; i < items.size(); i++) result.set(i, items.get(i).copy()); return result;
    }
    private static JsonObject empty(ServerWorld world) {
        var result = new JsonObject(); result.addProperty("version", 1); result.addProperty("dimension", world.getRegistryKey().getValue().toString());
        result.addProperty("paused", false); result.addProperty("operations", 0); result.addProperty("pollution", 0);
        result.add("technologies", new JsonObject()); result.add("science", new JsonObject()); return result;
    }
    private record ScanCursor(String identity, String filter, String recipe, int cursor) { }
    private void validateState(JsonObject value) throws IOException {
        try {
            long version = FactoryNodeState.integer(value, "version");
            var keys = new HashSet<>(Set.of("version", "dimension", "paused", "operations", "pollution", "technologies", "science"));
            if (version == 2) {
                if (value.has("environment")) keys.add("environment");
                if (value.has("production")) keys.add("production");
                if (!value.has("environment") && !value.has("production")) throw new IllegalArgumentException("Empty extension must use factory schema one");
            }
            if (!value.keySet().equals(keys) || version != 1 && version != 2
                    || !FactoryNodeState.string(value, "dimension").equals(world.getRegistryKey().getValue().toString())
                    || !value.getAsJsonPrimitive("paused").isBoolean()) throw new IllegalArgumentException("Invalid factory world schema");
            FactoryNodeState.integer(value, "operations"); FactoryNodeState.integer(value, "pollution");
            if (value.has("environment")) FactoryEnvironment.validate(value.getAsJsonObject("environment"));
            if (value.has("production")) FactoryStatistics.validate(value.getAsJsonObject("production"));
            var unlocked = new HashSet<String>();
            for (var entry : value.getAsJsonObject("technologies").entrySet()) {
                if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isBoolean() || !entry.getValue().getAsBoolean())
                    throw new IllegalArgumentException("Invalid technology flag");
                unlocked.add(entry.getKey());
            }
            var paid = new LinkedHashMap<String, Map<String, Integer>>();
            for (var entry : value.getAsJsonObject("science").entrySet()) {
                var packs = new LinkedHashMap<String, Integer>(); var counts = entry.getValue().getAsJsonObject();
                for (String id : counts.keySet()) packs.put(id, Math.toIntExact(FactoryNodeState.integer(counts, id)));
                paid.put(entry.getKey(), packs);
            }
            new dev.genesis.core.factory.ResearchPlanner.State(unlocked, paid);
        } catch (RuntimeException error) { throw new IOException("Invalid factory world state", error); }
    }
    private void lock(String key) throws IOException {
        BlockPos pos = position(key); WorldMutationProtection.bind(world, pos, owner);
        if (!key.startsWith("block/") && frozen.add(pos)) {
            if (LiveInventoryProtection.isBound(world, pos)) { frozen.remove(pos); throw new IOException("Factory endpoint belongs to another system"); }
            LiveInventoryProtection.bind(world, pos, false); LiveInventoryProtection.setFrozen(world, pos, true);
        }
    }
    private void release() {
        WorldMutationProtection.release(world, owner);
        for (BlockPos pos : frozen) LiveInventoryProtection.unbind(world, pos); frozen.clear();
    }
    public static String key(String prefix, BlockPos pos) { return prefix + "/" + pos.getX() + "/" + pos.getY() + "/" + pos.getZ(); }
    public static BlockPos position(String key) {
        String[] pieces = key.split("/", -1);
        if (pieces.length != 4 || !Set.of("node", "inventory", "block", "cell", "container").contains(pieces[0])) throw new IllegalArgumentException("Invalid factory key");
        BlockPos pos = new BlockPos(Integer.parseInt(pieces[1]), Integer.parseInt(pieces[2]), Integer.parseInt(pieces[3]));
        if (!key(pieces[0], pos).equals(key) || Math.abs((long) pos.getX()) > 29_999_984 || Math.abs((long) pos.getZ()) > 29_999_984)
            throw new IllegalArgumentException("Factory coordinate outside limits");
        return pos;
    }
    private String encodeInventory(DefaultedList<ItemStack> items) {
        NbtCompound nbt = new NbtCompound(); Inventories.writeNbt(nbt, items, world.getRegistryManager());
        String result = nbt.toString();
        if (result.length() > FactoryNodeState.MAX_SNAPSHOT_CHARS) throw new IllegalArgumentException("Factory endpoint inventory metadata exceeds transaction limit");
        return result;
    }
    private DefaultedList<ItemStack> decodeInventory(String text) {
        try {
            if (text.length() > FactoryNodeState.MAX_SNAPSHOT_CHARS) throw new IllegalArgumentException("Oversized inventory");
            var items = DefaultedList.ofSize(27, ItemStack.EMPTY); Inventories.readNbt(StringNbtReader.parse(text), items, world.getRegistryManager());
            if (!encodeInventory(items).equals(text)) throw new IllegalArgumentException("Noncanonical inventory");
            for (var item : items) if (!item.isEmpty() && item.getCount() > Math.min(64, item.getMaxCount())) throw new IllegalArgumentException("Oversized stack");
            return items;
        } catch (Exception error) { throw new IllegalArgumentException("Invalid factory inventory", error); }
    }
    private static String blockState(BlockState state) { return NbtHelper.fromBlockState(state).toString(); }
    private BlockState parseBlock(String text) {
        try {
            BlockState state = NbtHelper.toBlockState(world.getRegistryManager().getWrapperOrThrow(RegistryKeys.BLOCK), StringNbtReader.parse(text));
            if (!blockState(state).equals(text) || state.hasBlockEntity()) throw new IllegalArgumentException("Invalid factory terrain state");
            return state;
        } catch (Exception error) { throw new IllegalArgumentException("Invalid factory block", error); }
    }
    private void validateValue(String key, String text) {
        if (key.startsWith("node/")) FactoryNodeState.decode(text, world.getRegistryManager());
        else if (key.startsWith("cell/")) FactoryCellCodec.decode(world, text);
        else if (key.startsWith("container/")) FactoryVanillaInventory.decode(world, position(key), text);
        else if (key.startsWith("inventory/")) decodeInventory(text); else parseBlock(text);
    }
    private final class Access implements WorldTransactionStore.WorldAccess {
        @Override public String read(String key) throws IOException {
            BlockPos pos = position(key); if (!world.isChunkLoaded(pos)) throw new IOException("Factory chunk unavailable");
            if (key.startsWith("cell/")) return FactoryCellCodec.encode(world, FactoryCellCodec.read(world, pos));
            if (key.startsWith("container/")) {
                var container = FactoryVanillaInventory.capture(world, pos);
                if (container == null) throw new IOException("Vanilla container was replaced or has unresolved loot");
                return FactoryVanillaInventory.encode(container);
            }
            if (key.startsWith("node/") && world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) return entity.snapshot().encode(world.getRegistryManager());
            if (key.startsWith("inventory/") && world.getBlockEntity(pos) instanceof BarrelBlockEntity barrel) {
                if (barrel.getLootTable() != null) throw new IOException("Barrel contains unresolved loot");
                var items = DefaultedList.ofSize(27, ItemStack.EMPTY); for (int i = 0; i < 27; i++) items.set(i, barrel.getStack(i).copy()); return encodeInventory(items);
            }
            if (key.startsWith("block/")) return blockState(world.getBlockState(pos));
            throw new IOException("Factory endpoint was replaced");
        }
        @Override public void write(String key, String value) throws IOException {
            BlockPos pos = position(key); validateValue(key, value);
            if (!world.isChunkLoaded(pos)) throw new IOException("Factory chunk unavailable");
            if (key.startsWith("container/")) { FactoryVanillaInventory.write(world, pos, FactoryVanillaInventory.decode(world, pos, value)); return; }
            if (key.startsWith("cell/")) {
                try (var permit = WorldMutationProtection.permit(owner)) {
                    FactoryCellCodec.write(world, pos, FactoryCellCodec.decode(world, value));
                }
                return;
            }
            if (key.startsWith("node/") && world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) {
                FactoryNodeState next = FactoryNodeState.decode(value, world.getRegistryManager());
                if (!entity.identity().equals(next.identity)) throw new IOException("Factory machine identity changed");
                entity.restore(next); return;
            }
            if (key.startsWith("inventory/") && world.getBlockEntity(pos) instanceof BarrelBlockEntity barrel) {
                if (barrel.getLootTable() != null) throw new IOException("Barrel contains unresolved loot");
                var items = decodeInventory(value); for (int i = 0; i < 27; i++) barrel.setStack(i, items.get(i)); barrel.markDirty(); return;
            }
            if (key.startsWith("block/")) {
                try (var permit = WorldMutationProtection.permit(owner)) {
                    world.setBlockState(pos, parseBlock(value), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                }
                if (!read(key).equals(value)) throw new IOException("Factory block change was refused"); return;
            }
            throw new IOException("Factory endpoint was replaced");
        }
        @Override public void flush() throws IOException { CheckedWorldFlush.flush(world, store.pending().stream().map(c -> position(c.key())).toList()); }
    }
}
