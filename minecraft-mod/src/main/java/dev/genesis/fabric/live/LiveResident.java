package dev.genesis.fabric.live;

import dev.genesis.core.runtime.TickBudget;
import net.minecraft.entity.EntityType;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LightningEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.entity.ai.pathing.EntityNavigation;
import net.minecraft.entity.ai.pathing.MobNavigation;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.hit.HitResult;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

/** Physical, navigable resident whose identity and inventory belong to the colony journal. */
public final class LiveResident extends VillagerEntity {
    private final String residentId;
    private final String residentName;
    private final MobNavigation probeNavigation;
    private BlockPos actionTarget;
    private double actionReach;
    private java.util.Set<BlockPos> actionObstacles = java.util.Set.of();
    private TickBudget pathBudget;
    private boolean pathDeferred;
    private String activityKey;
    private boolean physicalDeath;
    private java.util.function.BiConsumer<LiveResident, DamageSource> deathListener = (resident, source) -> { };
    private java.util.function.BiConsumer<LiveResident, DamageSource> damageListener = (resident, source) -> { };
    private boolean notifyingDamage;

    /** Death is different from discarding the transient projection on chunk unload or shutdown. */
    public boolean physicallyDead() {
        return physicalDeath || getHealth() <= 0 || getRemovalReason() == RemovalReason.KILLED;
    }

    public void setDeathListener(java.util.function.BiConsumer<LiveResident, DamageSource> listener) {
        deathListener = java.util.Objects.requireNonNull(listener);
    }

    public void setDamageListener(java.util.function.BiConsumer<LiveResident, DamageSource> listener) {
        damageListener = java.util.Objects.requireNonNull(listener);
    }

    public void setPathBudget(TickBudget budget) { this.pathBudget = budget; }
    public boolean pathDeferred() { return pathDeferred; }
    private boolean claimPath() {
        pathDeferred = pathBudget != null && !pathBudget.tryAcquire(TickBudget.Kind.PATH_PROBE);
        return !pathDeferred;
    }
    private boolean hasPathCapacity() {
        pathDeferred = pathBudget != null && pathBudget.remaining(TickBudget.Kind.PATH_PROBE) == 0;
        return !pathDeferred;
    }

    public LiveResident(ServerWorld world, String id, String name, Vec3d position) {
        super(EntityType.VILLAGER, world);
        residentId = id;
        residentName = name;
        // Vanilla findPathTo updates navigator target/cache even without starting movement.
        // Keep future-task probes isolated from the active task's route.
        probeNavigation = new MobNavigation(this, world) {
            @Override protected boolean isAtValidPosition() {
                return super.isAtValidPosition() || LiveResident.this.hasLoadedGroundSupport();
            }
        };
        probeNavigation.setCanPathThroughDoors(true);
        probeNavigation.setCanSwim(true);
        goalSelector.clear(goal -> true);
        targetSelector.clear(goal -> true);
        getBrain().clear();
        getBrain().forgetAll();
        setAiDisabled(false);
        setCanPickUpLoot(false);
        setInvulnerable(false);
        setPersistent();
        setCustomNameVisible(true);
        disableExperienceDropping();
        addCommandTag("genesis_live");
        addCommandTag("genesis_live_" + id);
        refreshPositionAndAngles(position.x, position.y, position.z, 0, 0);
        setActivity("idle");
    }

    @Override protected EntityNavigation createNavigation(World world) {
        return new MobNavigation(this, world) {
            @Override protected boolean isAtValidPosition() {
                return super.isAtValidPosition() || LiveResident.this.hasLoadedGroundSupport();
            }

            @Override protected void continueFollowingPath() {
                if (currentPath != null && !currentPath.isFinished()
                        && currentPath.getCurrentNodeIndex() == currentPath.getLength() - 1
                        && actionTarget != null && !LiveResident.this.nearAvoiding(actionTarget, actionReach, actionObstacles)) {
                    // Vanilla accepts the last node up to 0.45 blocks from its centre. An approach
                    // can be inside work reach while that stopping position is outside it. Leave
                    // the last step active: vanilla tick still drives MoveControl toward its centre.
                    checkTimeouts(getPos());
                    return;
                }
                super.continueFollowingPath();
            }
        };
    }

    public String residentId() { return residentId; }

    public void setActivity(String activity) {
        setActivityKey(ResidentNames.activityKey(activity));
    }

    /** Transient display context only; the colony journal remains the task authority. */
    public void setActivity(String task, String lastDecision, boolean paused, String waiting) {
        setActivityKey(ResidentNames.activityKey(task, lastDecision, paused, waiting));
    }

