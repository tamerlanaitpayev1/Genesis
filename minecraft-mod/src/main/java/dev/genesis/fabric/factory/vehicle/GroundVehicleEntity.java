package dev.genesis.fabric.factory.vehicle;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.factory.FactoryContent;
import net.minecraft.entity.*;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.data.DataTracker;
import net.minecraft.entity.data.TrackedData;
import net.minecraft.entity.data.TrackedDataHandlerRegistry;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventories;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.*;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.NamedScreenHandlerFactory;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.*;
import java.util.*;

/** Own server-driven vehicle: real cargo, fuel and position share ordinary entity NBT. */
public final class GroundVehicleEntity extends Entity implements Inventory, NamedScreenHandlerFactory {
    public static final int FUEL_SLOT = 24, REPAIR_SLOT = 26, FUEL_CAPACITY = 16000, FUEL_PER_MOVE = 8, MAX_WAYPOINTS = 16;
    public static final float MAX_HEALTH = 100;
    private static final TrackedData<Integer> FUEL = DataTracker.registerData(GroundVehicleEntity.class, TrackedDataHandlerRegistry.INTEGER);
    private static final TrackedData<Float> HEALTH = DataTracker.registerData(GroundVehicleEntity.class, TrackedDataHandlerRegistry.FLOAT);
    private DefaultedList<ItemStack> items = DefaultedList.ofSize(27, ItemStack.EMPTY);
    private final ArrayList<BlockPos> waypoints = new ArrayList<>();
    private boolean automatic, destroyed, invalid;
    private NbtCompound invalidPayload;
    private long nextRepair;
    private VehiclePath search;
    private List<BlockPos> route = List.of();
    private int routeIndex, blockedTicks;
    private String reason = "parked";
    private int interpolationSteps;
    private double targetX, targetY, targetZ;
    private float targetYaw;

    public GroundVehicleEntity(EntityType<? extends GroundVehicleEntity> type, net.minecraft.world.World world) { super(type, world); }
    @Override protected void initDataTracker(DataTracker.Builder builder) { builder.add(FUEL, 0); builder.add(HEALTH, MAX_HEALTH); }
    public int fuelEnergy() { return dataTracker.get(FUEL); }
    public float vehicleHealth() { return dataTracker.get(HEALTH); }
    public int cargoCount() { int count = 0; for (ItemStack item : items) count += item.getCount(); return count; }
    public boolean autopilot() { return automatic; }
    public List<BlockPos> waypoints() { return List.copyOf(waypoints); }
    public String status() { return "health=" + vehicleHealth() + "/100; fuel=" + fuelEnergy() + "/16000; cargo=" + cargoCount()
            + "; waypoints=" + waypoints.size() + "; " + (invalid ? "invalid saved state; stopped" : reason); }
    @Override public boolean isLogicalSideForUpdatingMovement() { return !getWorld().isClient; }
    @Override public LivingEntity getControllingPassenger() { return getFirstPassenger() instanceof PlayerEntity player ? player : null; }
    @Override protected boolean canAddPassenger(Entity passenger) { return !hasPassengers() && passenger instanceof PlayerEntity; }
    @Override public boolean isCollidable() { return !isRemoved(); }
    @Override public boolean collidesWith(Entity entity) { return !isConnectedThroughVehicle(entity) && entity.isCollidable(); }
    @Override public boolean canHit() { return !isRemoved(); }
    @Override public boolean isPushable() { return false; }
    @Override public void pushAwayFrom(Entity entity) { }
    @Override public float getStepHeight() { return 0.6f; }
    @Override protected Vec3d getPassengerAttachmentPos(Entity passenger, EntityDimensions dimensions, float scaleFactor) { return new Vec3d(0, 0.8, 0); }

