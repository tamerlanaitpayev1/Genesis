package dev.genesis.fabric.factory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.core.factory.ResearchPlanner;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ArrayPropertyDelegate;
import net.minecraft.screen.PropertyDelegate;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Open-menu-only telemetry. Button IDs name catalog entries, never client-provided state or commands. */
public final class FactoryMachineScreenHandler extends ScreenHandler {
    public static final int WIDTH = 310, HEIGHT = 232, SELECT_BASE = 100, CLEAR = 1;
    public static final List<String> KINDS = FactoryContent.NODES.keySet().stream().sorted().toList();
    public static final List<String> TECHNOLOGIES = ResearchCatalog.all().keySet().stream().sorted().toList();
    public static final List<String> CHOICES;
    private static final Map<String, List<String>> CHOICES_BY_KIND;
    public static final List<String> FLUIDS = List.of("water", "steam", "crude_oil", "heavy_oil", "light_oil", "petroleum", "lubricant", "sulfuric_acid");
    public static final List<String> REASONS = List.of("scheduled", "checkpoint_pending", "session_stopped", "unavailable",
            "redstone_stopped", "damaged", "adjacent_gate_closed", "signal_pending", "signal_gate_closed",
            "inventory_gate_pending", "inventory_gate_closed", "recipe_missing", "recipe_wrong_machine", "research_missing",
            "container_ready", "ingredient_missing", "fluid_missing", "fluid_output_full", "inspection_pending", "output_full",
            "job_ready_to_start", "processing", "power_pending", "energy_missing", "ready", "carrying", "delivery_invalid",
            "delivery_unloaded", "delivery_ready", "delivery_blocked", "waiting", "save_failed", "research_done", "science_missing",
            "voltage_mismatch", "voltage_network", "transformer_buffer_full", "transformer_cooling", "transformer_input_missing", "transformer_ready");
    private static final Set<String> AUX_ITEMS = Set.of("speed_module", "efficiency_module", "productivity_module",
            "logistic_robot", "construction_robot", "blueprint", "uranium_fuel_cell", "fuel_canister");
    private static final int KIND = 0, SELECTED = 1, TECH_MASK = 2, REASON = 3, ENERGY = 4, TOTAL_FLUID = 6,
            REMAINING = 7, HEAT = 8, FLUID_START = 10, DAMAGE = 18, WORKING = 19, PAID = 20, COST = 21, EDITABLE = 22, COUNT = 23;
    private final Inventory inventory;
    private final PlayerEntity viewer;
    private final FactoryNodeEntity entity;
    private final String identity;
    private final DefaultedList<ItemStack> confirmedItems = DefaultedList.ofSize(27, ItemStack.EMPTY);
    private final PropertyDelegate properties = new ArrayPropertyDelegate(COUNT);
    private FactorySession session;
    // Presentation only: each client menu can hide its device slots. Never saved or synchronized.
    private boolean machineSlotsVisible = true;
    private long nextRefresh = Long.MIN_VALUE, nextInspection = Long.MIN_VALUE, nextAction = Long.MIN_VALUE;