    private void setActivityKey(String activityKey) {
        if (activityKey.equals(this.activityKey)) return;
        this.activityKey = activityKey;
        Text name = residentName.startsWith("genesis.resident.") ? Text.translatable(residentName) : Text.literal(residentName);
        setCustomName(name.copy().append(Text.literal(" · ")).append(Text.translatable(activityKey))
                .styled(style -> style.withColor(LiveResidentAppearance.color(residentId))));
    }

    /** Returns false for a target without a loaded, walkable approach. Never teleports. */
    public boolean moveNear(BlockPos target, double speed) {
        return moveNear(target, speed, 2.4);
    }

    public boolean moveNear(BlockPos target, double speed, double reach) {
        return moveNearAvoiding(target, speed, reach, java.util.Set.of());
    }

    /** Reach the task from a position whose entire body fits the completed construction plan. */
    public boolean moveNearAvoiding(BlockPos target, double speed, double reach, java.util.Set<BlockPos> obstacles) {
        return moveNearAvoiding(target, speed, reach, obstacles, false);
    }

    /** A movement target is a place to stand, unlike a construction target that must remain empty. */
    public boolean moveToCell(BlockPos target, double speed) {
        pathDeferred = false;
        return getWorld() instanceof ServerWorld world && LiveAgentMovement.walkableCell(world, target)
                && moveNearAvoiding(target, speed, LiveAgentMovement.ARRIVAL_REACH, java.util.Set.of(), true);
    }

    private boolean moveNearAvoiding(BlockPos target, double speed, double reach,
                                    java.util.Set<BlockPos> obstacles, boolean occupyTarget) {
        pathDeferred = false;
        if (!hasPathCapacity()) return false;
        var approaches = approaches(target, reach, obstacles);
        if (occupyTarget && LiveAgentMovement.walkableCell((ServerWorld) getWorld(), target)) approaches.add(target);
        if (approaches.isEmpty()) return false;
        if (!claimPath()) return false;
        var navigation = getNavigation();
        // startMovingAlong keeps an equal cached path even when its node index is already finished.
        if (navigation.isIdle()) navigation.stop();
        var path = navigation.findPathTo(approaches, 0);
        if (path == null || !path.reachesTarget()) return false;
        actionTarget = target.toImmutable();
        actionReach = reach;
        actionObstacles = java.util.Set.copyOf(obstacles);
        return navigation.startMovingAlong(path, speed);
    }

    /** A path probe never moves the entity and never accepts a partial path. */
    public boolean canReach(BlockPos target, double reach) {
        return canReachAvoiding(target, reach, java.util.Set.of());
    }

    public boolean canReachAvoiding(BlockPos target, double reach, java.util.Set<BlockPos> obstacles) {
        pathDeferred = false;
        if (nearAvoiding(target, reach, obstacles)) return true;
        if (!hasPathCapacity()) return false;
        var approaches = approaches(target, reach, obstacles);
        if (approaches.isEmpty()) return false;
        if (!claimPath()) return false;
        var path = probeNavigation.findPathTo(approaches, 0);
        return path != null && path.reachesTarget();
    }

    public enum RouteResult { REACHABLE, UNREACHABLE, PENDING }

    /** Planning can use its own finite operator budget, or the shared budget during a live tick. */
    public RouteResult planningRoute(BlockPos target, double reach, TickBudget budget) {
        TickBudget previous = pathBudget;
        pathBudget = java.util.Objects.requireNonNull(budget);
        try {
            if (isRemoved()) return RouteResult.UNREACHABLE;
            if (canReach(target, reach)) return RouteResult.REACHABLE;
            return pathDeferred || !canPlanRoute() ? RouteResult.PENDING : RouteResult.UNREACHABLE;
        } finally { pathBudget = previous; }
    }

    /** Vanilla cannot calculate a ground path in mid-jump; that is not a blocked route. */
    public boolean canPlanRoute() {
        return isOnGround() || isTouchingWater() || isInLava() || hasVehicle() || hasLoadedGroundSupport();
    }

    private boolean hasLoadedGroundSupport() {
        // Pausing zeros velocity every tick, so a restored resident can stand on a full block
        // without another downward collision ever setting vanilla's onGround flag. Observe the
        // actual support for navigation only; never move the resident or manufacture that flag.
        double floorHeight = Math.rint(getY());
        if (Math.abs(getY() - floorHeight) > 1.0e-5 || getVelocity().y > 0) return false;
        BlockPos feet = BlockPos.ofFloored(getX(), floorHeight, getZ());
        ServerWorld world = (ServerWorld) getWorld();
        return LiveEcology.walkable(world, feet)
                && world.getBlockState(feet.down()).isSolidBlock(world, feet.down());
    }

