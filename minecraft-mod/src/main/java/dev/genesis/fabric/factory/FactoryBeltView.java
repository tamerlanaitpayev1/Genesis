package dev.genesis.fabric.factory;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.registry.Registries;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Ephemeral, component-free cargo display. It never owns or restores an authoritative inventory. */
public final class FactoryBeltView {
    public static final String KEY = "GenesisBeltView";
    public static final int SLOT_COUNT = 8;
    private static final int DURATION_TICKS = 6;
    private static final Set<String> FIELDS = Set.of("version", "identity", "revision", "ids", "counts", "from", "initial");
    private static long serverRevision;
    private UUID identity;
    private long revision, receivedTick;
    private int[] ids = new int[SLOT_COUNT];
    private byte[] counts = new byte[SLOT_COUNT], from = new byte[SLOT_COUNT];
    private ItemStack[] stacks = new ItemStack[SLOT_COUNT];
    private boolean cargo;

    public FactoryBeltView() {
        Arrays.fill(from, (byte) -1); Arrays.fill(stacks, ItemStack.EMPTY);
    }

    /** Called only after a visible state is committed, or for an ordinary unfrozen inventory change. */
    public boolean publish(String identity, List<ItemStack> slots, boolean animate) {
        UUID nextIdentity = UUID.fromString(Objects.requireNonNull(identity, "identity"));
        if (!nextIdentity.toString().equals(identity)) throw new IllegalArgumentException("Noncanonical belt identity");
        if (slots == null || slots.size() < SLOT_COUNT) throw new IllegalArgumentException("Eight belt display slots are required");
        int[] nextIds = new int[SLOT_COUNT]; byte[] nextCounts = new byte[SLOT_COUNT];
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            ItemStack stack = Objects.requireNonNull(slots.get(slot), "stack");
            if (stack.isEmpty()) continue;
            int id = Registries.ITEM.getRawId(stack.getItem());
            if (id <= 0 || registered(id) != stack.getItem() || stack.getCount() < 1 || stack.getCount() > 64)
                throw new IllegalArgumentException("Invalid belt display stack");
            nextIds[slot] = id; nextCounts[slot] = (byte) stack.getCount();
        }
        if (nextIdentity.equals(this.identity) && Arrays.equals(ids, nextIds) && Arrays.equals(counts, nextCounts)) return false;
        byte[] nextFrom = new byte[SLOT_COUNT]; Arrays.fill(nextFrom, (byte) -1);
        if (animate && nextIdentity.equals(this.identity)) {
            for (int slot = 0; slot < SLOT_COUNT - 2; slot++)
                if (confirmedMove(slot, ids, counts, nextIds, nextCounts)) nextFrom[slot] = (byte) (slot + 2);
        }
        install(nextIdentity, nextServerRevision(), nextIds, nextCounts, nextFrom, 0);
        return true;
    }

    /** The sole payload is a fixed-size primitive display compound. Initial chunk views always snap. */
    public NbtCompound packet(boolean initial) {
        var root = new NbtCompound();
        if (identity == null) return root;
        var view = new NbtCompound();
        view.putInt("version", 1); view.putUuid("identity", identity); view.putLong("revision", revision);
        view.putIntArray("ids", ids.clone()); view.putByteArray("counts", counts.clone());
        byte[] origins = from.clone(); if (initial) Arrays.fill(origins, (byte) -1);
        view.putByteArray("from", origins); view.putBoolean("initial", initial); root.put(KEY, view);
        return root;
    }

    /** Rejects malformed/stale input without changing even one cached display slot. */
    public boolean read(NbtCompound root, long clientTick) {
        if (root == null || clientTick < 0 || root.getType(KEY) != NbtElement.COMPOUND_TYPE) return false;
        NbtCompound view = root.getCompound(KEY);
        if (!view.getKeys().equals(FIELDS)
                || view.getType("version") != NbtElement.INT_TYPE || view.getInt("version") != 1
                || view.getType("identity") != NbtElement.INT_ARRAY_TYPE || view.getIntArray("identity").length != 4
                || view.getType("revision") != NbtElement.LONG_TYPE || view.getLong("revision") <= 0
                || view.getType("initial") != NbtElement.BYTE_TYPE || view.getByte("initial") < 0 || view.getByte("initial") > 1
                || view.getType("ids") != NbtElement.INT_ARRAY_TYPE || view.getIntArray("ids").length != SLOT_COUNT
                || view.getType("counts") != NbtElement.BYTE_ARRAY_TYPE || view.getByteArray("counts").length != SLOT_COUNT
                || view.getType("from") != NbtElement.BYTE_ARRAY_TYPE || view.getByteArray("from").length != SLOT_COUNT) return false;
        UUID nextIdentity = view.getUuid("identity");
        long nextRevision = view.getLong("revision");
        boolean initial = view.getBoolean("initial");
        int[] nextIds = view.getIntArray("ids"); byte[] nextCounts = view.getByteArray("counts"), nextFrom = view.getByteArray("from");
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            int count = nextCounts[slot], source = nextFrom[slot], id = nextIds[slot];
            if (count < 0 || count > 64 || id < 0 || registered(id) == null
                    || (count == 0) != (id == 0)
                    || source != -1 && (source != slot + 2 || source >= SLOT_COUNT || count == 0 || initial)) return false;
        }
        if (nextRevision < revision || nextRevision == revision && (!initial || !nextIdentity.equals(identity)
                || !Arrays.equals(ids, nextIds) || !Arrays.equals(counts, nextCounts))) return false;
        // Never retain aliases into the caller's mutable NBT arrays.
        nextIds = nextIds.clone(); nextCounts = nextCounts.clone(); nextFrom = nextFrom.clone();
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            if (initial || !nextIdentity.equals(identity) || nextFrom[slot] >= 0
                    && !confirmedMove(slot, ids, counts, nextIds, nextCounts)) nextFrom[slot] = -1;
        }
        install(nextIdentity, nextRevision, nextIds, nextCounts, nextFrom, clientTick);
        return true;
    }

    public boolean hasCargo() { return cargo; }
    /** Cached visual stack; callers must not mutate it. It contains no copied custom components. */
    public ItemStack stack(int slot) { return stacks[Objects.checkIndex(slot, SLOT_COUNT)]; }
    public int fromSlot(int slot) { return from[Objects.checkIndex(slot, SLOT_COUNT)]; }
    public long receivedTick() { return receivedTick; }
    public int duration() { return DURATION_TICKS; }
    public long revision() { return revision; }

    private static boolean confirmedMove(int slot, int[] beforeIds, byte[] beforeCounts, int[] afterIds, byte[] afterCounts) {
        int source = slot + 2;
        if (source >= SLOT_COUNT || beforeCounts[slot] != 0 || afterCounts[slot] == 0
                || beforeIds[source] != afterIds[slot]) return false;
        int remaining = afterIds[source] == beforeIds[source] ? afterCounts[source] : 0;
        return beforeCounts[source] - remaining >= afterCounts[slot];
    }

    private static Item registered(int id) {
        Item item = Registries.ITEM.get(id);
        return item != null && Registries.ITEM.getRawId(item) == id && (id == 0) == (item == Items.AIR) ? item : null;
    }

    private static synchronized long nextServerRevision() {
        serverRevision = Math.incrementExact(serverRevision);
        return serverRevision;
    }

    private void install(UUID nextIdentity, long nextRevision, int[] nextIds, byte[] nextCounts, byte[] nextFrom, long tick) {
        ItemStack[] nextStacks = new ItemStack[SLOT_COUNT]; boolean nextCargo = false;
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            nextStacks[slot] = nextCounts[slot] == 0 ? ItemStack.EMPTY : new ItemStack(registered(nextIds[slot]), nextCounts[slot]);
            nextCargo |= nextCounts[slot] != 0;
        }
        identity = nextIdentity; revision = nextRevision; ids = nextIds; counts = nextCounts; from = nextFrom;
        stacks = nextStacks; cargo = nextCargo; receivedTick = tick;
    }
}
