package dev.genesis.fabric.industry;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.industry.IndustrialRecipes;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.CheckedWorldFlush;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Server-thread industry. One bounded batch has one before/after WAL and checked chunk barrier. */
public final class IndustrySession {
    public static final int MAX_MACHINES = 4096;
    public static final int BELT_BATCH = 8;
    private final ServerWorld world;
    private final WorldTransactionStore store;
    private final String blockOwner;
    private final Access access = new Access();
    private final Set<BlockPos> members = new LinkedHashSet<>();
    private final ArrayDeque<BlockPos> queue = new ArrayDeque<>();
    private final Set<BlockPos> frozen = new LinkedHashSet<>();
    private record Buffer(String identity, int amount) { }
    private Map<BlockPos, Buffer> energy = new LinkedHashMap<>();
    private long operations;
    private boolean paused;
    private String failure;
    private long capacityRejections;

    public static IndustrySession open(ServerWorld world, Path path) throws IOException {
        return new IndustrySession(world, Files.exists(path) ? WorldTransactionStore.open(path)
                : WorldTransactionStore.create(path, empty(world)), path);
    }
    private IndustrySession(ServerWorld world, WorldTransactionStore store, Path path) throws IOException {
        this.world = world; this.store = store;
        this.blockOwner = path.toAbsolutePath().normalize().toString();
        decode(store.state());
        if (store.pending().size() > 512) throw new IOException("Industry journal exceeds one bounded batch");
        for (var change : store.pending()) {
            BlockPos pos = position(change.key());
            if (!world.isInBuildLimit(pos)) throw new IOException("Industry journal outside world limits");
            if (change.key().startsWith("generator/")) {
                Buffer buffer = energy.get(pos);
                if (buffer == null || !change.before().equals(buffer.identity()) || !change.after().equals(buffer.identity())
                        || change.allowedValues().size() != 1) throw new IOException("Unexpected generator identity journal");
            } else for (String value : change.allowedValues()) validateValue(change.key(), value);
        }
        for (BlockPos pos : energy.keySet()) track(pos, false);
        // Validate all leases before acquiring any: a rejected open must not leave a partial freeze.
        // A retry of this same durable journal may adopt leases retained by an interrupted open.
        try (var permit = WorldMutationProtection.permit(blockOwner)) {
            for (var change : store.pending()) {
                BlockPos pos = position(change.key());
                if (WorldMutationProtection.isBlocked(world, pos))
                    throw new IOException("Another journal owns industry recovery block: " + pos);
                if (change.key().startsWith("inventory/") && LiveInventoryProtection.isBound(world, pos)) {
                    if (!WorldMutationProtection.isProtected(world, pos) || !LiveInventoryProtection.isFrozen(world, pos))
                        throw new IOException("Industry recovery barrel belongs to another system: " + pos);
                    frozen.add(pos);
                }
            }
        }
        for (var change : store.pending())
            WorldMutationProtection.bind(world, position(change.key()), blockOwner);
        for (var change : store.pending()) if (change.key().startsWith("inventory/")) freeze(position(change.key()));
    }
    public void track(BlockPos pos, boolean newlyPlaced) {
        pos = pos.toImmutable();
        if (!members.contains(pos) && members.size() >= MAX_MACHINES) { capacityRejections++; return; }
        if (members.add(pos)) queue.addLast(pos);
    }
    public int queued() { return queue.size(); }
    public int energyAt(BlockPos pos) { return available(energy, pos); }
    public long operations() { return operations; }
    public boolean pending() { return !store.pending().isEmpty(); }
    public String failure() { return failure; }
    public void pause(boolean value) throws IOException {
        boolean previous = paused;
        paused = value;
        try { store.updateState(encode(energy, operations)); }
        catch (IOException exception) { paused = previous; throw exception; }
    }
    public String status() {
        return "Industry: " + (failure != null ? "STOPPED: " + failure : pending() ? "waiting for recovery chunks" : paused ? "paused" : "running")
                + "; machines=" + members.size() + ", operations=" + operations + ", storedEnergy="
                + energy.values().stream().mapToLong(Buffer::amount).sum() + ", capacityRejections=" + capacityRejections;
    }
    public boolean recover() throws IOException {
        for (var entry : store.pending()) if (!world.isChunkLoaded(position(entry.key()))) return false;
        store.recover(access);
        if (pending()) store.checkpoint(access);
        decode(store.state());
        release(); failure = null;
        return true;
    }
    /** Directly callable by GameTests; normal runtime runs this at most once per second. */
    public void cycle(PerformanceRuntime runtime) throws IOException {
        if (failure != null || paused) return;
        try {
            if (pending() && !recover()) return;
            var batch = new Batch();
            int attempts = Math.min(queue.size(), 64);
            for (int i = 0; i < attempts; i++) {
                if (!runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION)) break;
                BlockPos pos = queue.removeFirst();
                if (!world.isChunkLoaded(pos)) { queue.addLast(pos); continue; }
                if (!IndustryRuntime.active(world.getBlockState(pos))) {
                    members.remove(pos); batch.buffers.remove(pos); continue;
                }
                queue.addLast(pos);
                batch.plan(pos);
            }
            batch.commit();
        } catch (IOException | RuntimeException exception) {
            decode(store.state());
            failure = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
            throw exception;
        }
    }
    public void close() throws IOException {
        if (!pending()) release();
        // Pending ownership stays frozen until server shutdown or successful recovery.
    }
    private final class Batch {
        final Map<BlockPos, Buffer> buffers = new LinkedHashMap<>(energy);
        final Map<BlockPos, DefaultedList<ItemStack>> before = new LinkedHashMap<>();
        final Map<BlockPos, DefaultedList<ItemStack>> after = new LinkedHashMap<>();
        final List<WorldTransactionStore.Change> blocks = new ArrayList<>();
        final Set<BlockPos> deposits = new LinkedHashSet<>();
        long completed;
        DefaultedList<ItemStack> inventory(BlockPos pos) {
            if (!world.isChunkLoaded(pos) || LiveInventoryProtection.isBound(world, pos)
                    || !(world.getBlockEntity(pos) instanceof BarrelBlockEntity barrel)) return null;
            if (!before.containsKey(pos)) { before.put(pos, copy(barrel)); after.put(pos, copy(before.get(pos))); }
            return after.get(pos);
        }
        void plan(BlockPos pos) {
            if (world.isReceivingRedstonePower(pos)) return;
            var state = world.getBlockState(pos);
            Direction facing = state.get(IndustryDirectionalBlock.FACING);
            BlockPos input = pos.offset(facing.getOpposite());
            if (state.isOf(IndustryContent.CONVEYOR)) {
                BlockPos output = IndustryNetwork.beltOutput(world, pos);
                if (output == null || output.equals(input)) return;
                var source = inventory(input); var target = inventory(output);
                if (source == null || target == null) return;
                for (int i = 0; i < source.size(); i++) {
                    ItemStack stack = source.get(i);
                    if (stack.isEmpty()) continue;
                    int count = Math.min(BELT_BATCH, Math.min(stack.getCount(), room(target, stack)));
                    if (count == 0) continue;
                    insert(target, stack.copyWithCount(count)); stack.decrement(count); completed++; return;
                }
                return;
            }
            var source = inventory(input);
            if (source == null) return;
            if (state.isOf(IndustryContent.COAL_GENERATOR)) {
                String identity = generatorIdentity(pos);
                if (identity == null) return;
                int stored = available(buffers, pos);
                if (buffers.containsKey(pos) && !buffers.get(pos).identity().equals(identity)) buffers.remove(pos);
                for (ItemStack stack : source) {
                    if (stack.isEmpty()) continue;
                    if (!ItemStack.areItemsAndComponentsEqual(stack, new ItemStack(stack.getItem()))) continue;
                    var fuel = IndustrialRecipes.fuel(Registries.ITEM.getId(stack.getItem()).toString());
                    if (fuel.isEmpty() || stored > IndustrialRecipes.MAX_BUFFER - fuel.get().energy()) continue;
                    ItemStack remainder = fuel.get().remainder() == null ? ItemStack.EMPTY
                            : new ItemStack(item(fuel.get().remainder()));
                    var target = remainder.isEmpty() ? null : inventory(pos.offset(facing));
                    if (!remainder.isEmpty() && (target == null || room(target, remainder) < 1)) continue;
                    stack.decrement(1);
                    if (target != null) insert(target, remainder);
                    buffers.put(pos, new Buffer(identity, stored + fuel.get().energy())); completed++; return;
                }
                return;
            }
            var target = inventory(pos.offset(facing));
            if (target == null) return;
            BlockPos deposit = pos.down();
            if (state.isOf(IndustryContent.OIL_PUMP) && (!world.isChunkLoaded(deposit)
                    || !world.getBlockState(deposit).isOf(IndustryContent.OIL_DEPOSIT) || deposits.contains(deposit))) return;
            String machine = Registries.BLOCK.getId(state.getBlock()).toString();
            for (ItemStack stack : source) {
                if (stack.isEmpty()) continue;
                var recipe = IndustrialRecipes.recipe(machine, Registries.ITEM.getId(stack.getItem()).toString());
                if (recipe.isEmpty()) continue;
                // Recipes accept ordinary ingredients only; named/component-bearing objects are preserved.
                if (!ItemStack.areItemsAndComponentsEqual(stack, new ItemStack(stack.getItem()))) continue;
                ItemStack result = new ItemStack(item(recipe.get().output()));
                if (room(target, result) < 1) continue;
                var network = IndustryNetwork.power(world, pos);
                if (!network.complete()) return;
                long total = network.generators().stream().mapToLong(p -> available(buffers, p)).sum();
                if (total < recipe.get().energy()) return;
                int remaining = recipe.get().energy();
                for (BlockPos generator : network.generators()) {
                    int stored = available(buffers, generator), use = Math.min(remaining, stored);
                    if (use > 0) buffers.put(generator, new Buffer(generatorIdentity(generator), stored - use));
                    remaining -= use;
                    if (remaining == 0) break;
                }
                stack.decrement(1); insert(target, result); completed++;
                if (state.isOf(IndustryContent.OIL_PUMP)) {
                    deposits.add(deposit);
                    blocks.add(new WorldTransactionStore.Change(key("block", deposit),
                            NbtHelper.fromBlockState(world.getBlockState(deposit)).toString(),
                            NbtHelper.fromBlockState(Blocks.STONE.getDefaultState()).toString()));
                }
                return;
            }
        }
        void commit() throws IOException {
            try {
            var changes = new ArrayList<>(blocks);
            for (BlockPos pos : before.keySet()) {
                String old = encodeInventory(before.get(pos)), next = encodeInventory(after.get(pos));
                if (!old.equals(next)) changes.add(new WorldTransactionStore.Change(key("inventory", pos), old, next));
            }
            if (changes.isEmpty() && buffers.equals(energy)) return;
            // Identity is a native, non-ticking block entity. Persist it in the same barrier as fuel
            // and protect recovery against a replacement generator at the same coordinates.
            for (var entry : buffers.entrySet()) if (!entry.getValue().equals(energy.get(entry.getKey()))) {
                String identity = generatorIdentity(entry.getKey());
                if (identity == null || !identity.equals(entry.getValue().identity())) throw new IOException("Generator identity changed");
                changes.add(new WorldTransactionStore.Change(key("generator", entry.getKey()), identity, identity));
            }
            var positions = changes.stream().map(change -> position(change.key())).toList();
            // User/hopper edits must be a durable baseline before after-values become authoritative.
            CheckedWorldFlush.flush(world, positions);
            for (var change : changes) if (change.key().startsWith("inventory/")) freeze(position(change.key()));
            for (var change : changes)
                WorldMutationProtection.bind(world, position(change.key()), blockOwner);
            long nextOperations = Math.addExact(operations, completed);
            store.transact(encode(buffers, nextOperations), changes, access);
            store.checkpoint(access);
            energy = buffers; operations = nextOperations;
            } finally {
                // Before a durable intent exists, no world write needs protection. Failed checkpoints
                // retain the pending list and therefore retain every acquired lease for recovery.
                if (!pending()) release();
            }
        }
    }
    private void freeze(BlockPos pos) throws IOException {
        if (frozen.contains(pos)) return;
        if (LiveInventoryProtection.isBound(world, pos)) throw new IOException("Industry barrel belongs to another system: " + pos);
        LiveInventoryProtection.bind(world, pos, false);
        LiveInventoryProtection.setFrozen(world, pos, true);
        frozen.add(pos.toImmutable());
    }
    private void release() {
        WorldMutationProtection.release(world, blockOwner);
        for (BlockPos pos : frozen) LiveInventoryProtection.unbind(world, pos);
        frozen.clear();
    }
    private String encodeInventory(DefaultedList<ItemStack> inventory) {
        var nbt = new NbtCompound(); Inventories.writeNbt(nbt, inventory, world.getRegistryManager()); return nbt.toString();
    }
    private static DefaultedList<ItemStack> copy(BarrelBlockEntity barrel) {
        var result = DefaultedList.ofSize(barrel.size(), ItemStack.EMPTY);
        for (int i = 0; i < result.size(); i++) result.set(i, barrel.getStack(i).copy());
        return result;
    }
    private static DefaultedList<ItemStack> copy(DefaultedList<ItemStack> source) {
        var result = DefaultedList.ofSize(source.size(), ItemStack.EMPTY);
        for (int i = 0; i < result.size(); i++) result.set(i, source.get(i).copy());
        return result;
    }
    private static int room(DefaultedList<ItemStack> slots, ItemStack stack) {
        int result = 0;
        for (var slot : slots) {
            if (slot.isEmpty()) result += Math.min(64, stack.getMaxCount());
            else if (ItemStack.areItemsAndComponentsEqual(slot, stack)) result += Math.max(0, Math.min(64, stack.getMaxCount()) - slot.getCount());
        }
        return result;
    }
    private static void insert(DefaultedList<ItemStack> slots, ItemStack stack) {
        for (int pass = 0; pass < 2; pass++) for (int i = 0; i < slots.size() && !stack.isEmpty(); i++) {
            var slot = slots.get(i);
            if (pass == 0 && !slot.isEmpty() && ItemStack.areItemsAndComponentsEqual(slot, stack)) {
                int move = Math.min(stack.getCount(), Math.max(0, Math.min(64, slot.getMaxCount()) - slot.getCount()));
                slot.increment(move); stack.decrement(move);
            } else if (pass == 1 && slot.isEmpty()) {
                int move = Math.min(stack.getCount(), Math.min(64, stack.getMaxCount()));
                slots.set(i, stack.copyWithCount(move)); stack.decrement(move);
            }
        }
        if (!stack.isEmpty()) throw new IllegalStateException("Preflight inventory capacity differed");
    }
    private static Item item(String id) { return Registries.ITEM.get(Identifier.of(id)); }
    private static String key(String type, BlockPos pos) { return type + "/" + pos.getX() + "/" + pos.getY() + "/" + pos.getZ(); }
    private static BlockPos position(String key) {
        String[] fields = key.split("/");
        if (fields.length != 4 || (!fields[0].equals("block") && !fields[0].equals("inventory") && !fields[0].equals("generator")))
            throw new IllegalArgumentException("Invalid industry journal key");
        BlockPos pos = new BlockPos(Integer.parseInt(fields[1]), Integer.parseInt(fields[2]), Integer.parseInt(fields[3]));
        if (!key(fields[0], pos).equals(key) || Math.abs((long) pos.getX()) > 29_999_984 || Math.abs((long) pos.getZ()) > 29_999_984)
            throw new IllegalArgumentException("Noncanonical or out-of-world industry position");
        return pos;
    }
    private static JsonObject empty(ServerWorld world) {
        var state = new JsonObject(); state.addProperty("version", 1);
        state.addProperty("dimension", world.getRegistryKey().getValue().toString());
        state.addProperty("paused", false);
        state.addProperty("operations", 0); state.add("buffers", new JsonArray()); return state;
    }
    private JsonObject encode(Map<BlockPos, Buffer> buffers, long count) {
        JsonObject result = empty(world); result.addProperty("operations", count);
        result.addProperty("paused", paused);
        JsonArray values = result.getAsJsonArray("buffers");
        buffers.forEach((pos, amount) -> {
            var entry = new JsonObject(); entry.addProperty("pos", key("block", pos));
            entry.addProperty("identity", amount.identity()); entry.addProperty("energy", amount.amount()); values.add(entry);
        });
        return result;
    }
    private void decode(JsonObject state) throws IOException {
        try {
            if (!state.keySet().equals(Set.of("version", "dimension", "operations", "buffers", "paused"))
                    || !number(state, "version") || state.get("version").getAsBigDecimal().intValueExact() != 1
                    || !string(state, "dimension") || !number(state, "operations")
                    || !state.get("dimension").getAsString().equals(world.getRegistryKey().getValue().toString()))
                throw new IllegalArgumentException("Unexpected industry schema/dimension");
            long count = state.get("operations").getAsBigDecimal().longValueExact();
            if (count < 0 || state.getAsJsonArray("buffers").size() > MAX_MACHINES) throw new IllegalArgumentException("Invalid industry limits");
            if (!state.get("paused").isJsonPrimitive() || !state.getAsJsonPrimitive("paused").isBoolean())
                throw new IllegalArgumentException("Invalid industry pause flag");
            Map<BlockPos, Buffer> buffers = new LinkedHashMap<>();
            for (var element : state.getAsJsonArray("buffers")) {
                var entry = element.getAsJsonObject();
                if (!entry.keySet().equals(Set.of("pos", "energy", "identity"))) throw new IllegalArgumentException("Invalid buffer fields");
                if (!string(entry, "pos") || !string(entry, "identity") || !number(entry, "energy")
                        || !entry.get("pos").getAsString().startsWith("block/")) throw new IllegalArgumentException("Invalid buffer types");
                BlockPos pos = position(entry.get("pos").getAsString());
                String identity = entry.get("identity").getAsString();
                if (!java.util.UUID.fromString(identity).toString().equals(identity) || !world.isInBuildLimit(pos))
                    throw new IllegalArgumentException("Invalid generator identity/position");
                int amount = entry.get("energy").getAsBigDecimal().intValueExact();
                if (amount < 0 || amount > IndustrialRecipes.MAX_BUFFER || buffers.put(pos, new Buffer(identity, amount)) != null)
                    throw new IllegalArgumentException("Invalid energy buffer");
            }
            energy = buffers; operations = count; paused = state.get("paused").getAsBoolean();
        } catch (RuntimeException exception) { throw new IOException("Industry save rejected", exception); }
    }
    private static boolean number(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() && object.getAsJsonPrimitive(key).isNumber();
    }
    private static boolean string(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() && object.getAsJsonPrimitive(key).isString();
    }
    private void validateValue(String key, String value) throws IOException {
        try {
            var nbt = StringNbtReader.parse(value);
            if (key.startsWith("inventory/")) {
                var decoded = DefaultedList.ofSize(27, ItemStack.EMPTY);
                Inventories.readNbt(nbt, decoded, world.getRegistryManager());
                if (!encodeInventory(decoded).equals(value)) throw new IOException("Noncanonical industry inventory journal");
                for (var stack : decoded) if (stack.getCount() > Math.min(64, stack.getMaxCount()))
                    throw new IOException("Industry inventory journal exceeds slot capacity");
            } else {
                var state = NbtHelper.toBlockState(world.getRegistryManager().getWrapperOrThrow(RegistryKeys.BLOCK), nbt);
                if ((!state.isOf(IndustryContent.OIL_DEPOSIT) && !state.isOf(Blocks.STONE))
                        || !NbtHelper.fromBlockState(state).toString().equals(value))
                    throw new IOException("Unexpected industry resource journal");
            }
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException | RuntimeException exception) {
            throw new IOException("Malformed industry journal value", exception);
        }
    }
    private String generatorIdentity(BlockPos pos) {
        return world.isChunkLoaded(pos) && world.getBlockState(pos).isOf(IndustryContent.COAL_GENERATOR)
                && world.getBlockEntity(pos) instanceof GeneratorBlockEntity generator ? generator.identity().toString() : null;
    }
    private int available(Map<BlockPos, Buffer> buffers, BlockPos pos) {
        Buffer buffer = buffers.get(pos);
        return buffer != null && buffer.identity().equals(generatorIdentity(pos)) ? buffer.amount() : 0;
    }
    private final class Access implements WorldTransactionStore.WorldAccess {
        private BarrelBlockEntity barrel(BlockPos pos) throws IOException {
            if (!world.isChunkLoaded(pos) || !(world.getBlockEntity(pos) instanceof BarrelBlockEntity barrel))
                throw new IOException("Industry endpoint missing/unloaded: " + pos);
            return barrel;
        }
        @Override public String read(String key) throws IOException {
            BlockPos pos = position(key);
            if (!world.isChunkLoaded(pos)) throw new IOException("Industry journal chunk unloaded");
            if (key.startsWith("generator/")) {
                String identity = generatorIdentity(pos);
                if (identity == null) throw new IOException("Journal generator missing");
                return identity;
            }
            return key.startsWith("inventory/") ? encodeInventory(copy(barrel(pos))) : NbtHelper.fromBlockState(world.getBlockState(pos)).toString();
        }
        @Override public void write(String key, String value) throws IOException {
            BlockPos pos = position(key);
            if (!world.isChunkLoaded(pos)) throw new IOException("Industry journal chunk unloaded");
            if (key.startsWith("generator/")) {
                if (!value.equals(generatorIdentity(pos))) throw new IOException("Journal generator was replaced");
                return;
            }
            try {
                var nbt = StringNbtReader.parse(value);
                if (key.startsWith("inventory/")) {
                    var barrel = barrel(pos); var contents = DefaultedList.ofSize(barrel.size(), ItemStack.EMPTY);
                    Inventories.readNbt(nbt, contents, world.getRegistryManager());
                    for (int i = 0; i < contents.size(); i++) barrel.setStack(i, contents.get(i));
                    barrel.markDirty();
                } else {
                    var state = NbtHelper.toBlockState(world.getRegistryManager().getWrapperOrThrow(RegistryKeys.BLOCK), nbt);
                    try (var permit = WorldMutationProtection.permit(blockOwner)) {
                        if (!world.getBlockState(pos).equals(state) && !world.setBlockState(pos, state, Block.NOTIFY_ALL))
                            throw new IOException("Industry could not replace block");
                    }
                }
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) { throw new IOException("Malformed industry NBT", exception); }
        }
        @Override public void flush() throws IOException {
            CheckedWorldFlush.flush(world, store.pending().stream().map(change -> position(change.key())).toList());
        }
    }
}