    private java.util.Set<BlockPos> approaches(BlockPos target, double reach, java.util.Set<BlockPos> obstacles) {
        var result = new java.util.LinkedHashSet<BlockPos>();
        for (BlockPos feet : LiveEcology.workingPositions((ServerWorld) getWorld(), target, reach)) {
            Vec3d position = Vec3d.ofBottomCenter(feet);
            if (position.squaredDistanceTo(Vec3d.ofCenter(target)) <= reach * reach
                    && bodyClearAt(position, obstacles)
                    && visibleFrom(position.add(0, getStandingEyeHeight(), 0), target)) result.add(feet);
        }
        return result;
    }

    public boolean near(BlockPos target, double distance) {
        return squaredDistanceTo(Vec3d.ofCenter(target)) <= distance * distance && visibleFrom(getEyePos(), target);
    }

    public boolean nearAvoiding(BlockPos target, double distance, java.util.Set<BlockPos> obstacles) {
        return near(target, distance) && bodyClearAt(getPos(), obstacles);
    }

    private boolean bodyClearAt(Vec3d position, java.util.Set<BlockPos> obstacles) {
        var body = getBoundingBox().offset(position.subtract(getPos()));
        for (BlockPos cell : obstacles) if (body.intersects(new net.minecraft.util.math.Box(cell))) return false;
        return true;
    }

    private boolean visibleFrom(Vec3d eyes, BlockPos target) {
        BlockPos start = BlockPos.ofFloored(eyes);
        for (int x = Math.min(start.getX(), target.getX()) >> 4; x <= (Math.max(start.getX(), target.getX()) >> 4); x++) {
            for (int z = Math.min(start.getZ(), target.getZ()) >> 4; z <= (Math.max(start.getZ(), target.getZ()) >> 4); z++) {
                if (!getWorld().isChunkLoaded(x, z)) return false;
            }
        }
        // The upper log in a trunk can occlude its root's centre while the lower face
        // remains visible. Each sample must still hit the actual target, never its neighbor.
        for (double height : new double[] {0.5, 0.15, 0.85}) {
            Vec3d point = new Vec3d(target.getX() + 0.5, target.getY() + height, target.getZ() + 0.5);
            var hit = getWorld().raycast(new RaycastContext(eyes, point,
                    RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, this));
            if (hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(target)) return true;
        }
        return false;
    }

    public void freeze() {
        getNavigation().stop();
        actionTarget = null;
        actionReach = 0;
        actionObstacles = java.util.Set.of();
        setMovementSpeed(0);
        setVelocity(Vec3d.ZERO);
    }

    // MobEntity still ticks navigation and movement controls. Villager's brain would
    // independently farm, trade, eat and breed, creating a second resource authority.
    @Override protected void mobTick() { }
    @Override public boolean damage(DamageSource source, float amount) {
        float previousHealth = getHealth();
        boolean damaged = super.damage(source, amount);
        // Lethal damage is reported once by onDeath. Reentrant damage from a listener must
        // not recursively emit social reactions, and rejected/absorbed hits are not injuries.
        if (damaged && getHealth() < previousHealth && !physicallyDead() && !notifyingDamage) {
            notifyingDamage = true;
            try { damageListener.accept(this, source); }
            finally { notifyingDamage = false; }
        }
        return damaged;
    }
    @Override public void onDeath(DamageSource source) {
        physicalDeath = true;
        super.onDeath(source);
        deathListener.accept(this, source);
    }
    @Override protected void fall(double heightDifference, boolean onGround, BlockState state, BlockPos landedPosition) {
        // Farm work must not destroy the crop being planted through the resident's own jump path.
        if (onGround && state.isOf(Blocks.FARMLAND)) { onLanding(); return; }
        super.fall(heightDifference, onGround, state, landedPosition);
    }
    @Override protected void initGoals() { }
    @Override public boolean shouldSave() { return false; }
    @Override public boolean canPickUpLoot() { return false; }
    @Override public boolean canGather(ItemStack stack) { return false; }
    @Override protected void loot(ItemEntity item) { }
    @Override protected void drop(ServerWorld world, DamageSource source) { }
    @Override protected void dropInventory() { }
    @Override public boolean canBreed() { return false; }
    @Override public boolean isReadyToBreed() { return false; }
    @Override public boolean isPushable() { return false; }
    @Override public boolean canUsePortals(boolean allowVehicles) { return false; }
    @Override public boolean canAvoidTraps() { return true; }
    @Override public void onStruckByLightning(ServerWorld world, LightningEntity lightning) { }
    @Override public ActionResult interactMob(PlayerEntity player, Hand hand) { return ActionResult.PASS; }
}