    boolean needsTick() {
        return !invalid && !destroyed && !isRemoved() && (automatic || getControllingPassenger() != null
                || !isOnGround() || getVelocity().lengthSquared() > 0.00001 || vehicleHealth() < MAX_HEALTH && plain(items.get(REPAIR_SLOT), "genesis:repair_pack"));
    }
    public void addWaypoint(BlockPos pos) {
        if (!(getWorld() instanceof ServerWorld world) || invalid) throw new IllegalArgumentException("Vehicle is unavailable");
        if (waypoints.size() >= MAX_WAYPOINTS) throw new IllegalArgumentException("At most sixteen waypoints");
        if (getBlockPos().getY() != pos.getY() || getBlockPos().getManhattanDistance(pos) > 64 || !VehicleRuntime.driveable(world, this, pos))
            throw new IllegalArgumentException("Choose a loaded, clear flat driving surface within 64 blocks at the vehicle's feet height");
        waypoints.add(pos.toImmutable());
    }
    public void startAutopilot() { if (invalid || waypoints.isEmpty()) throw new IllegalArgumentException("Add a loaded waypoint first"); automatic = true; resetPath(); }
    public void pauseAutopilot() { automatic = false; resetPath(); setVelocity(Vec3d.ZERO); reason = "autopilot paused"; }
    public void clearWaypoints() { pauseAutopilot(); waypoints.clear(); }
    private void resetPath() { search = null; route = List.of(); routeIndex = 0; blockedTicks = 0; }
    void plan(TickBudget budget) {
        if (!(getWorld() instanceof ServerWorld world) || !automatic || waypoints.isEmpty() || invalid) return;
        if (!VehicleRuntime.loaded(world, getBoundingBox())) { reason = "unloaded footprint"; return; }
        if (routeIndex < route.size()) return;
        if (search == null) search = new VehiclePath(getBlockPos(), waypoints.getFirst());
        search.advance(world, this, budget);
        if (!search.finished()) { reason = "bounded path search"; return; }
        route = search.result(); routeIndex = 0;
        if (route.isEmpty() && !getBlockPos().equals(waypoints.getFirst())) {
            reason = "no loaded flat route within 128 cells; restart after clearing the obstacle"; automatic = false; resetPath();
        }
    }
    @Override public void tick() {
        if (getWorld().isClient) { clientTick(); return; }
        if (!(getWorld() instanceof ServerWorld world) || invalid || destroyed || !VehicleRuntime.admitted(this)
                || !VehicleRuntime.loaded(world, getBoundingBox().stretch(getVelocity()).expand(0.6))) { setVelocity(Vec3d.ZERO); return; }
        super.tick();
        if (isRemoved() || destroyed) return;
        if (vehicleHealth() < MAX_HEALTH && world.getTime() >= nextRepair && getVelocity().horizontalLengthSquared() < 0.0001
                && plain(items.get(REPAIR_SLOT), "genesis:repair_pack")) {
            items.get(REPAIR_SLOT).decrement(1); dataTracker.set(HEALTH, Math.min(MAX_HEALTH, vehicleHealth() + 25)); nextRepair = world.getTime() + 20;
        }
        float forward = 0, turn = 0;
        if (getControllingPassenger() instanceof PlayerEntity driver) {
            forward = finiteInput(driver.forwardSpeed); turn = finiteInput(driver.sidewaysSpeed);
            if (automatic && (Math.abs(forward) > 0.01 || Math.abs(turn) > 0.01)) { automatic = false; resetPath(); reason = "manual driving"; }
        }
        if (automatic) {
            BlockPos target = routeIndex < route.size() ? route.get(routeIndex) : waypoints.isEmpty() ? null : waypoints.getFirst();
            if (target == null || search == null || !search.finished()) { setVelocity(Vec3d.ZERO); return; }
            if (!VehicleRuntime.driveable(world, this, target)) { resetPath(); setVelocity(Vec3d.ZERO); reason = "route changed; replanning"; return; }
            double dx = target.getX() + 0.5 - getX(), dz = target.getZ() + 0.5 - getZ(), distance = Math.sqrt(dx * dx + dz * dz);
            if (distance < 0.32) {
                if (routeIndex < route.size()) routeIndex++;
                if (target.equals(waypoints.getFirst())) { waypoints.removeFirst(); resetPath(); automatic = !waypoints.isEmpty(); reason = "waypoint reached"; }
                setVelocity(Vec3d.ZERO); return;
            }
            float desired = (float) Math.toDegrees(Math.atan2(-dx, dz)), difference = MathHelper.wrapDegrees(desired - getYaw());
            turn = -MathHelper.clamp(difference / 4, -1, 1); forward = Math.abs(difference) < 50 ? 1 : 0;
        }
        boolean powered = Math.abs(forward) > 0.01 || Math.abs(turn) > 0.01;
        float plannedYaw = powered ? MathHelper.wrapDegrees(getYaw() - turn * 4) : getYaw();
        double angle = Math.toRadians(plannedYaw), speed = forward > 0 ? 0.18 * forward : 0.08 * forward;
        Vec3d previous = getVelocity();
        double x = powered ? -Math.sin(angle) * speed : previous.x * 0.65, z = powered ? Math.cos(angle) * speed : previous.z * 0.65;
        double y = hasNoGravity() ? previous.y : Math.max(-0.8, previous.y - 0.04);
        Vec3d motion = new Vec3d(x, y, z);
        if (!VehicleRuntime.loaded(world, getBoundingBox().stretch(motion).expand(0.6))) { setVelocity(Vec3d.ZERO); reason = "next chunk is unloaded"; return; }
        if (powered && !payMovement()) { setVelocity(Vec3d.ZERO); reason = "fuel required in slot 25"; return; }
        if (powered) setYaw(plannedYaw);
        setVelocity(motion); move(MovementType.SELF, motion);
        setVelocity(horizontalCollision ? 0 : x, isOnGround() ? 0 : y * 0.98, horizontalCollision ? 0 : z); velocityModified = true;
        if (automatic && horizontalCollision && ++blockedTicks >= 10) { resetPath(); reason = "collision; replanning"; }
        else if (!horizontalCollision) { blockedTicks = 0; if (powered) reason = automatic ? "autopilot moving" : "manual driving"; }
    }
    private static float finiteInput(float value) { return Float.isFinite(value) ? MathHelper.clamp(value, -1, 1) : 0; }
    private boolean payMovement() {
        if (fuelEnergy() < FUEL_PER_MOVE) {
            ItemStack input = items.get(FUEL_SLOT); int value = plain(input, "minecraft:coal") || plain(input, "minecraft:charcoal") ? 8000
                    : plain(input, "genesis:fuel_canister") ? 16000 : 0;
            if (value == 0 || fuelEnergy() + value > FUEL_CAPACITY) return false;
            if (value == 16000) {
                ItemStack empty = new ItemStack(Registries.ITEM.get(net.minecraft.util.Identifier.of("genesis", "empty_canister"))); int output = -1;
                for (int i = 0; i < 24; i++) if (items.get(i).isEmpty() || ItemStack.areItemsAndComponentsEqual(items.get(i), empty) && items.get(i).getCount() < 64) { output = i; break; }
                if (output < 0) return false;
                if (items.get(output).isEmpty()) items.set(output, empty); else items.get(output).increment(1);
            }
            input.decrement(1); dataTracker.set(FUEL, fuelEnergy() + value);
        }
        dataTracker.set(FUEL, fuelEnergy() - FUEL_PER_MOVE); return true;
    }
    private static boolean plain(ItemStack item, String id) {
        return !item.isEmpty() && Registries.ITEM.getId(item.getItem()).toString().equals(id)
                && ItemStack.areItemsAndComponentsEqual(item, new ItemStack(item.getItem()));
    }
    @Override public ActionResult interact(PlayerEntity player, Hand hand) {
        if (hand != Hand.MAIN_HAND) return ActionResult.PASS;
        if (getWorld().isClient) return ActionResult.SUCCESS;
        if (invalid || isRemoved()) return ActionResult.FAIL;
        if (Registries.ITEM.getId(player.getStackInHand(hand).getItem()).toString().equals("genesis:wrench")) {
            if (hasPassengers() || !isEmpty() || fuelEnergy() != 0 || vehicleHealth() != MAX_HEALTH || getVelocity().lengthSquared() > 0.001) {
                player.sendMessage(Text.literal("Empty, park, fully repair and use up the vehicle's fuel before dismantling"), true); return ActionResult.FAIL;
            }
            destroyed = true; VehicleRuntime.forget(this); discard();
            ItemStack chassis = new ItemStack(FactoryContent.ITEMS.get("utility_vehicle"));
            if (hasCustomName()) chassis.set(net.minecraft.component.DataComponentTypes.CUSTOM_NAME, getCustomName());
            player.getStackInHand(hand).damage(1, player, LivingEntity.getSlotForHand(hand));
            if (!player.getInventory().insertStack(chassis)) player.dropItem(chassis, false); return ActionResult.CONSUME;
        }
        if (player.isSneaking()) { player.openHandledScreen(this); player.sendMessage(Text.literal(status() + "; slots 1-24 cargo, 25 fuel, 26 spare, 27 repair"), true); return ActionResult.CONSUME; }
        return player.startRiding(this) ? ActionResult.CONSUME : ActionResult.PASS;
    }
    @Override public boolean damage(DamageSource source, float amount) {
        if (getWorld().isClient || destroyed || invalid || isRemoved() || isInvulnerableTo(source) || !Float.isFinite(amount) || amount <= 0) return false;
        dataTracker.set(HEALTH, Math.max(0, vehicleHealth() - amount)); scheduleVelocityUpdate();
        if (vehicleHealth() == 0) {
            destroyed = true; removeAllPassengers(); VehicleRuntime.forget(this);
            for (int i = 0; i < items.size(); i++) { ItemStack stack = items.get(i); items.set(i, ItemStack.EMPTY); if (!stack.isEmpty()) dropStack(stack); }
            dropStack(new ItemStack(FactoryContent.ITEMS.get("steel_plate"), 2)); discard();
        }
        return true;
    }
    @Override public boolean handleFallDamage(float distance, float multiplier, DamageSource source) {
        return distance > 3 && damage(source, (distance - 3) * 5 * multiplier);
    }
    @Override protected void writeCustomDataToNbt(NbtCompound nbt) {
        if (invalid && invalidPayload != null) { nbt.put("GenesisVehicle", invalidPayload.copy()); return; }
        var state = new NbtCompound(); state.putInt("version", 1); state.putInt("fuel", fuelEnergy()); state.putFloat("health", vehicleHealth());
        state.putBoolean("automatic", automatic); state.putBoolean("destroyed", destroyed); state.putLong("nextRepair", nextRepair);
        Inventories.writeNbt(state, items, getRegistryManager()); var points = new NbtList();
        for (BlockPos pos : waypoints) points.add(new NbtIntArray(new int[]{pos.getX(), pos.getY(), pos.getZ()}));
        state.put("waypoints", points); nbt.put("GenesisVehicle", state);
    }
    @Override protected void readCustomDataFromNbt(NbtCompound nbt) {
        NbtCompound state = nbt.getCompound("GenesisVehicle");
        try {
            if (!state.contains("version", NbtElement.INT_TYPE) || state.getInt("version") != 1 || !state.contains("fuel", NbtElement.INT_TYPE)
                    || state.getInt("fuel") < 0 || state.getInt("fuel") > FUEL_CAPACITY || state.getInt("fuel") % FUEL_PER_MOVE != 0
                    || !state.contains("health", NbtElement.FLOAT_TYPE) || !Float.isFinite(state.getFloat("health")) || state.getFloat("health") < 0 || state.getFloat("health") > MAX_HEALTH
                    || state.getLong("nextRepair") < 0) throw new IllegalArgumentException("Invalid vehicle scalar state");
            var loaded = DefaultedList.ofSize(27, ItemStack.EMPTY); var list = state.getList("Items", NbtElement.COMPOUND_TYPE); var seen = new HashSet<Integer>();
            if (list.size() > 27) throw new IllegalArgumentException("Too many vehicle items");
            for (int i = 0; i < list.size(); i++) {
                var entry = list.getCompound(i); int slot = entry.getByte("Slot") & 255;
                ItemStack stack = ItemStack.fromNbt(getRegistryManager(), entry).orElseThrow();
                if (slot >= 27 || !seen.add(slot) || stack.isEmpty() || stack.getCount() > Math.min(64, stack.getMaxCount())) throw new IllegalArgumentException("Invalid vehicle inventory");
                loaded.set(slot, stack);
            }
            var points = state.getList("waypoints", NbtElement.INT_ARRAY_TYPE); if (points.size() > MAX_WAYPOINTS) throw new IllegalArgumentException("Too many waypoints");
            var restoredPoints = new ArrayList<BlockPos>();
            for (int i = 0; i < points.size(); i++) {
                int[] position = points.getIntArray(i); if (position.length != 3 || Math.abs((long) position[0]) > 30_000_000 || Math.abs((long) position[2]) > 30_000_000 || Math.abs((long) position[1]) > 4096)
                    throw new IllegalArgumentException("Invalid vehicle waypoint");
                restoredPoints.add(new BlockPos(position[0], position[1], position[2]));
            }
            items = loaded; dataTracker.set(FUEL, state.getInt("fuel")); dataTracker.set(HEALTH, state.getFloat("health"));
            automatic = state.getBoolean("automatic"); destroyed = state.getBoolean("destroyed"); nextRepair = state.getLong("nextRepair");
            waypoints.clear(); waypoints.addAll(restoredPoints); if (automatic && waypoints.isEmpty()) throw new IllegalArgumentException("Autopilot without a destination");
            invalid = false; invalidPayload = null; resetPath();
        } catch (RuntimeException malformed) { invalid = true; invalidPayload = state.copy(); automatic = false; setVelocity(Vec3d.ZERO); }
    }
    @Override public void updateTrackedPositionAndAngles(double x, double y, double z, float yaw, float pitch, int steps) {
        targetX = x; targetY = y; targetZ = z; targetYaw = yaw; interpolationSteps = Math.min(10, Math.max(1, steps));
    }
    private void clientTick() {
        if (interpolationSteps > 0) {
            setPosition(getX() + (targetX - getX()) / interpolationSteps, getY() + (targetY - getY()) / interpolationSteps, getZ() + (targetZ - getZ()) / interpolationSteps);
            setYaw(getYaw() + MathHelper.wrapDegrees(targetYaw - getYaw()) / interpolationSteps); interpolationSteps--;
        }
    }
    @Override public int size() { return items.size(); }
    @Override public boolean isEmpty() { return items.stream().allMatch(ItemStack::isEmpty); }
    @Override public ItemStack getStack(int slot) { return invalid || destroyed ? ItemStack.EMPTY : items.get(slot); }
    @Override public ItemStack removeStack(int slot, int amount) { return invalid || destroyed ? ItemStack.EMPTY : Inventories.splitStack(items, slot, amount); }
    @Override public ItemStack removeStack(int slot) { return invalid || destroyed ? ItemStack.EMPTY : Inventories.removeStack(items, slot); }
    @Override public void setStack(int slot, ItemStack stack) {
        if (invalid || destroyed) return;
        if (!stack.isEmpty() && stack.getCount() > Math.min(64, stack.getMaxCount())) throw new IllegalArgumentException("Oversized vehicle item stack");
        items.set(slot, stack);
    }
    @Override public void markDirty() { }
    @Override public boolean isValid(int slot, ItemStack stack) { return !invalid && !destroyed && slot >= 0 && slot < 27; }
    @Override public boolean canPlayerUse(PlayerEntity player) { return !invalid && !destroyed && !isRemoved() && player.squaredDistanceTo(this) <= 64; }
    @Override public void clear() { if (!invalid && !destroyed) items.clear(); }
    @Override public Text getDisplayName() { return hasCustomName() ? getCustomName() : Text.translatable("entity.genesis.utility_vehicle"); }
    @Override public ScreenHandler createMenu(int syncId, PlayerInventory inventory, PlayerEntity player) { return GenericContainerScreenHandler.createGeneric9x3(syncId, inventory, this); }
}
