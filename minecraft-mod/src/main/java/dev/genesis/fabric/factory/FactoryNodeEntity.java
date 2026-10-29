package dev.genesis.fabric.factory;

import dev.genesis.core.factory.transport.BeltLanes;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.LootableContainerBlockEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.text.Text;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;

/** Three ordinary rows: ingredients, products, fuel/modules. Belts use the first row. */
public final class FactoryNodeEntity extends LootableContainerBlockEntity implements net.minecraft.inventory.SidedInventory {
    private FactoryNodeState state = new FactoryNodeState();
    private final FactoryBeltView beltView = new FactoryBeltView();
    private boolean preservingBeltStack;
    public FactoryNodeEntity(BlockPos pos, BlockState block) {
        super(FactoryContent.NODE_ENTITY, pos, block);
        state = FactoryCellCodec.initialState(pos, block, state);
    }
    public FactoryNodeState snapshot() { return state.copy(); }
    public void restore(FactoryNodeState next) { next.validate(); state = next.copy(); markDirty(); }
    public String identity() { return state.identity; }
    private boolean isBelt() { return FactorySession.isBelt(FactoryContent.kind(getCachedState())); }
    private boolean frozen() {
        return world instanceof ServerWorld server && (LiveInventoryProtection.isProtected(server, pos)
                || WorldMutationProtection.isProtected(server, pos));
    }
    @Override public boolean isValid(int slot, ItemStack stack) {
        return !frozen() && slot >= 0 && slot < (isBelt() ? 8 : 27);
    }
    @Override public int[] getAvailableSlots(net.minecraft.util.math.Direction side) {
        String kind = FactoryContent.kind(getCachedState());
        if (java.util.Set.of("provider_chest", "requester_chest", "storage_chest", "buffer_chest", "active_provider_chest", "train_station").contains(kind)) return FactorySession.range(0, 27);
        if (FactorySession.isBelt(kind)) return BeltLanes.extractionSlots();
        if (kind.contains("inserter") || kind.equals("roboport"))
            return side == net.minecraft.util.math.Direction.UP && (kind.equals("roboport") || kind.equals("burner_inserter")) ? FactorySession.range(18, 27) : FactorySession.range(0, 9);
        if (side == net.minecraft.util.math.Direction.DOWN || side == getCachedState().get(FactoryNodeBlock.FACING)) return FactorySession.range(9, 18);
        if (side == net.minecraft.util.math.Direction.UP
                || java.util.Set.of("factory_generator", "burner_drill", "boiler", "nuclear_reactor").contains(kind)) return FactorySession.range(18, 27);
        return FactorySession.range(0, 9);
    }
    @Override public boolean canInsert(int slot, ItemStack stack, net.minecraft.util.math.Direction direction) {
        if (frozen()) return false;
        if (slot >= FactoryPorts.slotLimit(state) || FactoryPorts.canInsert(state, state.items, stack, 1) == 0) return false;
        if (isBelt()) {
            if (slot != 6 && slot != 7 || direction == Direction.DOWN) return false;
            if (state.items.get(slot).getCount() >= 8) return false;
            Direction facing = getCachedState().get(FactoryNodeBlock.FACING);
            if (direction == facing) return false;
            if (direction == facing.rotateYCounterclockwise()) return slot == 6;
            if (direction == facing.rotateYClockwise()) return slot == 7;
            return true;
        }
        for (int allowed : getAvailableSlots(direction)) if (slot == allowed) return true;
        return false;
    }
    @Override public boolean canExtract(int slot, ItemStack stack, net.minecraft.util.math.Direction direction) {
        if (frozen()) return false;
        if (FactoryPorts.canExtract(state, state.items, stack, 1) == 0) return false;
        for (int allowed : getAvailableSlots(direction)) if (slot == allowed) return true;
        return false;
    }
    /** Amount-aware external automation limits; current stacks include Fabric's open transaction overlay. */
    public int insertionAllowance(int slot, ItemStack stack, int maximum) {
        if (maximum <= 0 || frozen() || slot < 0 || slot >= size() || slot >= FactoryPorts.slotLimit(state)) return 0;
        return FactoryPorts.canInsert(state, state.items, stack, maximum);
    }
    public int extractionAllowance(ItemStack stack, int maximum) {
        if (maximum <= 0 || frozen()) return 0;
        return FactoryPorts.canExtract(state, state.items, stack, maximum);
    }
    @Override public int size() { return 27; }
    @Override public int getMaxCountPerStack() { return isBelt() && !preservingBeltStack ? 8 : 64; }
    @Override public void setStack(int slot, ItemStack stack) {
        if (!isBelt()) { super.setStack(slot, stack); return; }
        // Slot/port insertion enforces eight. The setter must also restore a legacy stack after
        // vanilla hopper rollback or partial GUI extraction, without silently deleting its excess.
        if (!stack.isEmpty() && (stack.getCount() < 1 || stack.getCount() > Math.min(64, stack.getMaxCount())))
            throw new IllegalArgumentException("Invalid saved belt stack");
        preservingBeltStack = true;
        try { super.setStack(slot, stack); } finally { preservingBeltStack = false; }
    }
    @Override protected DefaultedList<ItemStack> getHeldStacks() { return state.items; }
    @Override protected void setHeldStacks(DefaultedList<ItemStack> items) { state.items = items; }
    @Override protected Text getContainerName() { return getCachedState().getBlock().getName(); }
    @Override protected ScreenHandler createScreenHandler(int syncId, PlayerInventory player) {
        if (frozen()) return null;
        return isBelt() ? new FactoryBeltScreenHandler(syncId, player, this)
                : new FactoryMachineScreenHandler(syncId, player, this);
    }
    @Override public void markDirty() {
        super.markDirty();
        // Normal player/hopper edits are visible immediately; WAL edits publish only after checkpoint.
        if (beltView != null && !frozen()) publishBeltView(false);
    }
    public void publishBeltView(boolean animate) {
        if (!(world instanceof ServerWorld server) || !isBelt() || frozen()) return;
        if (beltView.publish(state.identity, state.items, animate))
            server.updateListeners(pos, getCachedState(), getCachedState(), net.minecraft.block.Block.NOTIFY_LISTENERS);
    }
    @Override public BlockEntityUpdateS2CPacket toUpdatePacket() {
        return isBelt() ? BlockEntityUpdateS2CPacket.create(this, (entity, registries) -> beltView.packet(false)) : null;
    }
    @Override public NbtCompound toInitialChunkDataNbt(RegistryWrapper.WrapperLookup registries) {
        if (!isBelt()) return new NbtCompound();
        if (!frozen()) beltView.publish(state.identity, state.items, false);
        return beltView.packet(true);
    }
    public boolean hasBeltRenderCargo() { return beltView.hasCargo(); }
    public ItemStack beltRenderStack(int slot) { return beltView.stack(slot); }
    public int beltRenderFromSlot(int slot) { return beltView.fromSlot(slot); }
    public long beltRenderReceivedTick() { return beltView.receivedTick(); }
    public int beltRenderDurationTicks() { return beltView.duration(); }
    @Override protected void writeNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        super.writeNbt(nbt, registries);
        // Native inventory compounds avoid putting all components into one 65,535-byte NBT string.
        nbt.putString("GenesisFactory", state.encodeMetadata(registries));
        var contents = new NbtCompound(); Inventories.writeNbt(contents, state.items, registries);
        nbt.put("FactoryItems", contents);
    }
    @Override protected void readNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        if (nbt.contains("GenesisBeltView")) {
            beltView.read(nbt, world == null ? 0 : world.getTime()); return;
        }
        super.readNbt(nbt, registries);
        if (nbt.contains("GenesisFactory")) state = FactoryNodeState.decode(nbt.getString("GenesisFactory"), registries);
        if (nbt.contains("FactoryItems")) {
            Inventories.readNbt(nbt.getCompound("FactoryItems"), state.items, registries);
            state.validate();
        }
    }
}