    static {
        var ids = new ArrayList<>(FactoryCatalog.all().keySet()); ids.addAll(TECHNOLOGIES); ids.sort(String::compareTo); CHOICES = List.copyOf(ids);
        var choices = new java.util.LinkedHashMap<String, List<String>>();
        for (String kind : KINDS) choices.put(kind, FactoryRuntime.choices(kind));
        CHOICES_BY_KIND = Map.copyOf(choices);
    }
    public FactoryMachineScreenHandler(int syncId, PlayerInventory player) { this(syncId, player, new SimpleInventory(27), null); }
    public FactoryMachineScreenHandler(int syncId, PlayerInventory player, FactoryNodeEntity entity) { this(syncId, player, entity, null); }
    /** Explicit session supports isolated controller tests; normal screens resolve the world's shared session. */
    public FactoryMachineScreenHandler(int syncId, PlayerInventory player, Inventory inventory, FactorySession session) {
        super(FactoryContent.MACHINE_SCREEN, syncId);
        checkSize(inventory, 27); this.inventory = inventory; viewer = player.player;
        entity = inventory instanceof FactoryNodeEntity node ? node : null; identity = entity == null ? "" : entity.identity(); this.session = session;
        inventory.onOpen(viewer); addProperties(properties);
        for (int row = 0; row < 3; row++) for (int index = 0; index < 9; index++)
            addSlot(new MachineSlot(row * 9 + index, 8 + row * 60 + index % 3 * 18, 44 + index / 3 * 18));
        for (int row = 0; row < 3; row++) for (int column = 0; column < 9; column++)
            addSlot(new Slot(player, column + row * 9 + 9, 8 + column * 18, 144 + row * 18));
        for (int column = 0; column < 9; column++) addSlot(new Slot(player, column, 8 + column * 18, 204));
        refresh(true);
        // Seed the display before the initial vanilla full sync; a protected constructor starts hidden.
        for (int i = 0; i < 27; i++) visibleStack(i);
    }
    public Inventory inventory() { return inventory; }
    public void setMachineSlotsVisible(boolean visible) { machineSlotsVisible = visible; }
    public String kind() { int index = properties.get(KIND) - 1; return index >= 0 && index < KINDS.size() ? KINDS.get(index) : ""; }
    public String selection() { int index = properties.get(SELECTED) - 1; return index >= 0 && index < CHOICES.size() ? CHOICES.get(index) : ""; }
    public List<String> choices() { return CHOICES_BY_KIND.getOrDefault(kind(), List.of()); }
    public String reason() { int index = properties.get(REASON); return index >= 0 && index < REASONS.size() ? REASONS.get(index) : "unavailable"; }
    public int energy() { return integer(ENERGY); }
    public int heat() { return integer(HEAT); }
    public int totalFluid() { return properties.get(TOTAL_FLUID); }
    public int fluid(int index) { return index >= 0 && index < FLUIDS.size() ? properties.get(FLUID_START + index) : 0; }
    public int remainingTicks() { return properties.get(REMAINING); }
    public int damage() { return properties.get(DAMAGE); }
    public boolean working() { return properties.get(WORKING) != 0; }
    public int paidScience() { return properties.get(PAID); }
    public int totalScience() { return properties.get(COST); }
    public boolean editable() { return properties.get(EDITABLE) != 0; }
    public boolean unlocked(String technology) { int index = TECHNOLOGIES.indexOf(technology); return index >= 0 && (properties.get(TECH_MASK) & 1 << index) != 0; }
    public boolean selectable(String id) {
        if (!choices().contains(id)) return false;
        if (kind().equals("lab")) { var tech = ResearchCatalog.technology(id).orElseThrow(); return !unlocked(id) && tech.prerequisites().stream().allMatch(this::unlocked); }
        var recipe = FactoryCatalog.recipe(id).orElseThrow(); return recipe.requiredTechnology() == null || unlocked(recipe.requiredTechnology());
    }
    public static int buttonFor(String id) { int index = CHOICES.indexOf(id); return index < 0 ? -1 : SELECT_BASE + index; }
    private int integer(int index) { return (properties.get(index) & 0xffff) | (properties.get(index + 1) & 0xffff) << 16; }
    private void integer(int index, int value) { properties.set(index, value & 0xffff); properties.set(index + 1, value >>> 16); }
    private void reason(String reason) { properties.set(REASON, Math.max(0, REASONS.indexOf(reason))); }
    private boolean attached(PlayerEntity player) {
        if (entity == null) return player == viewer;
        return player == viewer && entity.getWorld() == player.getWorld() && !entity.isRemoved()
                && player.getWorld().isChunkLoaded(entity.getPos()) && player.getWorld().getBlockEntity(entity.getPos()) == entity
                && identity.equals(entity.identity()) && player.squaredDistanceTo(Vec3d.ofCenter(entity.getPos())) <= 64;
    }
    private boolean mutable(PlayerEntity player) {
        if (!attached(player) || player.isSpectator()) return false;
        if (entity == null) return editable();
        return entity.getWorld() instanceof ServerWorld && !blocked();
    }
    private boolean blocked() {
        return entity != null && entity.getWorld() instanceof ServerWorld world
                && (LiveInventoryProtection.isProtected(world, entity.getPos()) || WorldMutationProtection.isProtected(world, entity.getPos())
                || !FactorySession.neighborhoodLoaded(world, entity.getPos()));
    }
    private ItemStack visibleStack(int index) {
        if (entity != null && entity.getWorld() instanceof ServerWorld world
                && (entity.isRemoved() || !identity.equals(entity.identity()) || !world.isChunkLoaded(entity.getPos())
                || LiveInventoryProtection.isProtected(world, entity.getPos()) || WorldMutationProtection.isProtected(world, entity.getPos())))
            // Mutations are rejected by onSlotClick/quickMove and slot permissions while frozen.
            // Reuse this display value; vanilla copies only when its tracked/network value changes.
            return confirmedItems.get(index);
        ItemStack current = inventory.getStack(index);
        if (entity != null && !ItemStack.areEqual(confirmedItems.get(index), current)) confirmedItems.set(index, current.copy());
        return current;
    }
    @Override public boolean canUse(PlayerEntity player) { return attached(player); }
    @Override public void onSlotClick(int slot, int button, SlotActionType type, PlayerEntity player) {
        if (mutable(player)) super.onSlotClick(slot, button, type, player);
    }
    @Override public void sendContentUpdates() { refresh(false); super.sendContentUpdates(); }
    private FactorySession session(ServerWorld world) throws IOException { if (session == null) session = FactoryRuntime.session(world); return session; }
    private void refresh(boolean force) {
        if (entity == null || !(entity.getWorld() instanceof ServerWorld world)) return;
        properties.set(EDITABLE, mutable(viewer) ? 1 : 0);
        if (!attached(viewer)) { reason("unavailable"); return; }
        if (blocked()) { reason("checkpoint_pending"); return; }
        long now = world.getTime(); if (!force && now < nextRefresh) return; nextRefresh = now + 10;
        try {
            var current = entity.snapshot(); var controller = session(world); ResearchPlanner.State research = controller.researchView();
            String kind = FactoryContent.kind(entity.getCachedState());
            properties.set(KIND, KINDS.indexOf(kind) + 1); properties.set(SELECTED, CHOICES.indexOf(current.recipe) + 1);
            int mask = 0; for (int i = 0; i < TECHNOLOGIES.size(); i++) if (research.unlocked().contains(TECHNOLOGIES.get(i))) mask |= 1 << i;
            properties.set(TECH_MASK, mask); integer(ENERGY, current.energy); properties.set(TOTAL_FLUID, current.fluidAmount());
            properties.set(REMAINING, (int) Math.min(32767, Math.max(0, current.readyAt - now)));
            integer(HEAT, FactoryThermal.storedHeat(current)); properties.set(DAMAGE, FactoryDefense.damage(current)); properties.set(WORKING, current.job.isEmpty() ? 0 : 1);
            for (int i = 0; i < FLUIDS.size(); i++) properties.set(FLUID_START + i, current.fluids.getOrDefault("genesis:" + FLUIDS.get(i), 0));
            properties.set(PAID, research.paid().getOrDefault(current.recipe, java.util.Map.of()).values().stream().mapToInt(Integer::intValue).sum());
            properties.set(COST, ResearchCatalog.technology(current.recipe).map(t -> t.scienceCost().values().stream().mapToInt(Integer::intValue).sum()).orElse(0));
            if (!force && now < nextInspection) return;
            var runtime = PerformanceRuntime.forServer(world.getServer());
            if (!runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION)) { reason("inspection_pending"); return; }
            nextInspection = now + 20;
            reason(FactoryInspector.inspect(controller, entity.getPos(), runtime).reason());
            if (kind.equals("lab") && (reason().equals("scheduled") || reason().equals("waiting"))) {
                var tech = ResearchCatalog.technology(current.recipe).orElse(null);
                if (tech == null) reason("recipe_missing");
                else if (research.unlocked().contains(tech.id())) reason("research_done");
                else if (!research.unlocked().containsAll(tech.prerequisites())) reason("research_missing");
                else if (ResearchPlanner.contribute(research, tech.id(), FactorySession.counts(current.items, FactoryProduction.INPUT), 1).isEmpty()) reason("science_missing");
            }
        } catch (IOException | RuntimeException error) { reason("unavailable"); }
    }
    @Override public boolean onButtonClick(PlayerEntity player, int button) {
        if (entity == null || !(entity.getWorld() instanceof ServerWorld world) || !mutable(player) || world.getTime() < nextAction) return false;
        String kind = FactoryContent.kind(entity.getCachedState()); List<String> choices = CHOICES_BY_KIND.getOrDefault(kind, List.of());
        if (choices.isEmpty()) return false;
        String selected;
        if (button == CLEAR) selected = "";
        else { int index = button - SELECT_BASE; if (index < 0 || index >= CHOICES.size()) return false; selected = CHOICES.get(index); if (!choices.contains(selected)) return false; }
        try {
            var controller = session(world); if (controller.pending()) return false;
            var research = controller.researchView();
            if (!selected.isEmpty()) {
                if (kind.equals("lab")) { var tech = ResearchCatalog.technology(selected).orElseThrow(); if (research.unlocked().contains(selected) || !research.unlocked().containsAll(tech.prerequisites())) return false; }
                else { var recipe = FactoryCatalog.recipe(selected).orElseThrow(); if (recipe.requiredTechnology() != null && !research.unlocked().contains(recipe.requiredTechnology())) return false; }
            }
            nextAction = world.getTime() + 5;
            if (entity.snapshot().recipe.equals(selected) && !kind.equals("lab")) return true;
            controller.configure(entity.getPos(), node -> {
                if (!node.identity.equals(identity)) throw new IllegalArgumentException("Replaced machine");
                node.recipe = selected; FactoryProduction.clearJob(node);
                if (kind.equals("lab")) { var module = new JsonObject(); module.addProperty("version", 1); var queue = new JsonArray(); if (!selected.isEmpty()) queue.add(selected); module.add("queue", queue); node.data.add("science", module); }
            });
            refresh(true); super.sendContentUpdates(); return true;
        } catch (IOException | RuntimeException error) { reason("save_failed"); return false; }
    }
    @Override public ItemStack quickMove(PlayerEntity player, int index) {
        if (!mutable(player) || index < 0 || index >= slots.size()) return ItemStack.EMPTY;
        Slot slot = slots.get(index); if (!slot.hasStack() || !slot.canTakeItems(player)) return ItemStack.EMPTY;
        ItemStack original = slot.getStack(), copy = original.copy();
        boolean moved;
        if (index < 27) moved = insertItem(original, 27, 63, true);
        else {
            String kind = kind(); String path = Registries.ITEM.getId(original.getItem()).getPath();
            int start = FactoryChestRoles.CHESTS.contains(kind) || kind.equals("train_station") ? 0
                    : AUX_ITEMS.contains(path) || path.equals("coal") || path.equals("charcoal") || path.equals("repair_pack") ? 18 : 0;
            int end = FactoryChestRoles.CHESTS.contains(kind) || kind.equals("train_station") ? 27 : start + 9;
            moved = insertItem(original, start, end, false);
        }
        if (!moved) return ItemStack.EMPTY;
        if (original.isEmpty()) slot.setStack(ItemStack.EMPTY); else slot.markDirty();
        return copy;
    }
    /** Both merge passes check permissions; vanilla's occupied-slot merge skips canInsert. */
    @Override protected boolean insertItem(ItemStack stack, int start, int end, boolean reverse) {
        boolean changed = false;
        for (int pass = 0; pass < 2 && !stack.isEmpty(); pass++) {
            for (int i = reverse ? end - 1 : start; i >= start && i < end && !stack.isEmpty(); i += reverse ? -1 : 1) {
                Slot slot = slots.get(i); if (!slot.canInsert(stack)) continue; ItemStack current = slot.getStack();
                if (pass == 0 ? current.isEmpty() : !current.isEmpty()) continue;
                if (!current.isEmpty() && !ItemStack.areItemsAndComponentsEqual(current, stack)) continue;
                int count = Math.min(stack.getCount(), Math.max(0, Math.min(slot.getMaxItemCount(stack), stack.getMaxCount()) - current.getCount()));
                if (count == 0) continue;
                if (current.isEmpty()) slot.setStack(stack.split(count)); else { current.increment(count); stack.decrement(count); slot.markDirty(); } changed = true;
            }
        }
        return changed;
    }
    @Override public void onClosed(PlayerEntity player) { super.onClosed(player); inventory.onClose(player); }
    private final class MachineSlot extends Slot {
        MachineSlot(int index, int x, int y) { super(FactoryMachineScreenHandler.this.inventory, index, x, y); }
        @Override public boolean isEnabled() { return machineSlotsVisible; }
        // Every vanilla publication path reads Slot.getStack, including syncState and rejected-click
        // resynchronization. Never expose a WAL after-image before its checkpoint is confirmed.
        @Override public ItemStack getStack() { return visibleStack(getIndex()); }
        @Override public boolean canInsert(ItemStack stack) { return mutable(viewer) && inventory.isValid(getIndex(), stack); }
        @Override public boolean canTakeItems(PlayerEntity player) { return mutable(player); }
        @Override public boolean canTakePartial(PlayerEntity player) { return canTakeItems(player); }
    }
}
