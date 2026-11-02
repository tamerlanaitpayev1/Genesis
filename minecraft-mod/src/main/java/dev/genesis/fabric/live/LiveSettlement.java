package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentFood;
import dev.genesis.core.agent.AgentSpatialMemory;
import dev.genesis.core.agent.AgentEquipment;
import dev.genesis.core.agent.AgentPerception;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
import dev.genesis.core.biology.EnvironmentalBurden;
import dev.genesis.core.agent.AgentWorkRegistry;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.core.production.Blueprint;
import dev.genesis.core.production.CropPolicy;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.production.Recipe;
import dev.genesis.core.production.ToolWear;
import dev.genesis.core.production.ToolCatalog;
import dev.genesis.core.production.SmeltingCatalog;
import dev.genesis.core.exchange.StockpileExchange;
import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.persistence.WorldTransactionStore;
import dev.genesis.persistence.WorldTransactionStore.Change;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.fabric.factory.FactoryRuntime;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.TypeFilter;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Real-world colony. All economic changes go through a durable, absolute-value journal. */
public final class LiveSettlement implements AutoCloseable {
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping()
            .registerTypeAdapter(PersonalLearning.State.class, new LivePersonalLearningJson.Adapter())
            .registerTypeAdapter(AgentSpatialMemory.State.class, new LiveAgentSpatialMemoryJson.Adapter()).create();
    private static final Gson COPY_JSON = new GsonBuilder().serializeNulls().addSerializationExclusionStrategy(new com.google.gson.ExclusionStrategy() {
        @Override public boolean shouldSkipField(com.google.gson.FieldAttributes field) {
            return field.getDeclaringClass() == Data.class && field.getName().equals("society")
                    || field.getDeclaringClass() == Resident.class && (field.getName().equals("resourceMemory")
                    || field.getName().equals("agentExperience") || field.getName().equals("witnessMemory")
                    || field.getName().equals("personalLearning") || field.getName().equals("spatialMemory"));
        }
        @Override public boolean shouldSkipClass(Class<?> type) { return false; }
    }).create();
    private static final String LOG = "minecraft:oak_log";
    private static final String BERRY = "minecraft:sweet_berries";
    private static final String SAPLING = "minecraft:oak_sapling";
    private static final String APPLE = "minecraft:apple";
    private static final String SEED = ProductionCatalog.WHEAT_SEEDS;
    private static final String WHEAT = ProductionCatalog.WHEAT;
    private static final String BREAD = ProductionCatalog.BREAD;
    private static final String HOE = ProductionCatalog.WOODEN_HOE;
    private static final String AXE = ProductionCatalog.WOODEN_AXE;
    private static final String PICKAXE = ProductionCatalog.WOODEN_PICKAXE;
    private static final int RADIUS = 24;
    private static final int THREAT_RADIUS = 12;
    private static final int THREAT_SCAN_INTERVAL = 20;
    private static final int THREAT_CANDIDATE_LIMIT = 32;
    private static final double RETREAT_REACH = 1.2;
    private final ServerWorld world;
    private final WorldTransactionStore store;
    private final String blockOwner;
    private final Map<String, LiveResident> entities = new LinkedHashMap<>();
    private final Map<String, Map<BlockPos, Long>> unreachable = new HashMap<>();
    // Short-lived local observations. Reload must observe the real world again; these are not omniscient entity handles.
    private final Map<String, ThreatObservation> observedThreats = new HashMap<>();
    private final WorldTransactionStore.WorldAccess access = new WorldAccess();
    private Data data;
    private boolean recoveryNeeded;
    private boolean closed;
    private boolean closing;
    private boolean closeInProgress;
    private String waiting = "";
    private String exchangeWaiting = "";
    private PerformanceRuntime performance = new PerformanceRuntime(PerformanceConfig.balanced());
    private boolean sharedPerformance;
    private long performanceTick;
    private final LiveResourceIndex resourceIndex = new LiveResourceIndex();
    private final LiveRelocationPlanner.PlanningCache relocationPlanning = new LiveRelocationPlanner.PlanningCache();
    private boolean insideControllerTick;
    private boolean residentStateDirty;
    // Terminal identities are independent of a resource-WAL rollback. They never become living again.
    private final Set<String> terminalResidents = new HashSet<>();
    private final Map<String, Long> terminalDeathTicks = new HashMap<>();
    private final Map<String, String> terminalDeathHistory = new HashMap<>();
    // A native event can occur inside a world write. Its private witnesses survive adoption of that write's older after-state.
    private final Map<String, AgentPerception.WitnessMemory> witnessOverlay = new HashMap<>();
    private final ArrayDeque<String> agentStopHistory = new ArrayDeque<>();
    private final AgentWorkRegistry agentWork = new AgentWorkRegistry();
    private final ArrayDeque<DeferredAgentStop> deferredAgentStops = new ArrayDeque<>();
    private final ThreadLocal<Boolean> insideAgentStopCallback = ThreadLocal.withInitial(() -> false);
    private boolean drainingAgentStops;
    private boolean agentStopFailed;
    private boolean suspendingAgentWork;
    private volatile boolean insideWorldCommit;
    private record DeferredAgentStop(String residentId, AgentWorkRegistry.StopAction stop) { }
    private final Map<String, WorldAgentProtocol.Observation> agentObservations = new HashMap<>();
    private long observationWorldTick = Long.MIN_VALUE;
    private int observationsThisTick;
    private long actionWindowStart = Long.MIN_VALUE;
    private int actionsThisWindow;
    private static final int MAX_HARVEST_CARGO = 64;

    public void setPerformanceRuntime(PerformanceRuntime runtime) {
        performance = java.util.Objects.requireNonNull(runtime);
        sharedPerformance = runtime.isServerShared();
    }

    public String performanceStatus() { return performance.status(); }

    public LiveNeeds.Config needsConfig() { return data.needs; }

    public String controller() { return data.controller; }
    public String controllerId() { return data.controllerId; }
    public long agentTick() { requireAgentSchedulerThread(); return data.tick; }
    private boolean agentControlled() { return "AGENT".equals(data.controller); }

    /** Immutable private state only; no model execution, inventory inspection or chunk loading. */
    public boolean personalLearningEnabled() { requireAgentSchedulerThread(); return data.personalLearningEnabled; }

    public java.util.Optional<PersonalLearning.State> personalLearningState(String residentId) {
        requireAgentSchedulerThread();
        return data.residents.stream().filter(person -> person.id.equals(residentId))
                .map(person -> java.util.Optional.ofNullable(person.personalLearning)).findFirst()
                .orElse(java.util.Optional.empty());
    }

    /** Explicit opt-in. Existing lives keep their weights; an incompatible saved contract is never reset. */
    public void configurePersonalLearning(boolean enabled, AgentPolicy verifiedBase) throws IOException {
        requireAgentThread();
        if (!data.paused) throw new IllegalStateException("Pause the colony before changing personal learning");
        if (recoveryNeeded || !store.pending().isEmpty()) throw new IllegalStateException("Recover world changes before changing personal learning");
        PersonalLearning.Contract contract = null;
        if (enabled) {
            contract = new PersonalPolicyAdapter(java.util.Objects.requireNonNull(verifiedBase, "verified base policy")).contract();
            if (!agentControlled() || !data.controllerId.equals(contract.controllerId()))
                throw new IllegalArgumentException("Personal learning requires the exact verified AGENT base controller");
            for (Resident person : data.residents) if (!terminalResident(person.id) && person.personalLearning != null
                    && (!person.personalLearning.contract().equals(contract) || person.personalLearning.status() == PersonalLearning.Status.DEAD))
                throw new IllegalArgumentException("Retained personal state differs from this verified base; preserve it without resetting");
        }
        if (enabled == data.personalLearningEnabled) return;
        suspendAgentWork();
        if (agentStopFailed) throw new IllegalStateException("Agent work termination is unconfirmed");
        Data next = copyData();
        if (enabled) {
            for (Resident person : next.residents) if (person.health > 0 && !terminalResidents.contains(person.id)
                    && person.personalLearning == null)
                person.personalLearning = PersonalLearning.fresh(person.id, contract, person.agentSequence);
        } else skipPersonalPending(next, PersonalLearning.Intervention.LEARNING_DISABLED);
        next.personalLearningEnabled = enabled;
        event(next, "Operator " + (enabled ? "enabled" : "disabled")
                + " private outcome calibration; existing weights retained, no past episodes replayed");
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
        agentObservations.clear();
    }

    /** Publish only a completed, recovered own update against the CURRENT immutable owner state. */
    public PersonalLearning.ApplyStatus applyPersonalLearningUpdate(String residentId, PersonalLearning.Update update) throws IOException {
        requireAgentThread();
        java.util.Objects.requireNonNull(update, "personal update");
        if (!residentId.equals(update.ownerId())) throw new IllegalArgumentException("Personal update belongs to another resident");
        Resident person = data.residents.stream().filter(value -> value.id.equals(residentId)).findFirst().orElse(null);
        if (terminalResident(residentId)) return PersonalLearning.ApplyStatus.DEAD;
        if (person == null || person.personalLearning == null || !data.personalLearningEnabled || !agentControlled()
                || data.paused || agentStopFailed || suspendingAgentWork || recoveryNeeded || !store.pending().isEmpty()
                || !chunksReady() || !entityTicksReady()) return PersonalLearning.ApplyStatus.STALE;
        var current = person.personalLearning;
        if (!current.contract().equals(update.contract()) || !data.controllerId.equals(current.contract().controllerId())
                || !PersonalLearning.compatible(current.contract())
                || update.disposition() == PersonalLearning.Disposition.SKIPPED_INTERVENTION)
            return PersonalLearning.ApplyStatus.STALE;
        LiveResident entity = entities.get(residentId);
        if (entity == null || !entity.isAlive() || entity.isRemoved() || !world.isChunkLoaded(entity.getBlockPos())
                || !world.shouldTickEntity(entity.getBlockPos())) return PersonalLearning.ApplyStatus.STALE;
        var outcome = person.agentExperience.episodes().stream().filter(episode -> episode.sequence() == update.sequence()).findFirst();
        if (outcome.isEmpty() || outcome.get().after() == null || "ACCEPTED".equals(outcome.get().result())
                || "DIED".equals(outcome.get().result()) || outcome.get().after().needs().health() <= 0)
            return PersonalLearning.ApplyStatus.STALE;
        var applied = PersonalLearning.apply(current, update);
        if (applied.status() != PersonalLearning.ApplyStatus.APPLIED) return applied.status();
        Data next = copyData();
        Resident owner = next.residents.stream().filter(value -> value.id.equals(residentId)).findFirst().orElseThrow();
        owner.personalLearning = applied.state();
        event(next, residentId + " personal update " + update.disposition() + " sequence=" + update.sequence()
                + " revision=" + applied.state().revision() + " state=" + applied.state().sha256());
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
        agentObservations.remove(residentId);
        return PersonalLearning.ApplyStatus.APPLIED;
    }

    /** Operator changes remove learning eligibility, never manufacture a physical action result. */
    private static void skipPersonalPending(Data state, PersonalLearning.Intervention reason) {
        for (Resident person : state.residents) skipPersonalPending(state, person, reason);
    }

    private static void skipPersonalPending(Data state, Resident person, PersonalLearning.Intervention reason) {
        if (person.personalLearning == null || person.personalLearning.status() == PersonalLearning.Status.DEAD
                || person.personalLearning.pending() == null) return;
        var update = PersonalLearning.skipForIntervention(person.personalLearning, person.agentExperience, reason);
        var applied = PersonalLearning.apply(person.personalLearning, update);
        if (applied.status() != PersonalLearning.ApplyStatus.APPLIED) throw new IllegalStateException("Own intervention did not resolve its current sample");
        person.personalLearning = applied.state();
        event(state, person.id + " personal eligibility skipped: " + reason + " sequence=" + update.sequence()
                + "; physical episode unchanged; state=" + applied.state().sha256());
    }

    private void prepareProfileIntervention() {
        requireAgentThread();
        if (recoveryNeeded || !store.pending().isEmpty()) throw new IllegalStateException("Recover world changes before changing an experiment profile");
        suspendAgentWork();
        if (agentStopFailed) throw new IllegalStateException("Agent work termination is unconfirmed");
    }

    /** New bodies start at zero; another life supplies only the common validated feature/base contract. */
    private static PersonalLearning.Contract enabledPersonalContract(Data state) {
        return state.residents.stream().filter(person -> person.health > 0 && person.personalLearning != null)
                .map(person -> person.personalLearning.contract()).findFirst()
                .orElseThrow(() -> new IllegalStateException("Enabled living settlement has no personal base contract"));
    }

    private static LiveSociety.SocialMode socialMode(Data state) {
        return "AGENT".equals(state.controller) ? LiveSociety.SocialMode.AGENT : LiveSociety.SocialMode.BASELINE;
    }

    private static boolean canEquip(Resident resident, String item) {
        var tool = ToolCatalog.find(item);
        return tool.isPresent() && resident.cargo.getOrDefault(item, 0) > 0
                && toolFor(resident, tool.get().kind()) == null;
    }

    private boolean agentMiningAvailable(Resident resident, LiveResident entity, BlockPos target) {
        String pickaxe = toolFor(resident, ToolCatalog.Kind.PICKAXE);
        if (pickaxe == null) return false;
        var tier = ToolCatalog.pickaxeTier(pickaxe);
        return tier.isPresent() && LiveGeology.agentMiningAvailable(world, entity.getBlockPos(), target,
                quarryExclusions(), tier.getAsInt());
    }

    private static boolean agentPlantItem(String item) {
        return Set.of(LiveAgentFarming.WHEAT_SEEDS, LiveAgentFarming.BERRIES, LiveAgentFarming.OAK_SAPLING).contains(item);
    }

    /** Exact support/air pair only. Admission matches the issued facts; completion re-observes the same paid task. */
    private java.util.Optional<LiveAgentFarming.Plan> agentFarmPlan(Resident resident, LiveResident entity,
            String task, BlockPos target, String item, WorldAgentProtocol.Observation issued) {
        boolean till = task.equals("AGENT_TILL");
        BlockPos soil = till ? target : target.down(), plant = soil.up();
        if (!world.isInBuildLimit(soil) || !world.isInBuildLimit(plant)
                || !world.getWorldBorder().contains(soil) || !world.getWorldBorder().contains(plant)) return java.util.Optional.empty();
        var current = LiveAgentView.observe(world, entity, List.of(LiveAgentView.position(soil), LiveAgentView.position(plant)));
        if (current.size() != 2) return java.util.Optional.empty();
        if (issued != null && current.stream().anyMatch(cell -> !issued.blocks().contains(cell))) return java.util.Optional.empty();
        if (issued == null && (resident.destination == null
                || !resident.destination.block().equals(till ? plant : soil))) return java.util.Optional.empty();
        // The native action must reach the soil's exposed upper face, including farmland's lower outline.
        var shape = world.getBlockState(soil).getOutlineShape(world, soil);
        if (shape.isEmpty()) return java.util.Optional.empty();
        Vec3d top = new Vec3d(soil.getX() + 0.5, soil.getY() + shape.getBoundingBox().maxY - 0.0001, soil.getZ() + 0.5);
        if (entity.getEyePos().y <= top.y || !LiveEcology.loadedSightline(world, entity.getEyePos(), top)) return java.util.Optional.empty();
        var hit = world.raycast(new net.minecraft.world.RaycastContext(entity.getEyePos(), top,
                net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.NONE, entity));
        if (hit.getType() != net.minecraft.util.hit.HitResult.Type.BLOCK || !hit.getBlockPos().equals(soil)
                || hit.getSide() != Direction.UP || !agentSpaceClear(plant, issued == null ? null : entity)) return java.util.Optional.empty();
        Set<BlockPos> observed = Set.of(soil, plant);
        if (till) {
            String hoe = toolFor(resident, ToolCatalog.Kind.HOE);
            if (hoe == null) return java.util.Optional.empty();
            return LiveAgentFarming.planTill(world, soil, hoe, resident.tools.getOrDefault(hoe, 0), observed, quarryExclusions());
        }
        return LiveAgentFarming.planPlant(world, soil, item, resident.cargo.getOrDefault(item, 0), observed, quarryExclusions());
    }

    /** Small scheduler views: no save serialization, policy choice or chunk loading. */
    public boolean agentPaused() {
        requireAgentSchedulerThread();
        return data.paused;
    }

    public boolean agentDispatchAvailable() {
        requireAgentSchedulerThread();
        return !closed && !closing && agentControlled() && !data.paused && !agentStopFailed && !suspendingAgentWork
                && !recoveryNeeded && store.pending().isEmpty() && chunksReady() && entityTicksReady();
    }

    public List<String> agentResidentIds() {
        requireAgentSchedulerThread();
        if (closed || closing) return List.of();
        return data.residents.stream().filter(resident -> resident.health > 0 && !terminalResident(resident.id))
                .map(resident -> resident.id).toList();
    }

    public boolean agentIdle(String residentId) {
        requireAgentSchedulerThread();
        if (closed || closing || terminalResident(residentId)) return false;
        Resident resident = data.residents.stream().filter(person -> person.id.equals(residentId)).findFirst().orElse(null);
        LiveResident entity = entities.get(residentId);
        return resident != null && resident.health > 0 && resident.task.equals("IDLE")
                && entity != null && entity.isAlive() && !entity.isRemoved()
                && world.isChunkLoaded(entity.getBlockPos()) && world.shouldTickEntity(entity.getBlockPos());
    }

    private void requireAgentSchedulerThread() {
        if (!world.getServer().isOnThread()) throw new IllegalStateException("Agent scheduling requires the server thread");
    }

    private void requireAgentThread() {
        if (!world.getServer().isOnThread()) throw new IllegalStateException("Agent world access requires the server thread");
        if (closed || closing) throw new IllegalStateException("Colony is closing or closed");
    }

    /** Register bounded controller-owned work; this method never starts a model or another process. */
    public AgentWorkRegistry.Ticket trackAgentWork(String residentId, AgentWorkRegistry.StopAction stop) {
        java.util.Objects.requireNonNull(stop, "stop");
        AgentWorkRegistry.StopAction guardedStop = () -> stopAgentWorkSafely(residentId, stop);
        String rejection = null;
        if (!world.getServer().isOnThread()) rejection = "Agent world access requires the server thread";
        else if (terminalResident(residentId)) rejection = "RESIDENT_DEAD";
        else if (closed || closing) rejection = "Colony is closing or closed";
        else if (!agentControlled()) rejection = "Agent controller is not selected";
        else if (data.paused || agentStopFailed || suspendingAgentWork) rejection = "Colony is paused";
        else if (recoveryNeeded || !store.pending().isEmpty() || !chunksReady() || !entityTicksReady())
            rejection = "World is unavailable";
        else {
            LiveResident entity = entities.get(residentId);
            if (entity == null || !entity.isAlive() || entity.isRemoved()
                    || !world.isChunkLoaded(entity.getBlockPos()) || !world.shouldTickEntity(entity.getBlockPos()))
                rejection = "Resident is unavailable";
        }
        if (rejection != null) {
            agentWork.reject(residentId, guardedStop);
            if (world.getServer().isOnThread()) {
                if ("World is unavailable".equals(rejection)) suspendAgentWork();
                reportAgentStopFailures();
            }
            throw new IllegalStateException(rejection);
        }
        agentWork.register(residentId, true);
        AgentWorkRegistry.Ticket ticket = agentWork.track(residentId, guardedStop);
        reportAgentStopFailures();
        if (agentStopFailed || !ticket.active()) {
            suspendAgentWork();
            throw new IllegalStateException("Agent work could not be safely tracked");
        }
        return ticket;
    }

    /** Revoke the capability immediately, but never call controller code over an unadopted WAL state. */
    private void stopAgentWorkSafely(String residentId, AgentWorkRegistry.StopAction stop) {
        synchronized (deferredAgentStops) {
            if (insideWorldCommit || drainingAgentStops) {
                if (deferredAgentStops.size() >= AgentWorkRegistry.MAX_RESIDENTS)
                    throw new IllegalStateException("Deferred agent stop limit reached; termination is unconfirmed");
                deferredAgentStops.addLast(new DeferredAgentStop(residentId, stop));
                return;
            }
        }
        invokeAgentStop(stop);
    }

    private void invokeAgentStop(AgentWorkRegistry.StopAction stop) {
        boolean previous = insideAgentStopCallback.get();
        insideAgentStopCallback.set(true);
        try { stop.stop(); }
        finally { insideAgentStopCallback.set(previous); }
    }

    private void drainDeferredAgentStops() {
        synchronized (deferredAgentStops) {
            if (insideWorldCommit || drainingAgentStops) return;
            drainingAgentStops = true;
        }
        try {
            // A callback can request another cancellation; it cannot create an unbounded drain in one tick.
            for (int count = 0; count < AgentWorkRegistry.MAX_RESIDENTS; count++) {
                DeferredAgentStop pending;
                synchronized (deferredAgentStops) { pending = deferredAgentStops.pollFirst(); }
                if (pending == null) break;
                // These jobs have already lost authority. Reuse the registry's bounded stop diagnostics.
                agentWork.reject(pending.residentId(), () -> invokeAgentStop(pending.stop()));
            }
        } finally {
            synchronized (deferredAgentStops) { drainingAgentStops = false; }
        }
        reportAgentStopFailures();
    }

    private boolean terminalResident(String id) {
        if (terminalResidents.contains(id)) return true;
        Resident resident = data.residents.stream().filter(person -> person.id.equals(id)).findFirst().orElse(null);
        if (resident == null) return false;
        LiveResident entity = entities.get(id);
        return resident.health <= 0 || data.society != null && !data.society.person(id).alive()
                || entity != null && entity.physicallyDead();
    }

    private void reportAgentStopFailures() {
        var failures = agentWork.drainStopFailures();
        if (failures.isEmpty()) return;
        agentStopFailed = true;
        data.paused = true;
        residentStateDirty = true;
        waiting = "Agent work stop failed; termination is unconfirmed";
        String detail = failures.getFirst().toString();
        if (detail.length() > 512) detail = detail.substring(0, 512);
        String recorded = data.tick + ": " + waiting + "; failures=" + failures.size() + ": " + detail;
        agentStopHistory.addLast(recorded);
        if (agentStopHistory.size() > AgentWorkRegistry.MAX_STOP_FAILURES) agentStopHistory.removeFirst();
        restoreAgentStopHistory(data);
        agentObservations.clear();
        entities.values().forEach(LiveResident::freeze);
        if (!suspendingAgentWork) suspendAgentWork();
    }

    private void suspendAgentWork() {
        if (suspendingAgentWork) return;
        suspendingAgentWork = true;
        try {
            agentObservations.clear();
            agentWork.suspendAll();
            reportAgentStopFailures();
        } finally { suspendingAgentWork = false; }
    }

    /** Explicit experiment setting. Does not connect a model or start any inference. */
    public void configureController(String mode, String controllerId) throws IOException {
        requireAgentThread();
        if (!data.paused) throw new IllegalStateException("Pause the colony before changing its controller");
        if (!("BASELINE".equals(mode) || "AGENT".equals(mode)) || controllerId == null
                || !controllerId.matches("[A-Za-z0-9_.:-]{1,96}")) throw new IllegalArgumentException("Invalid controller identity");
        if (data.relocation != null || !data.society.plans().isEmpty())
            throw new IllegalStateException("Finish relocation and existing family plans before switching controller");
        if (recoveryNeeded || !store.pending().isEmpty()) throw new IllegalStateException("Finish recovery before switching controller");
        suspendAgentWork();
        if (agentStopFailed) throw new IllegalStateException("Agent work termination is unconfirmed");
        Data next = copyData();
        skipPersonalPending(next, PersonalLearning.Intervention.CONTROLLER_CHANGE);
        next.personalLearningEnabled = false;
        next.controller = mode; next.controllerId = controllerId;
        reconcileAgentExperience(next);
        for (Resident person : next.residents) {
            if (terminalResidents.contains(person.id)) continue;
            if (person.agentSequence > 0)
                person.agentExperience = AgentExperience.finish(person.agentExperience, person.agentSequence,
                        agentBody(next, person), "CANCELLED");
            clear(person); person.decisionSource = "OPERATOR"; person.actionResult = "CANCELLED";
            person.lastDecision = "Operator selected " + mode + " controller " + controllerId + "; cargo retained";
        }
        event(next, "Operator selected " + mode + " controller " + controllerId + "; no model is connected by this setting");
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
        agentObservations.clear(); entities.values().forEach(LiveResident::freeze);
    }

    public WorldAgentProtocol.Observation observeAgent(String residentId) {
        requireAgentThread();
        if (terminalResident(residentId)) throw new IllegalStateException("RESIDENT_DEAD");
        LiveResident entity = entities.get(residentId);
        if (entity == null) throw new IllegalStateException("Resident is not physically available");
        return observeAgent(residentId, LiveAgentView.nearby(entity));
    }

    /** Read-only local view. The lease is transient, one per person, and never survives reload. */
    public WorldAgentProtocol.Observation observeAgent(String residentId, List<WorldAgentProtocol.Position> targets) {
        return observeAgent(residentId, targets, false);
    }

    /** Explicit V5-only sensor; old observation entry points retain their exact visible facts. */
    public WorldAgentProtocol.Observation observeAgentV5(String residentId, List<WorldAgentProtocol.Position> targets) {
        return observeAgent(residentId, targets, true);
    }

    private WorldAgentProtocol.Observation observeAgent(String residentId, List<WorldAgentProtocol.Position> targets,
                                                        boolean miningAvailabilityV5) {
        requireAgentThread();
        if (terminalResident(residentId)) throw new IllegalStateException("RESIDENT_DEAD");
        if (!agentControlled()) throw new IllegalStateException("Agent controller is not selected");
        if (recoveryNeeded || !store.pending().isEmpty() || !chunksReady() || !entityTicksReady()) {
            suspendAgentWork();
            throw new IllegalStateException("World observations wait for loaded, recovered, ticking chunks");
        }
        Resident resident = data.residents.stream().filter(person -> person.id.equals(residentId)).findFirst().orElseThrow();
        LiveResident entity = entities.get(residentId);
        if (resident.health <= 0 || entity == null || !entity.isAlive() || entity.isRemoved() || !world.isChunkLoaded(entity.getBlockPos())
                || !world.shouldTickEntity(entity.getBlockPos()))
            throw new IllegalStateException("Resident is unavailable");
        if (observationWorldTick != world.getTime()) { observationWorldTick = world.getTime(); observationsThisTick = 0; }
        if (observationsThisTick >= 4) throw new IllegalStateException("Observation budget exhausted for this world tick");
        observationsThisTick++;
        var blocks = dev.genesis.core.agent.AgentContainerAccess.decorate(
                LiveAgentView.observe(world, entity, targets), LiveAgentView.position(stockpile()));
        if (miningAvailabilityV5) blocks = observeMiningAvailabilityV5(blocks, resident, entity);
        String detail = resident.lastDecision.replaceAll("\\p{Cntrl}", " ");
        if (detail.length() > 256) detail = detail.substring(0, 256);
        var view = new WorldAgentProtocol.Observation(UUID.randomUUID().toString(), resident.id, data.tick,
                resident.agentSequence + 1, LiveAgentView.position(entity.getBlockPos()),
                new WorldAgentProtocol.Needs(resident.hunger, resident.thirst, resident.fatigue, resident.health),
                resident.cargo, blocks, resident.task,
                new WorldAgentProtocol.Feedback(resident.decisionSource, resident.agentSequence, resident.actionResult, detail),
                resident.agentExperience, AgentEquipment.observed(resident.tools),
                LiveAgentSocialView.observe(world, entity, LiveAgentSocialView.residentIds(entities.values())).people(),
                AgentPerception.eventsFor(resident.id, data.tick, resident.witnessMemory.events()), resident.spatialMemory);
        agentObservations.put(residentId, view);
        return view;
    }

    /** Only already visible catalog targets; no loot planner, resource scan, path search or chunk loading. */
    private List<WorldAgentProtocol.SeenBlock> observeMiningAvailabilityV5(List<WorldAgentProtocol.SeenBlock> blocks,
                                                                          Resident resident, LiveResident entity) {
        if (blocks.stream().noneMatch(dev.genesis.core.agent.AgentMiningAvailability::target)) return blocks;
        String pickaxe = toolFor(resident, ToolCatalog.Kind.PICKAXE);
        var tier = pickaxe == null ? java.util.OptionalInt.empty() : ToolCatalog.pickaxeTier(pickaxe);
        // quarryExclusions inspects the live shaft network when a sawmill exists. A sensing pass must
        // not traverse that network: retain UNKNOWN until an authoritative action guard revalidates.
        Set<BlockPos> excluded = tier.isPresent() && data.sawmill == null ? quarryExclusions() : null;
        return dev.genesis.core.agent.AgentMiningAvailability.decorate(blocks, LiveAgentView.position(entity.getBlockPos()), cell -> {
            if (tier.isEmpty()) return dev.genesis.core.agent.AgentMiningAvailability.Status.UNAVAILABLE;
            if (excluded == null) return dev.genesis.core.agent.AgentMiningAvailability.Status.UNKNOWN;
            return LiveGeology.agentMiningAvailable(world, entity.getBlockPos(), LiveAgentView.block(cell.position()), excluded, tier.getAsInt())
                    ? dev.genesis.core.agent.AgentMiningAvailability.Status.AVAILABLE
                    : dev.genesis.core.agent.AgentMiningAvailability.Status.UNAVAILABLE;
        });
    }

    /** Apply an intention, never run agent code on the Minecraft thread. Effects still pass through work()/WAL. */
    public WorldAgentProtocol.Submission submitAgent(String residentId, WorldAgentProtocol.Intent intent) throws IOException {
        return submitAgentInternal(residentId, intent, null);
    }

    /** Trusted local-runtime receipt, persisted in the same after-state as ordinary physical acceptance. */
    public WorldAgentProtocol.Submission submitPersonalAgent(String residentId, WorldAgentProtocol.Intent intent,
                                                            PersonalLearning.Receipt receipt) throws IOException {
        return submitAgentInternal(residentId, intent, java.util.Objects.requireNonNull(receipt, "personal receipt"));
    }

    /** Narrow feedback-only pilot: called after valid own authority and world-target checks, never for a personal receipt. */
    private WorldAgentProtocol.Submission rejectIdleMiningCapability(Resident resident, WorldAgentProtocol.Intent intent) throws IOException {
        var result = new WorldAgentProtocol.Submission(false, "MINING_UNAVAILABLE", resident.agentSequence);
        // A rejected competing request must not overwrite an accepted task's feedback or receipt.
        if (!resident.task.equals("IDLE")) return result;
        String detail = "Rejected " + intent.kind() + " #" + intent.sequence() + " target="
                + intent.target().x() + "," + intent.target().y() + "," + intent.target().z() + ": MINING_UNAVAILABLE";
        if (resident.decisionSource.equals("AGENT") && resident.actionResult.equals("REJECTED") && resident.lastDecision.equals(detail))
            return result; // Same refusal is not a new accepted event or another disk write.
        Data next = copyData();
        Resident worker = next.residents.stream().filter(person -> person.id.equals(resident.id)).findFirst().orElseThrow();
        worker.decisionSource = "AGENT"; worker.actionResult = "REJECTED"; worker.lastDecision = detail;
        // Accepted sequence/history, task/work, resources and all private learning fields stay untouched.
        LiveSnapshotValidator.validate(encode(next)); updateState(next); data = next;
        return result;
    }

    private WorldAgentProtocol.Submission submitAgentInternal(String residentId, WorldAgentProtocol.Intent intent,
                                                             PersonalLearning.Receipt receipt) throws IOException {
        requireAgentThread();
        Resident resident = data.residents.stream().filter(person -> person.id.equals(residentId)).findFirst().orElse(null);
        long sequence = resident == null ? 0 : resident.agentSequence;
        if (terminalResident(residentId)) return new WorldAgentProtocol.Submission(false, "RESIDENT_DEAD", sequence);
        if (intent == null) return new WorldAgentProtocol.Submission(false, "INVALID_INTENT", sequence);
        if (!agentControlled()) return new WorldAgentProtocol.Submission(false, "WRONG_CONTROLLER", sequence);
        if (receipt != null && !data.personalLearningEnabled)
            return new WorldAgentProtocol.Submission(false, "PERSONAL_LEARNING_DISABLED", sequence);
        if (data.personalLearningEnabled && receipt == null && intent.kind() != WorldAgentProtocol.Kind.CANCEL)
            return new WorldAgentProtocol.Submission(false, "PERSONAL_RECEIPT_REQUIRED", sequence);
        if (data.personalLearningEnabled && receipt != null && (resident == null || resident.personalLearning == null
                || !resident.personalLearning.contract().equals(receipt.contract()) || !residentId.equals(receipt.ownerId())
                || !data.controllerId.equals(receipt.contract().controllerId()) || !PersonalLearning.compatible(receipt.contract())))
            return new WorldAgentProtocol.Submission(false, "PERSONAL_CONTRACT_MISMATCH", sequence);
        if (data.personalLearningEnabled && resident != null && resident.personalLearning != null
                && resident.personalLearning.pending() != null && intent.kind() != WorldAgentProtocol.Kind.CANCEL)
            return new WorldAgentProtocol.Submission(false, "PERSONAL_OUTCOME_PENDING", sequence);
        if (data.paused || agentStopFailed || suspendingAgentWork) return new WorldAgentProtocol.Submission(false, "PAUSED", sequence);
        if (recoveryNeeded || !store.pending().isEmpty() || !chunksReady() || !entityTicksReady()) {
            suspendAgentWork();
            return new WorldAgentProtocol.Submission(false, "WORLD_UNAVAILABLE", sequence);
        }
        LiveResident entity = entities.get(residentId);
        if (resident == null || resident.health <= 0 || entity == null || !entity.isAlive() || entity.isRemoved() || !world.isChunkLoaded(entity.getBlockPos())
                || !world.shouldTickEntity(entity.getBlockPos()))
            return new WorldAgentProtocol.Submission(false, "RESIDENT_UNAVAILABLE", sequence);
        long worldTick = world.getTime();
        if (actionWindowStart == Long.MIN_VALUE || worldTick < actionWindowStart || worldTick - actionWindowStart >= 20) {
            actionWindowStart = worldTick; actionsThisWindow = 0;
        }
        if (actionsThisWindow >= 4) return new WorldAgentProtocol.Submission(false, "RATE_LIMITED", sequence);
        var observation = agentObservations.remove(residentId);
        if (observation == null || !observation.token().equals(intent.token()) || intent.sequence() != sequence + 1
                || data.tick < observation.tick() || data.tick - observation.tick() > 20)
            return new WorldAgentProtocol.Submission(false, "STALE_OBSERVATION", sequence);
        if (sequence >= Long.MAX_VALUE - 1) return new WorldAgentProtocol.Submission(false, "SEQUENCE_EXHAUSTED", sequence);
        BlockPos target = intent.target() == null ? entity.getBlockPos() : LiveAgentView.block(intent.target());
        if (intent.target() != null) {
            var seen = observation.blocks().stream().filter(cell -> cell.position().equals(intent.target())).findFirst();
            if (seen.isEmpty() || !world.isChunkLoaded(target) || !entity.near(target, LiveAgentView.RANGE))
                return new WorldAgentProtocol.Submission(false, "TARGET_NOT_OBSERVED", sequence);
            if (!Registries.BLOCK.getId(world.getBlockState(target).getBlock()).toString().equals(seen.get().blockId()))
                return new WorldAgentProtocol.Submission(false, "TARGET_CHANGED", sequence);
        }
        String task = switch (intent.kind()) {
            case WAIT, CANCEL -> "IDLE";
            case MOVE -> "AGENT_MOVE";
            case REST -> "REST";
            case DRINK -> "DRINK";
            case EAT -> "EAT";
            case EAT_CARRIED -> "AGENT_EAT_CARRIED";
            case DEPOSIT -> "DEPOSIT";
            case WITHDRAW -> "AGENT_WITHDRAW";
            case CRAFT -> "AGENT_CRAFT";
            case PLACE -> agentPlantItem(intent.resourceId()) ? "AGENT_PLANT" : "AGENT_PLACE";
            case EQUIP -> "AGENT_EQUIP";
            case TILL -> "AGENT_TILL";
            case HARVEST -> {
                var state = world.getBlockState(target);
                if (state.isOf(Blocks.OAK_LOG)) yield "WOOD";
                if (state.isOf(Blocks.OAK_LEAVES)) yield "LEAVES";
                if (state.isOf(Blocks.SWEET_BERRY_BUSH)) yield "BERRIES";
                if (state.isOf(Blocks.WHEAT)) yield "WHEAT";
                if (state.isOf(Blocks.SHORT_GRASS) || state.isOf(Blocks.TALL_GRASS)) yield "SEEDS";
                if (MineralCatalog.findByBlock(Registries.BLOCK.getId(state.getBlock()).toString()).isPresent()) yield "AGENT_MINE";
                yield null;
            }
        };
        if (task == null) return new WorldAgentProtocol.Submission(false, "UNSUPPORTED_TARGET", sequence);
        if (task.equals("AGENT_EAT_CARRIED") && resident.cargo.getOrDefault(intent.resourceId(), 0) < 1)
            return new WorldAgentProtocol.Submission(false, "CARRIED_FOOD_UNAVAILABLE", sequence);
        if (task.equals("AGENT_EQUIP") && !canEquip(resident, intent.resourceId()))
            return new WorldAgentProtocol.Submission(false, "EQUIPMENT_UNAVAILABLE", sequence);
        if (task.equals("AGENT_MINE") && !agentMiningAvailable(resident, entity, target))
            return receipt == null ? rejectIdleMiningCapability(resident, intent)
                    : new WorldAgentProtocol.Submission(false, "MINING_UNAVAILABLE", sequence);
        if ((task.equals("AGENT_TILL") || task.equals("AGENT_PLANT"))
                && agentFarmPlan(resident, entity, task, target, intent.resourceId(), observation).isEmpty())
            return new WorldAgentProtocol.Submission(false, "FARMING_UNAVAILABLE", sequence);
        if (intent.kind() == WorldAgentProtocol.Kind.HARVEST
                && resident.cargo.values().stream().mapToLong(Integer::longValue).sum() >= MAX_HARVEST_CARGO)
            return new WorldAgentProtocol.Submission(false, "CARGO_FULL", sequence);
        if ((task.equals("EAT") || task.equals("DEPOSIT") || task.equals("AGENT_WITHDRAW")) && !target.equals(stockpile()))
            return new WorldAgentProtocol.Submission(false, "UNSUPPORTED_CONTAINER", sequence);
        if (task.equals("AGENT_WITHDRAW")) {
            if (!StockpileExchange.supportedItems().contains(intent.resourceId()))
                return new WorldAgentProtocol.Submission(false, "UNSUPPORTED_ITEM", sequence);
            if (cargoSize(resident.cargo) + intent.count() > MAX_HARVEST_CARGO)
                return new WorldAgentProtocol.Submission(false, "CARGO_FULL", sequence);
        }
        if (task.equals("AGENT_CRAFT")) {
            Recipe recipe = agentRecipe(intent.resourceId());
            if (recipe == null) return new WorldAgentProtocol.Submission(false, "UNSUPPORTED_RECIPE", sequence);
            if (recipe.requiresWorkbench() != (intent.target() != null)
                    || !agentCraftStationReady(recipe, target))
                return new WorldAgentProtocol.Submission(false, "CRAFT_STATION_UNAVAILABLE", sequence);
            var result = recipe.craft(resident.cargo, true);
            if (result.isEmpty()) return new WorldAgentProtocol.Submission(false, "MISSING_INGREDIENTS", sequence);
            if (cargoSize(result.get()) > MAX_HARVEST_CARGO)
                return new WorldAgentProtocol.Submission(false, "CARGO_FULL", sequence);
        }
        if (task.equals("AGENT_PLACE")) {
            if (!LiveAgentConstruction.allowed(intent.resourceId()))
                return new WorldAgentProtocol.Submission(false, "UNSUPPORTED_BLOCK", sequence);
            if (resident.cargo.getOrDefault(intent.resourceId(), 0) < 1)
                return new WorldAgentProtocol.Submission(false, "MISSING_MATERIAL", sequence);
            if (data.agentBlocks.size() >= 256 && data.agentBlocks.stream().noneMatch(cell -> cell.position.block().equals(target)))
                return new WorldAgentProtocol.Submission(false, "BUILD_RECORD_LIMIT", sequence);
            if (!agentSpaceClear(target, entity) || !LiveAgentConstruction.canPlace(world, agentStructuralPlan(), target, intent.resourceId()))
                return new WorldAgentProtocol.Submission(false, "PLACEMENT_UNAVAILABLE", sequence);
        }
        if (task.equals("AGENT_MOVE") && !LiveAgentMovement.walkableCell(world, target))
            return new WorldAgentProtocol.Submission(false, "MOVE_TARGET_BLOCKED", sequence);
        Data next = copyData();
        Resident worker = next.residents.stream().filter(person -> person.id.equals(residentId)).findFirst().orElseThrow();
        reconcileAgentExperience(next);
        if (intent.kind() == WorldAgentProtocol.Kind.CANCEL)
            skipPersonalPending(next, worker, PersonalLearning.Intervention.OPERATOR_COMMAND);
        else if (!next.personalLearningEnabled)
            // A disabled historical save may retain an unresolved sample. Resolve its
            // eligibility in this same accepted after-state before bounded history evicts it.
            skipPersonalPending(next, worker, PersonalLearning.Intervention.LEARNING_DISABLED);
        if (worker.agentSequence > 0)
            worker.agentExperience = AgentExperience.finish(worker.agentExperience, worker.agentSequence,
                    agentBody(next, worker), "CANCELLED");
        clear(worker); worker.agentSequence = sequence + 1; worker.decisionSource = "AGENT";
        worker.task = task; worker.target = task.equals("IDLE") ? null : Pos.of(target);
        worker.agentCount = intent.count();
        if (task.equals("AGENT_CRAFT")) worker.recipe = intent.resourceId();
        if (task.equals("AGENT_PLACE") || task.equals("AGENT_PLANT") || task.equals("AGENT_WITHDRAW") || task.equals("AGENT_EQUIP") || task.equals("AGENT_EAT_CARRIED")) worker.material = intent.resourceId();
        if (task.equals("AGENT_TILL")) worker.destination = Pos.of(target.up());
        if (task.equals("AGENT_PLANT")) worker.destination = Pos.of(target.down());
        worker.actionResult = intent.kind() == WorldAgentProtocol.Kind.CANCEL ? "CANCELLED"
                : task.equals("IDLE") ? "COMPLETED" : "ACCEPTED";
        worker.lastDecision = "Agent " + next.controllerId + " selected " + intent.kind()
                + (intent.resourceId().isEmpty() ? "" : " " + intent.resourceId() + " x" + intent.count())
                + " #" + worker.agentSequence;
        worker.agentExperience = AgentExperience.begin(worker.agentExperience, observation, intent,
                next.controllerId, agentBody(next, worker));
        reconcileAgentExperience(next);
        if (receipt != null) {
            try { worker.personalLearning = PersonalLearning.accept(worker.personalLearning, receipt, worker.agentExperience); }
            catch (IllegalArgumentException invalidReceipt) {
                return new WorldAgentProtocol.Submission(false, "INVALID_PERSONAL_RECEIPT", sequence);
            }
        }
        event(next, residentId + ": " + worker.lastDecision);
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next; entity.freeze(); actionsThisWindow++;
        return new WorldAgentProtocol.Submission(true, "ACCEPTED", worker.agentSequence);
    }

    /** Explicit intervention. The command layer additionally rejects changes during a recording. */
    public void configureNeeds(LiveNeeds.Profile profile) throws IOException {
        requireAgentThread();
        if (!data.paused) throw new IllegalArgumentException("Pause the colony before changing physical needs");
        var configured = new LiveNeeds.Config(LiveNeeds.VERSION, profile);
        if (configured.equals(data.needs)) return;
        prepareProfileIntervention();
        Data next = copyData();
        skipPersonalPending(next, PersonalLearning.Intervention.PROFILE_CHANGE);
        next.needs = configured;
        event(next, "Operator changed physical needs from " + data.needs.description() + " to " + configured.description()
                + "; current needs, tasks, inventories, world growth and biological calendar unchanged");
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
    }

    /** Explicit experiment parameter; changes future biological cadence without advancing the world. */
    public void configureCalendar(int ticksPerMonth) throws IOException {
        requireAgentThread();
        if (!data.paused) throw new IllegalArgumentException("Pause the colony before changing its biological calendar");
        if (!data.society.plans().isEmpty())
            throw new IllegalArgumentException("Finish or withdraw existing family plans before changing the biological calendar");
        var before = data.society;
        var previous = before.config();
        var configured = new LiveSociety.Config(ticksPerMonth, previous.gestationMonths(),
                previous.cooldownMonths(), previous.ageLimitMonths());
        if (configured.equals(previous)) return;
        prepareProfileIntervention();
        Data next = copyData();
        skipPersonalPending(next, PersonalLearning.Intervention.PROFILE_CHANGE);
        next.society = new LiveSociety.State(before.seed(), configured, before.startedAtTick(), before.lastTick(),
                before.nextPlanId(), before.nextEventId(), before.people(), before.bonds(), before.plans());
        event(next, "Operator changed biological calendar from " + previous.ticksPerMonth() + " to " + ticksPerMonth
                + " active ticks per month; needs, world ticks, memories and existing ages unchanged");
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
    }

    private LiveSettlement(ServerWorld world, WorldTransactionStore store, Data data, Path file) throws IOException {
        this.world = world;
        this.store = store;
        this.blockOwner = file.toAbsolutePath().normalize().toString();
        this.data = data;
        validate(data);
        if (data.society == null) {
            data.society = LiveSociety.founders(world.getSeed() ^ data.origin.hashCode(), data.tick,
                    data.residents.stream().map(resident -> resident.id).toList());
            for (Resident resident : data.residents) if (resident.health <= 0)
                data.society = LiveSociety.observeThreat(data.society, resident.id, List.of(), data.tick, true, socialMode(data));
            updateState(data);
        }
        if (overlayTerminalResidents(data)) residentStateDirty = true;
        persistResidentChanges();
        for (Resident resident : data.residents) if (resident.haul != null) haulInventory(resident.haul);
        recoveryNeeded = !store.pending().isEmpty();
        for (var pending : store.pending())
            WorldMutationProtection.bind(world, mutationPosition(pending.key()), blockOwner);
        bindInventories();
        if (recoveryNeeded) freezeInventories();
    }

    public static LiveSettlement create(ServerWorld world, BlockPos stockpile, int population, Path file) throws IOException {
        return create(world, stockpile, population, file, false);
    }

    /** Explicit village mode: validate farming and building sites before creating any journal or residents. */
    public static LiveSettlement establish(ServerWorld world, BlockPos stockpile, int population, Path file) throws IOException {
        return create(world, stockpile, population, file, true);
    }

    private static LiveSettlement create(ServerWorld world, BlockPos stockpile, int population, Path file,
                                         boolean farmingFromStart) throws IOException {
        if (population < 1 || population > 10) throw new IOException("Live population must be between 1 and 10");
        if (!world.isChunkLoaded(stockpile) || !(world.getBlockEntity(stockpile) instanceof BarrelBlockEntity barrel)) {
            throw new IOException("Place a barrel first and use its coordinates as the stockpile");
        }
        BlockPos spawn = LiveEcology.standNear(world, stockpile)
                .orElseThrow(() -> new IOException("The barrel needs a walkable approach"));
        Data state = new Data();
        state.dimension = world.getRegistryKey().getValue().toString();
        state.stockpile = Pos.of(stockpile);
        state.origin = state.stockpile;
        for (int i = 1; i <= population; i++) {
            Resident resident = new Resident();
            resident.id = "resident-" + i;
            resident.resourceMemory = LiveResourceMemory.empty(resident.id);
            resident.agentExperience = AgentExperience.empty(resident.id);
            resident.spatialMemory = AgentSpatialMemory.empty(resident.id);
            resident.witnessMemory = AgentPerception.empty(resident.id);
            resident.x = spawn.getX() + 0.5;
            resident.y = spawn.getY();
            resident.z = spawn.getZ() + 0.5;
            resident.hunger = 20 + i;
            resident.thirst = 15 + i;
            state.residents.add(resident);
        }
        state.initialItems.putAll(counts(copy(barrel)));
        // Three small lean-tos provide room for ten; smaller experiments need only one.
        LiveSitePlanner.shelters(world, stockpile, (population + 3) / 4, Set.of(stockpile))
                .stream().map(Pos::of).forEach(state.shelterBlocks::add);
        state.history.add("0: Settlement founded with " + population + " residents and real barrel inventory");
        if (farmingFromStart) {
            planDevelopment(world, state, Set.of());
            state.autonomousDevelopment = true;
            state.needs = new LiveNeeds.Config(LiveNeeds.VERSION, LiveNeeds.Profile.NATIVE_LONG);
            state.society = LiveSociety.founders(world.getSeed() ^ state.origin.hashCode(), 0,
                    state.residents.stream().map(resident -> resident.id).toList(),
                    new LiveSociety.Config(24_000, 9, 36, 1200));
            event(state, "Operator founded a farming settlement: NATIVE_LONG needs, 24000 active ticks per biological month; native growth and real resources unchanged");
        }
        validate(state);
        WorldTransactionStore journal = WorldTransactionStore.create(file, encode(state));
        LiveSettlement result = new LiveSettlement(world, journal, state, file);
        result.synchronizeResidents();
        return result;
    }

    public static LiveSettlement open(MinecraftServer server, Path file) throws IOException {
        WorldTransactionStore journal = WorldTransactionStore.open(file);
        Data state = decode(journal.state());
        ServerWorld world = server.getWorld(RegistryKey.of(RegistryKeys.WORLD, Identifier.of(state.dimension)));
        if (world == null) throw new IOException("Saved Genesis dimension is unavailable: " + state.dimension);
        state.paused = true;
        LiveSettlement result = new LiveSettlement(world, journal, state, file);
        if (result.recoveryNeeded) {
            // Recovery runs during SERVER_STARTED, before native random ticks can decay a
            // journaled leaf into drops or regrow a harvested bush. Load only recovery chunks;
            // no persistent tickets are kept. Normal colonies still wait for player-loaded chunks.
            world.getChunk(state.stockpile.block());
            if (state.relocation != null) world.getChunk(state.relocation.target.block());
            for (var pending : journal.pending()) {
                if (pending.key().startsWith("block/")) world.getChunk(parseBlockKey(pending.key()));
                if (pending.key().startsWith("exchange/")) world.getChunk(result.exchangePosition(pending.key()));
                if (pending.key().startsWith("inventory/")) world.getChunk(result.inventoryPosition(pending.key()));
            }
            journal.recover(result.access);
            result.checkpoint();
            result.recoveryNeeded = false;
            result.unfreezePorts();
        }
        if (journal.state().get("version").getAsInt() != state.version) result.updateState(state);
        result.unfreezePorts();
        return result;
    }

    /** Expands an existing colony without resetting its residents, resources, or original homes. */
    public void develop() throws IOException {
        if (data.relocation != null) throw new IllegalArgumentException("Finish relocation before expanding the colony");
        if (data.developing) return;
        Data next = copyData();
        planDevelopment(world, next, engineeringFootprint());
        validate(next);
        updateState(next);
        data = next;
    }

    /** Explicit opt-in for older colonies. Existing paid work is retained when this planner is disabled. */
    public void configureAutonomousDevelopment(boolean enabled) throws IOException {
        if (!data.paused) throw new IllegalArgumentException("Pause the colony before changing autonomous development");
        if (enabled && !data.developing) throw new IllegalArgumentException("Enable development before autonomous engineering");
        if (recoveryNeeded || !store.pending().isEmpty()) throw new IllegalArgumentException("Recover pending world changes first");
        if (enabled == data.autonomousDevelopment) return;
        Data next = copyData();
        next.autonomousDevelopment = enabled;
        event(next, "Operator " + (enabled ? "enabled" : "disabled") + " autonomous quarry and furnace planning; paid work and resources retained");
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
    }

    public boolean autonomousDevelopment() { return data.autonomousDevelopment; }

    private static void planDevelopment(ServerWorld world, Data next, Set<BlockPos> engineering) {
        BlockPos stockpile = next.stockpile.block();
        Set<BlockPos> planned = new HashSet<>();
        next.shelterBlocks.forEach(pos -> planned.add(pos.block()));
        if (next.exchangeInput != null) planned.add(next.exchangeInput.block());
        if (next.exchangeOutput != null) planned.add(next.exchangeOutput.block());
        planned.addAll(engineering);
        var buildings = LiveSitePlanner.development(world, stockpile, planned);
        for (var cell : buildings) {
            next.developmentPlan.add(new BuildCell(Pos.of(cell.position()), cell.blockId(), cell.itemId(), cell.type().name()));
            planned.add(cell.position());
        }
        planned.add(stockpile);
        Set<BlockPos> excluded = new HashSet<>();
        for (BlockPos pos : planned) {
            for (int y = stockpile.getY() - LiveEcology.VERTICAL_RANGE; y <= stockpile.getY() + LiveEcology.VERTICAL_RANGE; y++)
                excluded.add(new BlockPos(pos.getX(), y, pos.getZ()));
        }
        var reachable = LiveSitePlanner.reachableStandingPositions(world, stockpile, planned);
        var plots = LiveFarming.findPlots(world, stockpile, 16, excluded).stream()
                .filter(soil -> LiveEcology.workingPositions(world, soil, 2.4).stream().anyMatch(reachable::contains)
                        && LiveEcology.workingPositions(world, soil.up(), 2.4).stream().anyMatch(reachable::contains)).toList();
        if (plots.size() < 2) throw new IllegalArgumentException("Development needs at least two accessible dirt plots within four blocks of water");
        plots.stream().limit(Math.min(40, Math.max(8, next.residents.size() * 4))).map(Pos::of).forEach(next.farmPlots::add);
        next.developing = true;
        event(next, "Development planned: wheat field, workshop and granary; existing resources retained");
    }

    private void excludeFootprint(Set<BlockPos> excluded, BlockPos position) {
        for (int y = stockpile().getY() - LiveEcology.VERTICAL_RANGE; y <= stockpile().getY() + LiveEcology.VERTICAL_RANGE; y++) {
            excluded.add(new BlockPos(position.getX(), y, position.getZ()));
        }
    }

    private boolean reachableApproach(Set<BlockPos> reachable, BlockPos target) {
        return LiveEcology.workingPositions(world, target, 2.4).stream().anyMatch(reachable::contains);
    }

    public ServerWorld world() { return world; }
    public BlockPos stockpile() { return data.stockpile.block(); }
    public JsonObject snapshot() { return encode(data); }
    /** Small read-only view for an explicitly opened panel. Never encodes the WAL, plans or full history. */
    public JsonObject panelSnapshot() {
        var view = new JsonObject();
        view.addProperty("exists", true); view.addProperty("tick", data.tick);
        view.addProperty("needsProfile", data.needs.profile().name());
        view.addProperty("dimension", data.dimension.substring(0, Math.min(256, data.dimension.length()))); view.addProperty("paused", data.paused);
        view.addProperty("developing", data.developing); view.addProperty("stockpile", stockpile().toShortString());
        view.addProperty("autonomousDevelopment", data.autonomousDevelopment);
        view.addProperty("farmPlots", data.farmPlots.size());
        view.addProperty("shelterPlaced", data.built.size()); view.addProperty("shelterPlanned", data.shelterBlocks.size());
        view.addProperty("developmentPlaced", data.developmentBuilt.size()); view.addProperty("developmentPlanned", data.developmentPlan.size());
        view.addProperty("waiting", waiting.substring(0, Math.min(240, waiting.length())));
        view.add("environment", LiveEnvironment.snapshot(world, stockpile(), resourceIndex));
        var people = new com.google.gson.JsonArray();
        for (var resident : data.residents) {
            var person = new JsonObject(); person.addProperty("id", resident.id.substring(0, Math.min(64, resident.id.length()))); person.addProperty("name", ResidentNames.key(resident.id));
            person.addProperty("task", ResidentNames.activityKey(displayTask(resident), resident.lastDecision, data.paused, waiting));
            person.addProperty("health", Math.round(resident.health)); person.addProperty("hunger", Math.round(resident.hunger));
            person.addProperty("thirst", Math.round(resident.thirst)); person.addProperty("fatigue", Math.round(resident.fatigue));
            person.addProperty("destination", resident.target == null ? "" : resident.target.block().toShortString());
            person.addProperty("lastDecision", resident.lastDecision.substring(0, Math.min(120, resident.lastDecision.length())));
            person.addProperty("resourceMemories", resident.resourceMemory.sightings().size());
            LiveSociety.Person biography = data.society == null ? null : data.society.people().stream()
                    .filter(candidate -> candidate.id().equals(resident.id)).findFirst().orElse(null);
            if (biography != null) {
                person.addProperty("ageMonths", biography.biology().ageMonths());
                person.addProperty("child", biography.child());
                person.addProperty("alive", resident.health > 0);
                person.addProperty("stress", biography.stress());
                person.addProperty("familyReadiness", biography.readiness().name());
                person.add("parents", JSON.toJsonTree(biography.parents()));
                person.add("caregivers", JSON.toJsonTree(biography.caregivers()));
            }
            people.add(person);
        }
        view.add("residents", people);
        var stock = new JsonObject();
        boolean frozen = recoveryNeeded || !store.pending().isEmpty()
                || LiveInventoryProtection.isFrozen(world, stockpile())
                || WorldMutationProtection.isProtected(world, stockpile());
        view.addProperty("stockFrozen", frozen);
        view.addProperty("stockAvailable", false);
        // The panel needs only item IDs/counts. Never clone components, unpack loot, or read a frozen inventory.
        if (!frozen && world.isChunkLoaded(stockpile())
                && world.getBlockEntity(stockpile()) instanceof BarrelBlockEntity barrel && barrel.getLootTable() == null) {
            Map<String, Integer> visible = new LinkedHashMap<>(); boolean bounded = true;
            for (int slot = 0; slot < Math.min(27, barrel.size()); slot++) {
                ItemStack item = barrel.getStack(slot);
                if (item.isEmpty()) continue;
                String id = Registries.ITEM.getId(item.getItem()).toString();
                // Never shorten a registry ID into a different item or show a partial stock as complete.
                if (id.length() > 128) { bounded = false; break; }
                visible.merge(id, item.getCount(), Integer::sum);
            }
            if (bounded) {
                visible.forEach(stock::addProperty);
                view.addProperty("stockAvailable", true);
            }
        }
        view.add("stock", stock);
        return view;
    }
    public List<LiveResident> residents() { return List.copyOf(entities.values()); }

    public String survey() {
        var report = LiveGeology.survey(world, stockpile(), RADIUS);
        return "Surface survey: " + report.exposedBlocks() + " exposed mineral blocks in "
                + report.deposits().size() + " deposits; unloaded cells=" + report.unloadedCells()
                + "; first 12: " + report.deposits().stream().limit(12).map(deposit -> deposit.mineralId() + "="
                + deposit.positions().size() + " at " + deposit.positions().getFirst().toShortString()).toList();
    }

    public String engineeringStatus() {
        String mill = data.sawmill == null ? "off" : LiveSawmill.inspect(world, data.sawmill.block()).toString();
        return "Quarry=" + (data.quarryCenter == null ? "off" : data.quarryCenter.block().toShortString())
                + " (radius 4, surface only); sawmill=" + mill + "; smelter="
                + (data.smelter == null ? "off" : data.smelter.block().toShortString() + " " + LiveSmelter.inspect(world, data.smelter.block()));
    }

    public String powerStatus() {
        return data.sawmill == null ? "No mechanical network selected; use /genesis live sawmill <x y z>"
                : "Mechanical network at " + data.sawmill.block().toShortString() + ": "
                + LiveSawmill.inspect(world, data.sawmill.block());
    }

    public String structureStatus() {
        var report = LiveStructuralSupport.assess(world, structuralPlan());
        return "Structure support: supported=" + report.supported().size() + ", unsupported=" + report.unsupported().size()
                + ", missing=" + report.missing().size() + ", unloaded=" + report.unloaded().size();
    }

    /** Explicit quarry designation authorizes this small surface area, including player-placed stone. */
    public void configureQuarry(BlockPos center) throws IOException {
        checkEngineeringSite(center);
        if (center != null && Pos.of(center).equals(data.smelter)) throw new IllegalArgumentException("Quarry center overlaps the smelter");
        if (center != null && !data.developing) throw new IllegalArgumentException("Enable development before mining");
        Data next = copyData();
        next.quarryCenter = center == null ? null : Pos.of(center);
        next.autonomousDevelopment = false;
        for (Resident resident : next.residents) if (Set.of("MINE", "TAKE_PICKAXE").contains(resident.task)) clear(resident);
        event(next, center == null ? "Surface quarry disabled; cargo retained" : "Surface quarry designated at " + center.toShortString());
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
    }

    public void configureSawmill(BlockPos station) throws IOException {
        checkEngineeringSite(station);
        if (station != null && Pos.of(station).equals(data.smelter)) throw new IllegalArgumentException("Sawmill overlaps the smelter");
        if (station != null && !LiveSawmill.inspect(world, station).assembled()) {
            throw new IllegalArgumentException("Connect supported horizontal oak shafts or a gearbox to the stonecutter first");
        }
        Data next = copyData();
        if (next.mechanicalPlan != null) next.mechanicalPlan.proposal().footprint().stream()
                .map(Pos::of).filter(pos -> !next.retiredBlocks.contains(pos)).forEach(next.retiredBlocks::add);
        next.mechanicalPlan = null;
        next.autonomousDevelopment = false;
        next.sawmill = station == null ? null : Pos.of(station);
        for (Resident resident : next.residents) if (ProductionCatalog.SAWN_PLANKS.equals(resident.recipe)
                || Set.of("TAKE_MECHANICAL", "PLACE_MECHANICAL").contains(resident.task)) clear(resident);
        event(next, station == null ? "Sawmill disabled; ingredients retained" : "Water sawmill connected at " + station.toShortString());
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
    }

    /** Selects a real empty furnace or an air cell where residents will build one with paid materials. */
    public void configureSmelter(BlockPos station) throws IOException {
        checkEngineeringSite(station);
        if (station != null) {
            if (!data.developing) throw new IllegalArgumentException("Enable development before smelting");
            if (Pos.of(station).equals(data.quarryCenter) || Pos.of(station).equals(data.sawmill)
                    || !world.isChunkLoaded(station.down()) || !world.getBlockState(station.down()).isSolidBlock(world, station.down())) {
                throw new IllegalArgumentException("Use a separate furnace site on solid ground");
            }
            if (!world.getBlockState(station).isAir() && !LiveSmelter.inspect(world, station).usable()) {
                throw new IllegalArgumentException("Use an empty, idle furnace or a free cell for paid construction");
            }
        }
        Data next = copyData();
        next.smelter = station == null ? null : Pos.of(station);
        next.autonomousDevelopment = false;
        for (Resident resident : next.residents) if (Set.of("TAKE_FURNACE", "PLACE_FURNACE").contains(resident.task)
                || SmeltingCatalog.find(resident.recipe).isPresent()) clear(resident);
        event(next, station == null ? "Smelter disabled; carried materials retained" : "Smelter site selected at " + station.toShortString());
        LiveSnapshotValidator.validate(encode(next));
        updateState(next); data = next;
    }

    private void checkEngineeringSite(BlockPos site) {
        if (data.relocation != null) throw new IllegalArgumentException("Finish relocation before changing engineering sites");
        if (site == null) return;
        if (!world.isInBuildLimit(site) || !world.isChunkLoaded(site) || site.equals(stockpile()) || site.getSquaredDistance(stockpile()) > RADIUS * RADIUS
                || Math.abs((long) site.getY() - stockpile().getY()) > LiveEcology.VERTICAL_RANGE) {
            throw new IllegalArgumentException("Use a loaded site within 24 blocks of the stockpile and at most 12 vertically");
        }
        if (structuralPlan().containsKey(site) || data.farmPlots.contains(Pos.of(site))
                || Pos.of(site).equals(data.exchangeInput) || Pos.of(site).equals(data.exchangeOutput)) {
            throw new IllegalArgumentException("Engineering site overlaps a building, farm or exchange port");
        }
    }

    /** At most one bounded engineering proposal per 400 active ticks, after food and farm bootstrap. */
    private void planAutonomousDevelopment() throws IOException {
        if (!data.autonomousDevelopment || !data.developing || data.relocation != null
                || data.tick - data.lastDevelopmentPlanTick < 400) return;
        data.lastDevelopmentPlanTick = data.tick;
        Map<String, Integer> stock = counts(inventory());
        if (!workbenchReady() || edibleCount(stock) < livingPeople() * 2 || needsDevelopmentBootstrap(stock)) return;
        List<Resident> adults = data.residents.stream().filter(person -> person.health > 0
                && !data.society.person(person.id).child() && !person.task.equals("FLEE")
                && person.hunger < 75 && person.thirst < 75 && entities.containsKey(person.id)).toList();
        if (adults.isEmpty()) return;
        Resident planner = adults.get((int) Math.floorMod(data.tick / 400, (long) adults.size()));
        LiveResident entity = entities.get(planner.id);
        int tier = ToolCatalog.Tier.WOOD.rank();
        for (Resident adult : adults) {
            String tool = toolFor(adult, ToolCatalog.Kind.PICKAXE);
            tier = Math.max(tier, ToolCatalog.find(tool).map(ToolCatalog.Tool::rank).orElse(tier));
        }
        for (ItemStack stack : inventory()) if (LiveItemExchange.acceptableImport(stack)) {
            String id = Registries.ITEM.getId(stack.getItem()).toString();
            tier = Math.max(tier, ToolCatalog.pickaxeTier(id).orElse(tier));
        }
        Set<BlockPos> excluded = quarryExclusions();
        java.util.function.Predicate<BlockPos> neededMineral = pos -> MineralCatalog.findByBlock(
                Registries.BLOCK.getId(world.getBlockState(pos).getBlock()).toString())
                .map(mineral -> stock.getOrDefault(mineral.dropItem(), 0) + incoming(mineral.dropItem()) < 32).orElse(false);
        boolean mining = data.residents.stream().anyMatch(person -> person.health > 0
                && Set.of("MINE", "TAKE_PICKAXE").contains(person.task));
        int[] routeRequests = {0};
        var mineralRoute = resourceRoute(entity, "MINE");
        if (!mining && (data.quarryCenter == null || !LiveAutonomousDevelopment.quarryHasWork(
                world, stockpile(), data.quarryCenter.block(), excluded, tier, neededMineral))) {
            var quarry = LiveAutonomousDevelopment.findQuarry(world, stockpile(), entity.getBlockPos(), excluded, tier, data.tick,
                    neededMineral, pos -> routeRequests[0]++ < LiveAutonomousDevelopment.MAX_ROUTE_PROBES && mineralRoute.test(pos));
            if (quarry.isPresent() && !Pos.of(quarry.get()).equals(data.quarryCenter)) {
                Data next = copyData();
                next.quarryCenter = Pos.of(quarry.get());
                LiveSnapshotValidator.validate(encode(next));
                event(next, planner.id + " proposed a surface quarry at " + quarry.get().toShortString()
                        + "; existing paid mining and tool rules apply");
                data = next;
                // Share one route allowance across quarry and furnace proposals in this interval.
                return;
            }
        }
        boolean ore = List.of("minecraft:raw_iron", "minecraft:raw_copper", "minecraft:raw_gold")
                .stream().anyMatch(item -> stock.getOrDefault(item, 0) > 0);
        // Reserve a stone pick only while one is still needed. Keeping that reserve after
        // the pick has been paid for can strand an otherwise funded furnace at a finite vein.
        int furnaceStone = tier >= ToolCatalog.Tier.STONE.rank() ? 8 : 11;
        boolean furnaceFunded = stock.getOrDefault("minecraft:furnace", 0) > 0
                || stock.getOrDefault("minecraft:cobblestone", 0) >= furnaceStone;
        if (data.smelter == null && ore && furnaceFunded && stock.getOrDefault("minecraft:coal", 0) > 0) {
        // Planned and retired infrastructure, farms and the entire current quarry remain outside the site.
        Set<BlockPos> furnaceExcluded = new HashSet<>(excluded);
        data.farmPlots.forEach(pos -> furnaceExcluded.add(pos.block().up()));
        data.replantSites.forEach(pos -> furnaceExcluded.add(pos.block()));
        if (data.quarryCenter != null) for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++)
            if (dx * dx + dz * dz <= 16) furnaceExcluded.add(data.quarryCenter.block().add(dx, 0, dz));
        var furnace = LiveAutonomousDevelopment.findSmelter(world, stockpile(), furnaceExcluded, data.tick,
                pos -> constructionSpaceClear(pos, entity), pos -> routeRequests[0]++ < LiveAutonomousDevelopment.MAX_ROUTE_PROBES
                        && reachable(entity, "PLACE_FURNACE", pos));
        if (furnace.isPresent()) {
            Data next = copyData();
            next.smelter = Pos.of(furnace.get());
            LiveSnapshotValidator.validate(encode(next));
            event(next, planner.id + " planned a furnace at " + furnace.get().toShortString()
                    + "; no block placed until the real materials are crafted, carried and spent");
            data = next;
            return;
        }
        }
        if (data.sawmill != null || routeRequests[0] >= LiveAutonomousDevelopment.MAX_ROUTE_PROBES) return;
        boolean millFunded = stock.getOrDefault("minecraft:stonecutter", 0) > 0
                || stock.getOrDefault("minecraft:iron_ingot", 0) > 0 && stock.getOrDefault("minecraft:stone", 0) >= 3;
        if (!millFunded) return;
        Set<BlockPos> millExcluded = new HashSet<>(excluded);
        data.farmPlots.forEach(pos -> millExcluded.add(pos.block().up()));
        data.replantSites.forEach(pos -> millExcluded.add(pos.block()));
        if (data.quarryCenter != null) for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++)
            if (dx * dx + dz * dz <= 16) millExcluded.add(data.quarryCenter.block().add(dx, 0, dz));
        var proposal = LiveMechanicalDevelopment.findSite(world, stockpile(), entity.getBlockPos(), millExcluded, data.tick,
                pos -> constructionSpaceClear(pos, entity), pos -> routeRequests[0]++ < LiveAutonomousDevelopment.MAX_ROUTE_PROBES
                        && reachable(entity, "PLACE_MECHANICAL", pos));
        if (proposal.isPresent()) {
            Data next = copyData();
            next.mechanicalPlan = MechanicalPlan.of(proposal.get());
            next.sawmill = next.mechanicalPlan.machine;
            LiveSnapshotValidator.validate(encode(next));
            event(next, planner.id + " planned a paid water sawmill at " + next.sawmill.block().toShortString()
                    + "; existing flowing water is required, no blocks or resources created by planning");
            data = next;
        }
    }

    private Map<BlockPos, String> structuralPlan() {
        Map<BlockPos, String> plan = new LinkedHashMap<>();
        data.shelterBlocks.forEach(pos -> plan.put(pos.block(), LOG));
        data.developmentPlan.forEach(cell -> plan.put(cell.position.block(), cell.block));
        return plan;
    }

    private Map<BlockPos, String> agentStructuralPlan() {
        Map<BlockPos, String> plan = new LinkedHashMap<>();
        data.built.forEach(pos -> plan.put(pos.block(), LOG));
        data.developmentPlan.stream().filter(cell -> data.developmentBuilt.contains(cell.position))
                .forEach(cell -> plan.put(cell.position.block(), cell.block));
        data.agentBlocks.forEach(cell -> plan.put(cell.position.block(), cell.block));
        return plan;
    }

    private boolean agentSpaceClear(BlockPos position, LiveResident approachingWorker) {
        if (!world.isChunkLoaded(position)) return false;
        // A foreign pending transaction owns its target until its checkpoint finishes.
        if (WorldMutationProtection.isOwnedByAnother(world, position, blockOwner)) return false;
        Box cell = new Box(position);
        return world.getOtherEntities(null, cell, entity -> entity != approachingWorker && entity instanceof LivingEntity
                && entity.isAlive() && !entity.isSpectator() && cell.intersects(entity.getBoundingBox())).isEmpty();
    }

    private static long cargoSize(Map<String, Integer> cargo) {
        return cargo.values().stream().mapToLong(Integer::longValue).sum();
    }

    private static Recipe agentRecipe(String id) {
        if (ProductionCatalog.SAWN_PLANKS.equals(id) || SmeltingCatalog.find(id).isPresent()) return null;
        return ProductionCatalog.find(id).orElse(null);
    }

    private boolean agentCraftStationReady(Recipe recipe, BlockPos target) {
        if (!recipe.requiresWorkbench()) return true;
        if (!world.isChunkLoaded(target) || !world.getBlockState(target).isOf(Blocks.CRAFTING_TABLE)) return false;
        Map<BlockPos, String> known = agentStructuralPlan();
        // Known colony construction follows its real supports; untracked native tables retain native semantics.
        return !known.containsKey(target) || LiveAgentConstruction.supportsExisting(world, known, target);
    }

    private boolean supportedPlacement(BlockPos position, String block) {
        return supportedPlacement(position, block, null);
    }

    private boolean supportedPlacement(BlockPos position, String block, LiveResident worker) {
        return constructionSpaceClear(position, worker) && LiveStructuralSupport.canPlace(world, structuralPlan(), position,
                Registries.BLOCK.get(Identifier.of(block)).getDefaultState());
    }

    /** Construction must not entomb a child, another worker, an animal or a player. */
    private boolean constructionSpaceClear(BlockPos position) {
        return constructionSpaceClear(position, null);
    }

    private boolean constructionSpaceClear(BlockPos position, LiveResident worker) {
        if (!world.isChunkLoaded(position)) return false;
        // A neighbour's roof block must not form an escape-proof ring around somebody
        // standing on a barrel. Check this building's completed solid volume, while
        // leaving ordinary occupants below its roof and other projects unaffected.
        List<Box> volume = new ArrayList<>();
        int shelterIndex = data.shelterBlocks.indexOf(Pos.of(position));
        if (shelterIndex >= 0) {
            int first = shelterIndex / 12 * 12;
            for (int index = first; index < Math.min(first + 12, data.shelterBlocks.size()); index++)
                volume.add(new Box(data.shelterBlocks.get(index).block()));
        } else {
            BuildCell project = data.developmentPlan.stream().filter(cell -> cell.position.block().equals(position)).findFirst().orElse(null);
            if (project != null) data.developmentPlan.stream().filter(cell -> cell.project.equals(project.project))
                    .forEach(cell -> volume.add(new Box(cell.position.block())));
        }
        if (volume.isEmpty()) volume.add(new Box(position));
        Box bounds = volume.getFirst();
        for (int index = 1; index < volume.size(); index++) bounds = bounds.union(volume.get(index));
        return world.getOtherEntities(null, bounds, entity -> entity != worker && entity instanceof LivingEntity
                && entity.isAlive() && !entity.isSpectator()
                && volume.stream().anyMatch(block -> block.intersects(entity.getBoundingBox()))).isEmpty();
    }

    /** Saves a complete candidate before anyone leaves; the old barrel remains authoritative until arrival. */
    public void relocate(BlockPos requested) throws IOException {
        if (agentControlled()) throw new IllegalArgumentException("Relocation requires the baseline controller; agent relocation is not implemented");
        if (data.relocation != null) throw new IllegalArgumentException("Relocation is already in progress");
        if (!chunksReady()) throw new IllegalArgumentException("Load the colony and candidate chunks before relocating");
        if (recoveryNeeded) throw new IOException("Recover the journal before relocating");
        checkInventoryBalance(data);
        if (!store.pending().isEmpty()) checkpoint();
        capturePositions();
        synchronizeResidents();
        Set<BlockPos> excluded = new HashSet<>();
        data.shelterBlocks.forEach(pos -> excluded.add(pos.block()));
        data.developmentPlan.forEach(cell -> excluded.add(cell.position.block()));
        data.farmPlots.forEach(pos -> excluded.add(pos.block()));
        data.retiredBlocks.forEach(pos -> excluded.add(pos.block()));
        excluded.add(stockpile());
        if (data.exchangeInput != null) excluded.add(data.exchangeInput.block());
        if (data.exchangeOutput != null) excluded.add(data.exchangeOutput.block());
        excluded.addAll(engineeringFootprint());
        var plan = insideControllerTick
                ? LiveRelocationPlanner.plan(world, stockpile(), requested, data.residents.size(), data.developing,
                        excluded, residents(), relocationPlanning, performance.budget(), data.tick)
                : LiveRelocationPlanner.plan(world, stockpile(), requested, data.residents.size(), data.developing, excluded, residents());
        Data next = copyData();
        next.relocation = new Relocation();
        next.relocation.target = Pos.of(plan.target());
        next.relocation.workbench = Pos.of(plan.workbench());
        plan.shelterBlocks().stream().map(Pos::of).forEach(next.relocation.shelterBlocks::add);
        for (var cell : plan.developmentPlan()) next.relocation.developmentPlan.add(new BuildCell(
                Pos.of(cell.position()), cell.blockId(), cell.itemId(), cell.type().name()));
        plan.farmPlots().stream().map(Pos::of).forEach(next.relocation.farmPlots::add);
        next.residents.forEach(LiveSettlement::clear);
        next.unusableTicks = 0;
        event(next, "Relocation planned to " + plan.target().toShortString() + "; exchange suspended, cargo retained");
        LiveSnapshotValidator.validate(encode(next));
        updateState(next);
        data = next;
        relocationPlanning.clear();
        entities.values().forEach(LiveResident::freeze);
        unreachable.clear();
        bindInventories();
    }

    private void observeSite() throws IOException {
        if (data.relocation != null || data.tick % 20 != 0) return;
        var development = data.developmentPlan.stream().map(cell -> new LiveSitePlanner.PlannedBlock(
                cell.position.block(), cell.block, cell.material, Blueprint.Type.valueOf(cell.project))).toList();
        if (!LiveRelocationPlanner.unusable(world, data.shelterBlocks.stream().map(Pos::block).toList(), development)) {
            data.unusableTicks = 0;
            relocationPlanning.clear();
            return;
        }
        // First observation starts the grace period; do not count the preceding unobserved 20 ticks.
        data.unusableTicks = data.unusableTicks == 0 ? 1 : Math.min(601, data.unusableTicks + 20);
        if (data.unusableTicks < 600) return;
        try { relocate(null); }
        catch (LiveRelocationPlanner.PlanningPending pending) {
            waiting = pending.getMessage(); // Preserve grace period and successful earlier resident checks.
        }
        catch (IllegalArgumentException exception) {
            data.unusableTicks = 0;
            waiting = "relocation waiting: " + exception.getMessage();
        }
    }

    private BlockPos relocationHome() {
        return data.relocation != null && data.relocation.phase.equals("HAUL") ? data.relocation.target.block() : stockpile();
    }

    private boolean temporaryWorkbenchReady() {
        return data.relocation != null && world.isChunkLoaded(data.relocation.workbench.block())
                && world.getBlockState(data.relocation.workbench.block()).isOf(Blocks.CRAFTING_TABLE)
                && LiveStructuralSupport.assess(world, Map.of(data.relocation.workbench.block(), ProductionCatalog.CRAFTING_TABLE)).stable();
    }

    private BlockPos foodStore(LiveResident entity) throws IOException {
        if (edibleCount(counts(inventory())) > 0 && reachable(entity, "EAT", stockpile())) return stockpile();
        if (data.relocation != null && data.relocation.phase.equals("HAUL")) {
            BlockPos target = data.relocation.target.block();
            if (edibleCount(counts(copy(journalBarrel(target)))) > 0 && reachable(entity, "EAT", target)) return target;
        }
        return null;
    }

    private void chooseRelocation(Resident resident, LiveResident entity, Map<String, Integer> stock, Set<BlockPos> reserved) {
        Relocation move = data.relocation;
        if (move.phase.equals("HAUL")) {
            assign(resident, entity, stock.isEmpty() ? "ARRIVE" : "HAUL_TAKE", stock.isEmpty() ? move.target.block() : stockpile());
            return;
        }
        String material = ProductionCatalog.BARREL;
        BlockPos destination = move.target.block();
        if (stock.getOrDefault(material, 0) == 0 && incoming(material) == 0 && !workbenchReady()) {
            material = ProductionCatalog.CRAFTING_TABLE;
            destination = move.workbench.block();
        }
        if (reserved.contains(destination) || !world.isChunkLoaded(destination)
                || !world.getBlockState(destination).isAir()
                || !world.getBlockState(destination.down()).isSolidBlock(world, destination.down())) {
            resident.lastDecision = "Relocation waits for the building site to be available";
            entity.freeze(); return;
        }
        if (stock.getOrDefault(material, 0) > 0) {
            if (!reachable(entity, "PLACE_MOVE_BUILD", destination)) {
                resident.lastDecision = "No accessible route to the relocation building site";
                entity.freeze(); return;
            }
            assign(resident, entity, "TAKE_MOVE_BUILD", stockpile());
            if (resident.task.equals("TAKE_MOVE_BUILD")) { resident.destination = Pos.of(destination); resident.material = material; }
        } else if (!requestMaterial(resident, entity, material, 1, stock, reserved)) {
            resident.lastDecision = "Relocation needs " + material + "; waiting for reachable materials or another worker";
            entity.freeze();
        }
    }

    private void finishRelocation() throws IOException {
        if (data.relocation == null || !data.relocation.phase.equals("HAUL") || !counts(inventory()).isEmpty()) return;
        BlockPos target = data.relocation.target.block();
        for (Resident resident : data.residents) {
            if (!resident.cargo.isEmpty() || resident.haul != null) return;
            if (resident.health > 0) {
                LiveResident entity = entities.get(resident.id);
                if (entity == null || entity.isRemoved() || !entity.near(target, 6)) return;
            }
        }
        if (data.residents.stream().noneMatch(resident -> resident.health > 0)) return;
        // No relative/old endpoint journal may survive the anchor switch.
        checkpoint();
        capturePositions();
        Data next = copyData();
        BlockPos old = stockpile();
        Pos oldInput = data.exchangeInput, oldOutput = data.exchangeOutput;
        Set<Pos> retired = new java.util.LinkedHashSet<>(next.retiredBlocks);
        retired.add(next.stockpile);
        retired.addAll(next.shelterBlocks);
        next.developmentPlan.forEach(cell -> retired.add(cell.position));
        retired.add(next.relocation.workbench);
        engineeringFootprint().stream().map(Pos::of).forEach(retired::add);
        next.retiredBlocks = new ArrayList<>(retired);
        next.stockpile = next.relocation.target;
        next.shelterBlocks = next.relocation.shelterBlocks;
        next.developmentPlan = next.relocation.developmentPlan;
        next.farmPlots = next.relocation.farmPlots;
        next.built.clear(); next.developmentBuilt.clear();
        next.exchangeInput = null; next.exchangeOutput = null; next.exportReserves.clear();
        next.quarryCenter = null; next.sawmill = null; next.smelter = null; next.mechanicalPlan = null;
        next.relocation = null; next.unusableTicks = 0;
        // A move does not erase observed stumps still in the new working area. Forget only
        // out-of-range or now-reserved columns; no new site or sapling is invented here.
        next.replantSites.removeIf(site -> !usableReplantSite(next, site));
        next.residents.forEach(LiveSettlement::clear);
        event(next, "Relocation completed from " + old.toShortString() + " to " + target.toShortString()
                + "; all stock carried, old buildings retained, exchange ports detached");
        LiveSnapshotValidator.validate(encode(next));
        commit(next, List.of());
        LiveInventoryProtection.unbind(world, old);
        if (oldInput != null) LiveInventoryProtection.unbind(world, oldInput.block());
        if (oldOutput != null) LiveInventoryProtection.unbind(world, oldOutput.block());
        bindInventories();
        unreachable.clear();
        exchangeWaiting = "";
        entities.values().forEach(LiveResident::freeze);
    }

    private DefaultedList<ItemStack> haulInventory(String value) throws IOException {
        if (value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > 1_048_576) {
            throw new IOException("Invalid relocation cargo");
        }
        try {
            NbtCompound nbt = StringNbtReader.parse(value);
            // Require the canonical one-slot representation, so hidden slots can never be discarded.
            DefaultedList<ItemStack> items = DefaultedList.ofSize(1, ItemStack.EMPTY);
            Inventories.readNbt(nbt, items, world.getRegistryManager());
            ItemStack stack = items.getFirst();
            if (stack.isEmpty() || stack.getCount() > Math.min(64, stack.getMaxCount())
                    || !StringNbtReader.parse(inventoryString(items)).equals(nbt)) throw new IOException("Invalid relocation cargo");
            return items;
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) {
            throw new IOException("Malformed relocation cargo", exception);
        }
    }

    private static boolean insertExact(DefaultedList<ItemStack> target, ItemStack item) {
        int count = item.getCount();
        int limit = Math.min(64, item.getMaxCount());
        for (ItemStack stack : target) {
            if (stack.isEmpty() || !ItemStack.areItemsAndComponentsEqual(stack, item)) continue;
            int moved = Math.min(count, Math.max(0, limit - stack.getCount()));
            stack.increment(moved); count -= moved;
        }
        for (int slot = 0; slot < target.size() && count > 0; slot++) {
            if (!target.get(slot).isEmpty()) continue;
            int moved = Math.min(count, limit);
            target.set(slot, item.copyWithCount(moved)); count -= moved;
        }
        return count == 0;
    }

    public void configureInput(BlockPos position) throws IOException { configurePort(true, position); }
    public void configureOutput(BlockPos position) throws IOException { configurePort(false, position); }

    private void configurePort(boolean input, BlockPos position) throws IOException {
        if (data.relocation != null) throw new IllegalArgumentException("Exchange configuration is suspended during relocation");
        if (!store.pending().isEmpty()) throw new IOException("Recover the pending journal before configuring exchange");
        Pos other = input ? data.exchangeOutput : data.exchangeInput;
        Pos current = input ? data.exchangeInput : data.exchangeOutput;
        if (position != null) {
            if (position.equals(stockpile()) || other != null && position.equals(other.block())
                    || LiveInventoryProtection.isBound(world, position) && (current == null || !current.block().equals(position))
                    || position.getSquaredDistance(stockpile()) > 16 * 16
                    || !world.isInBuildLimit(position) || !world.isChunkLoaded(position)
                    || !(world.getBlockEntity(position) instanceof BarrelBlockEntity)) {
                throw new IllegalArgumentException("Use a separate loaded barrel within 16 blocks; input, output and stockpile must differ");
            }
            if (data.shelterBlocks.contains(Pos.of(position)) || data.developmentPlan.stream()
                    .anyMatch(cell -> cell.position.equals(Pos.of(position))) || Pos.of(position).equals(data.quarryCenter)
                    || Pos.of(position).equals(data.sawmill) || Pos.of(position).equals(data.smelter)) {
                throw new IllegalArgumentException("Exchange barrel must be outside planned buildings and engineering sites");
            }
        }
        Data next = copyData();
        Pos previous = input ? next.exchangeInput : next.exchangeOutput;
        if (input) next.exchangeInput = position == null ? null : Pos.of(position);
        else next.exchangeOutput = position == null ? null : Pos.of(position);
        event(next, (input ? "Input" : "Output") + " exchange barrel " + (position == null ? "disabled" : position.toShortString()));
        validate(next);
        updateState(next);
        data = next;
        if (previous != null) LiveInventoryProtection.unbind(world, previous.block());
        if (position != null) LiveInventoryProtection.bind(world, position, false);
        exchangeWaiting = "";
    }

    public void setExportReserve(String item, int keep) throws IOException {
        if (!StockpileExchange.supportedItems().contains(item) || keep < 0) {
            throw new IllegalArgumentException("Choose a supported colony item and a nonnegative stockpile reserve");
        }
        Data next = copyData();
        next.exportReserves.put(item, keep);
        event(next, "Export enabled for " + item + "; keep at least " + keep + " in stockpile");
        validate(next);
        updateState(next);
        data = next;
    }

    public void removeExportRule(String item) throws IOException {
        Data next = copyData();
        next.exportReserves.remove(item);
        event(next, "Export disabled for " + item);
        updateState(next);
        data = next;
    }

    public String exchangeStatus() {
        return "Exchange input=" + (data.exchangeInput == null ? "off" : data.exchangeInput.block().toShortString())
                + " | output=" + (data.exchangeOutput == null ? "off" : data.exchangeOutput.block().toShortString())
                + " | keep=" + data.exportReserves + " | imported=" + data.imported + " | exported=" + data.exported
                + (exchangeWaiting.isEmpty() ? "" : " | " + exchangeWaiting);
    }

    public String status() {
        long alive = data.residents.stream().filter(resident -> resident.health > 0).count();
        String stock;
        try { stock = counts(inventory()).toString(); }
        catch (IOException exception) { stock = "unavailable"; }
        return "Genesis live tick=" + data.tick + " " + (data.paused ? "paused" : "running")
                + " | controller=" + data.controller + ":" + data.controllerId
                + " | needs=" + data.needs.description()
                + " | alive=" + alive + "/" + data.residents.size() + " | shelter blocks=" + intactShelterBlocks()
                + "/" + data.shelterBlocks.size() + " | stock=" + stock
                + (data.developing ? " | development=" + intactDevelopmentBlocks() + "/" + data.developmentPlan.size()
                + " | farm plots=" + data.farmPlots.size() + " | crafted=" + data.crafted : "")
                + " | repairs=" + damagedBlocks() + " | unloaded=" + unobservedBuiltBlocks()
                + (data.relocation == null ? "" : " | relocation=" + data.relocation.phase + " -> " + data.relocation.target.block().toShortString())
                + " | harvested=" + data.produced + " | used=" + data.consumed
                + (!data.imported.isEmpty() || !data.exported.isEmpty() ? " | imported=" + data.imported + " | exported=" + data.exported : "")
                + (exchangeWaiting.isEmpty() ? "" : " | " + exchangeWaiting)
                + (waiting.isEmpty() ? "" : " | " + waiting);
    }

    public void setPaused(boolean paused) throws IOException {
        if (paused) { data.paused = true; suspendAgentWork(); }
        reconcileResidentHealth();
        if (!paused && (agentStopFailed || closing)) throw new IOException("Agent work is stopped or unconfirmed; colony remains paused");
        agentObservations.clear();
        data.paused = paused;
        if (paused) entities.values().forEach(LiveResident::freeze);
        refreshActivities();
        capturePositions();
        updateState(data);
    }

    /** Call once per Minecraft tick, after vanilla entities have updated their navigation. */
    public void tick() throws IOException {
        performance.beginTick(sharedPerformance ? world.getServer().getTicks() : ++performanceTick);
        var monitor = performance.monitor("live");
        var started = monitor.start();
        insideControllerTick = true;
        try (var ignored = resourceIndex.activate()) {
            tickControlled();
        } finally {
            refreshActivities();
            insideControllerTick = false;
            performance.backlog("resource_scan_cells", resourceIndex.pendingCells());
            monitor.end(started);
        }
    }

    private void tickControlled() throws IOException {
        if (closed) return;
        drainDeferredAgentStops();
        reportAgentStopFailures();
        // Native damage continues while the colony is paused or some other chunk is absent.
        // Observe it before either early return and before projection recreation.
        reconcileResidentHealth();
        capturePositions();
        if (closing) {
            suspendAgentWork();
            entities.values().forEach(LiveResident::freeze);
            return;
        }
        if (!chunksReady()) {
            waiting = "waiting for loaded chunks";
            suspendAgentWork();
            entities.values().forEach(LiveResident::freeze);
            entities.entrySet().removeIf(entry -> {
                LiveResident entity = entry.getValue();
                if (entity.isRemoved() || !world.isChunkLoaded(entity.getBlockPos())) {
                    entity.discard();
                    return true;
                }
                return false;
            });
            return;
        }
        waiting = agentStopFailed ? "Agent work stop failed; termination is unconfirmed" : "";
        if (recoveryNeeded) {
            suspendAgentWork();
            store.recover(access);
            checkpoint();
            recoveryNeeded = false;
            unfreezePorts();
        }
        // A retained FULL chunk can expose blocks while vanilla stops its entities.
        // Keep recovery/save eligibility separate, but never advance people without
        // their native movement ticks or keep probing that inactive stockpile.
        if (!entityTicksReady()) {
            waiting = "waiting for entity-ticking chunks";
            suspendAgentWork();
            entities.values().forEach(LiveResident::freeze);
            return;
        }
        checkInventoryBalance(data);
        synchronizeResidents();
        entities.values().forEach(entity -> entity.setPathBudget(performance.budget()));
        if (data.paused) {
            suspendAgentWork();
            entities.values().forEach(LiveResident::freeze);
            return;
        }
        data.tick++;
        Set<BlockPos> anchors = new LinkedHashSet<>();
        anchors.add(stockpile());
        if (data.relocation != null) anchors.add(data.relocation.target.block());
        resourceIndex.configure(world, anchors);
        resourceIndex.advance(performance.budget());
        unreachable.values().forEach(targets -> targets.entrySet().removeIf(entry -> entry.getValue() <= data.tick));
        try {
            if (data.relocation == null && data.tick % 20 == 0) exchange();
            if (!agentControlled()) observeSite();
            if (data.tick % 20 == 0) advanceSociety();
            if (!data.paused && !closing && !agentControlled()) planAutonomousDevelopment();
            for (int offset = 0; offset < data.residents.size(); offset++) {
                if (data.paused || closing) break;
                int index = (offset + (int) (data.tick % data.residents.size())) % data.residents.size();
                Resident resident = data.residents.get(index);
                LiveResident entity = entities.get(resident.id);
                if (entity == null || entity.isRemoved() || terminalResidents.contains(resident.id) || resident.health <= 0) continue;
                resident.hunger = Math.min(100, resident.hunger + data.needs.hungerPerTick());
                resident.thirst = Math.min(100, resident.thirst + data.needs.thirstPerTick());
                resident.fatigue = Math.min(100, resident.fatigue + data.needs.fatiguePerTick());
                // Observe this body's current cell on this active tick only; unknown, pause and unloaded time do not accrue exposure.
                var air = EnvironmentalBurden.step(resident.environmentalBurden,
                        FactoryRuntime.pollutionAt(world, entity.getBlockPos()), 1, true);
                resident.environmentalBurden = air.state();
                resident.fatigue = Math.min(100, resident.fatigue + air.fatigueGain());
                if (resident.hunger >= 95 || resident.thirst >= 95)
                    resident.health = Math.max(0, resident.health - data.needs.deprivationDamagePerTick());
                else if (air.healthLoss() == 0) resident.health = Math.min(100, resident.health + data.needs.recoveryPerTick());
                resident.health = Math.max(0, resident.health - air.healthLoss());
                if (resident.health == 0) {
                    recordResidentDeath(resident, entity, air.healthLoss() > 0 ? "environmental exposure" : "unmet needs");
                    persistResidentChanges();
                    if (agentStopFailed) throw new IOException("Agent work termination is unconfirmed");
                    continue;
                }
                applyResidentHealth(resident, entity);
                if (!agentControlled() && respondToDanger(resident, entity, index)) continue;
                if (!agentControlled() && data.society.person(resident.id).child()) {
                    childTick(index, entity);
                    continue;
                }
                if (!agentControlled() && resident.target != null && data.tick % 20 == index % 20 && urgentNeedCanBeMet(resident, entity)) {
                    cancel(resident, entity, "Urgent need interrupted work");
                }
                if (resident.task.equals("IDLE")) {
                    if (!agentControlled() && data.tick % 20 == index % 20) {
                        resident.decisionSource = "BASELINE"; resident.actionResult = "NONE";
                        choose(resident, entity);
                    } else if (agentControlled()) entity.freeze();
                } else work(index, entity);
                Resident current = data.residents.get(index);
                updateHeldItem(current, entity);
            }
            // Native growth/leaf decay can change edited blocks on the next world tick.
            // Finish one synchronous checkpoint for this whole batch before those ticks run.
            persistResidentChanges();
            if (!store.pending().isEmpty()) checkpoint();
            else if (data.tick % 100 == 0) updateState(data);
            if (!data.paused && !closing && !agentControlled()) finishRelocation();
        } catch (IOException | RuntimeException exception) {
            // A prepared action may already be authoritative even if world application failed.
            // Never overwrite it with the pre-action in-memory state.
            data = decode(store.state());
            if (overlayTerminalResidents(data)) residentStateDirty = true;
            data.paused = true;
            recoveryNeeded = !store.pending().isEmpty();
            freezeInventories();
            drainDeferredAgentStops();
            suspendAgentWork();
            entities.values().forEach(LiveResident::freeze);
            try { persistResidentChanges(); }
            catch (IOException saveFailure) { exception.addSuppressed(saveFailure); }
            throw exception;
        }
    }

    /** At most one stack in each direction; checkpoints finish before vanilla can touch a port again. */
    private void exchange() throws IOException {
        exchangeWaiting = "";
        BarrelBlockEntity input = readyPort(data.exchangeInput, "Input");
        if (input != null) {
            var stock = inventory();
            var external = copy(input);
            var plan = LiveItemExchange.planImport(stock, external);
            if (plan.isPresent()) transfer(input.getPos(), true, stock, external, plan.get());
        }
        BarrelBlockEntity output = readyPort(data.exchangeOutput, "Output");
        if (output != null) {
            var stock = inventory();
            var external = copy(output);
            for (var rule : data.exportReserves.entrySet()) {
                var plan = LiveItemExchange.planExport(stock, external, rule.getKey(), rule.getValue());
                if (plan.isPresent()) { transfer(output.getPos(), false, stock, external, plan.get()); break; }
            }
        }
    }

    private BarrelBlockEntity readyPort(Pos position, String kind) {
        if (position == null) return null;
        if (!world.isChunkLoaded(position.block())) {
            exchangeWaiting = kind + " exchange is waiting for its chunk";
            return null;
        }
        if (!(world.getBlockEntity(position.block()) instanceof BarrelBlockEntity barrel)) {
            exchangeWaiting = kind + " exchange barrel is missing; no inventory was recreated";
            return null;
        }
        return barrel;
    }

    private void transfer(BlockPos port, boolean importing, DefaultedList<ItemStack> beforeStock,
                          DefaultedList<ItemStack> beforeExternal, LiveItemExchange.Plan plan) throws IOException {
        // The external barrel may not have been saved since a vanilla GUI or hopper changed it.
        // Persist this exact baseline before preparing a strict before/after recovery journal.
        if (!store.pending().isEmpty()) checkpoint();
        CheckedWorldFlush.flush(world, List.of(stockpile(), port));
        Data next = copyData();
        add(importing ? next.imported : next.exported, plan.item(), plan.amount());
        event(next, (importing ? "Imported " : "Exported ") + plan.amount() + " " + plan.item() + " via " + port.toShortString());
        LiveInventoryProtection.setFrozen(world, port, true);
        try {
            commit(next, List.of(inventoryChange(beforeStock, plan.stock()),
                    new Change(exchangeKey(port), inventoryString(beforeExternal), inventoryString(plan.external()))));
            checkpoint();
            LiveInventoryProtection.setFrozen(world, port, false);
        } catch (IOException | RuntimeException exception) {
            // Keep both endpoints protected until the pending transaction has been recovered.
            freezeInventories();
            throw exception;
        }
    }

    private void bindInventories() {
        LiveInventoryProtection.bind(world, stockpile(), true);
        if (data.relocation != null) LiveInventoryProtection.bind(world, data.relocation.target.block(), true);
        if (data.exchangeInput != null) LiveInventoryProtection.bind(world, data.exchangeInput.block(), false);
        if (data.exchangeOutput != null) LiveInventoryProtection.bind(world, data.exchangeOutput.block(), false);
    }

    public void freezeInventories() {
        bindInventories();
        LiveInventoryProtection.setFrozen(world, stockpile(), true);
        if (data.relocation != null) LiveInventoryProtection.setFrozen(world, data.relocation.target.block(), true);
        if (data.exchangeInput != null) LiveInventoryProtection.setFrozen(world, data.exchangeInput.block(), true);
        if (data.exchangeOutput != null) LiveInventoryProtection.setFrozen(world, data.exchangeOutput.block(), true);
    }

    private void unfreezePorts() {
        LiveInventoryProtection.setFrozen(world, stockpile(), false);
        if (data.relocation != null) LiveInventoryProtection.setFrozen(world, data.relocation.target.block(), false);
        if (data.exchangeInput != null) LiveInventoryProtection.setFrozen(world, data.exchangeInput.block(), false);
        if (data.exchangeOutput != null) LiveInventoryProtection.setFrozen(world, data.exchangeOutput.block(), false);
    }

    private void unbindInventories() {
        LiveInventoryProtection.unbind(world, stockpile());
        if (data.relocation != null) LiveInventoryProtection.unbind(world, data.relocation.target.block());
        if (data.exchangeInput != null) LiveInventoryProtection.unbind(world, data.exchangeInput.block());
        if (data.exchangeOutput != null) LiveInventoryProtection.unbind(world, data.exchangeOutput.block());
    }

    private void choose(Resident resident, LiveResident entity) throws IOException {
        Map<String, Integer> stock = counts(inventory());
        if (resident.thirst >= 60) {
            BlockPos water = findWater(entity);
            if (water != null) {
                assign(resident, entity, "DRINK", water);
                if (resident.task.equals("DRINK")) return;
            }
        }
        if (waitingForAdultAid(resident, entity)) {
            assign(resident, entity, "REST", entity.getBlockPos());
            resident.lastDecision = "Accepted a nearby offer of food; waiting briefly for delivery";
            return;
        }
        BlockPos foodStore = resident.hunger >= 55 ? foodStore(entity) : null;
        if (resident.hunger >= 55 && foodStore != null) {
            assign(resident, entity, "EAT", foodStore);
            return;
        }
        if (resident.haul != null) {
            assign(resident, entity, "HAUL_DEPOSIT", data.relocation.target.block());
            return;
        }
        // Drinking and eating preserve carried items, including interrupted recipe ingredients.
        if (!resident.cargo.isEmpty()) {
            assign(resident, entity, "DEPOSIT", stockpile());
            return;
        }
        if (chooseEstate(resident, entity)) return;
        if (chooseChildCare(resident, entity)) return;
        if (chooseAdultAid(resident, entity)) return;
        Set<BlockPos> reserved = reserved(resident);
        if (data.relocation != null) {
            if (resident.fatigue >= 70) { assign(resident, entity, "REST", relocationHome()); return; }
            if (resident.hunger > 75 && foodStore == null) {
                var food = LiveEcology.findBerries(world, stockpile(), RADIUS, reserved, resourceRoute(entity, "BERRIES"));
                if (food.isPresent()) { assign(resident, entity, "BERRIES", food.get()); return; }
            }
            chooseRelocation(resident, entity, stock, reserved);
            return;
        }
        // Process the harvest before assigning another round of planting or harvesting.
        if (data.developing && workbenchReady() && stock.getOrDefault(WHEAT, 0) >= 3
                && stock.getOrDefault(BREAD, 0) + incoming(BREAD) < data.residents.size() * 3
                && requestRecipe(resident, entity, ProductionCatalog.require(BREAD), stock, reserved)) return;
        if (resident.hunger > 75) {
            var food = LiveEcology.findBerries(world, stockpile(), RADIUS, reserved, resourceRoute(entity, "BERRIES"));
            if (food.isPresent()) { assign(resident, entity, "BERRIES", food.get()); return; }
            if (data.developing && workbenchReady()) {
                var wheat = LiveFarming.findMatureWheat(world, stockpile(), 16, reserved, resourceRoute(entity, "WHEAT"));
                if (wheat.isPresent()) { assign(resident, entity, "WHEAT", wheat.get()); return; }
            }
        }
        if (resident.fatigue >= 70) { assign(resident, entity, "REST", stockpile()); return; }
        if (data.developing && chooseFarming(resident, entity, stock, reserved)) return;
        int foodInTransit = data.residents.stream().filter(a -> a.health > 0).mapToInt(a -> a.cargo.getOrDefault(BERRY, 0)
                + (a.task.equals("BERRIES") ? 2 : 0)).sum();
        if (edibleCount(stock) + foodInTransit < data.residents.size() * 3
                || resident.hunger > 75) {
            var food = LiveEcology.findBerries(world, stockpile(), RADIUS, reserved, resourceRoute(entity, "BERRIES"));
            if (food.isPresent()) { assign(resident, entity, "BERRIES", food.get()); return; }
        }
        if (chooseBerryGarden(resident, entity, stock)) return;
        // Start native regrowth while construction and mining are still using the remaining stock.
        if (stock.getOrDefault(SAPLING, 0) > 0) for (Pos site : data.replantSites) {
            if (!usableReplantSite(data, site) || reserved.contains(site.block())
                    || LiveEcology.planPlantOak(world, site.block()).isEmpty()) continue;
            if (reachable(entity, "PLANT", site.block())) {
                assign(resident, entity, "TAKE_SAPLING", stockpile());
                if (resident.task.equals("TAKE_SAPLING")) resident.destination = site;
                return;
            }
        }
        boolean bootstrap = needsDevelopmentBootstrap(stock);
        if (chooseRepair(resident, entity, stock, reserved, bootstrap)) return;
        if (!bootstrap && chooseMechanicalConstruction(resident, entity, stock, reserved)) return;
        if (data.developing && chooseDevelopment(resident, entity, stock, reserved, bootstrap)) return;
        if (data.smelter != null && chooseSmelting(resident, entity, stock, reserved)) return;
        if (data.quarryCenter != null && chooseMining(resident, entity, stock, reserved, bootstrap)) return;
        if (!bootstrap && data.mechanicalPlan != null && sawmillPowered()
                && stock.getOrDefault(ProductionCatalog.OAK_PLANKS, 0) + incoming(ProductionCatalog.OAK_PLANKS) < 12
                && stock.getOrDefault(LOG, 0) > 0
                && requestRecipe(resident, entity, ProductionCatalog.require(ProductionCatalog.SAWN_PLANKS), stock, reserved)) return;
        Pos site = !bootstrap && stock.getOrDefault(LOG, 0) > 0 ? nextBuildSite(reserved, entity, false, true) : null;
        if (site != null) {
            assign(resident, entity, "TAKE_LOG", stockpile());
            if (resident.task.equals("TAKE_LOG")) resident.destination = site;
            return;
        }
        int inTransit = data.residents.stream().filter(a -> a.health > 0).mapToInt(a -> a.cargo.getOrDefault(LOG, 0)
                + (a.task.equals("WOOD") ? 4 : 0)).sum();
        long emptyShelterCells = data.shelterBlocks.stream().filter(pos -> emptyBuildingCell(pos.block())).count();
        if (!bootstrap && stock.getOrDefault(LOG, 0) + inTransit < emptyShelterCells) {
            Set<BlockPos> treesExcluded = new HashSet<>(reserved);
            treesExcluded.addAll(quarryExclusions());
            data.shelterBlocks.forEach(block -> treesExcluded.add(block.block()));
            data.developmentPlan.forEach(block -> treesExcluded.add(block.position.block()));
            data.retiredBlocks.forEach(pos -> treesExcluded.add(pos.block()));
            var log = LiveEcology.findOakLog(world, stockpile(), RADIUS, treesExcluded, resourceRoute(entity, "WOOD"));
            if (log.isPresent()) { assign(resident, entity, "WOOD", log.get()); return; }
            var obstruction = LiveEcology.findOakObstruction(world, stockpile(), RADIUS, treesExcluded, resourceRoute(entity, "LEAVES"));
            if (obstruction.isPresent()) { assign(resident, entity, "LEAVES", obstruction.get()); return; }
        }
        long localReplantSites = data.replantSites.stream().filter(replantSite -> usableReplantSite(data, replantSite)).count();
        if (stock.getOrDefault(SAPLING, 0) < localReplantSites) {
            var leaves = LiveEcology.findOakLeaves(world, stockpile(), RADIUS, reserved, resourceRoute(entity, "LEAVES"));
            if (leaves.isPresent()) { assign(resident, entity, "LEAVES", leaves.get()); return; }
        }
        resident.lastDecision = resourceIndex.firstPassComplete()
                ? bootstrap ? "Waiting for workshop or first farm tool; optional construction deferred"
                        : "No reachable work or materials; inspect local resources and planned sites"
                : "Surveying loaded terrain for food, water and materials";
        entity.freeze();
    }

    /** A scheduled recipe has not necessarily paid for its inputs yet. Protect the first usable farm tools. */
    private boolean needsDevelopmentBootstrap(Map<String, Integer> stock) throws IOException {
        if (!data.developing) return false;
        if (!workbenchReady()) return true;
        boolean seeds = stock.getOrDefault(SEED, 0) > 0 || data.residents.stream()
                .anyMatch(worker -> worker.health > 0 && worker.cargo.getOrDefault(SEED, 0) > 0);
        if (!seeds || data.residents.stream().anyMatch(worker -> worker.health > 0
                && toolFor(worker, ToolCatalog.Kind.HOE) != null)) return false;
        for (ItemStack stack : inventory()) {
            if (LiveItemExchange.acceptableImport(stack) && ToolCatalog.find(Registries.ITEM.getId(stack.getItem()).toString())
                    .filter(tool -> tool.kind() == ToolCatalog.Kind.HOE).isPresent()) return false;
        }
        return data.farmPlots.stream().anyMatch(plot -> LiveFarming.planTill(world, plot.block()).isPresent());
    }

    private int livingPeople() {
        return (int) data.residents.stream().filter(person -> person.health > 0).count();
    }

    private boolean chooseBerryGarden(Resident resident, LiveResident entity, Map<String, Integer> stock) {
        boolean busy = data.residents.stream().anyMatch(person -> person.health > 0
                && Set.of(LiveBerryCultivation.TAKE_TASK, LiveBerryCultivation.PLANT_TASK).contains(person.task));
        if (!LiveBerryCultivation.maySpendBerry(stock.getOrDefault(BERRY, 0), edibleCount(stock), livingPeople(), busy)) return false;
        Set<BlockPos> excluded = berryExclusions(resident);
        var site = LiveBerryCultivation.findSite(world, stockpile(), livingPeople(), excluded, data.tick,
                pos -> usableReplantSite(data, Pos.of(pos)) && constructionSpaceClear(pos),
                pos -> reachable(entity, LiveBerryCultivation.PLANT_TASK, pos));
        if (site.isEmpty()) return false;
        assign(resident, entity, LiveBerryCultivation.TAKE_TASK, stockpile());
        if (resident.task.equals(LiveBerryCultivation.TAKE_TASK)) resident.destination = Pos.of(site.get());
        return true;
    }

    /** Preserve infrastructure access and other workers' reservations, but not this planter's own destination. */
    private Set<BlockPos> berryExclusions(Resident worker) {
        Set<BlockPos> excluded = new HashSet<>(quarryExclusions());
        data.replantSites.forEach(site -> excluded.add(site.block()));
        excluded.addAll(unreachable.getOrDefault(worker.id, Map.of()).keySet());
        for (Resident person : data.residents) {
            if (person.health <= 0 || person.id.equals(worker.id)) continue;
            if (person.target != null) excluded.add(person.target.block());
            if (person.destination != null) excluded.add(person.destination.block());
        }
        return excluded;
    }

    private boolean availableBerrySite(Resident worker, BlockPos site) {
        return data.relocation == null && usableReplantSite(data, Pos.of(site))
                && LiveBerryCultivation.isGardenSite(world, stockpile(), site, berryExclusions(worker))
                && constructionSpaceClear(site);
    }

    /** Replant only observed local columns outside current and abandoned infrastructure. */
    private static boolean usableReplantSite(Data state, Pos site) {
        if (Math.abs((long) site.y - state.stockpile.y) > LiveEcology.VERTICAL_RANGE
                || site.block().getSquaredDistance(state.stockpile.block()) > RADIUS * RADIUS
                || sameColumn(site, state.stockpile) || sameColumn(site, state.exchangeInput)
                || sameColumn(site, state.exchangeOutput) || sameColumn(site, state.smelter)) return false;
        if (state.shelterBlocks.stream().anyMatch(part -> sameColumn(site, part))
                || state.developmentPlan.stream().anyMatch(part -> sameColumn(site, part.position))
                || state.farmPlots.stream().anyMatch(part -> sameColumn(site, part))
                || state.retiredBlocks.stream().anyMatch(part -> sameColumn(site, part))) return false;
        if (state.quarryCenter != null) {
            long dx = (long) site.x - state.quarryCenter.x, dz = (long) site.z - state.quarryCenter.z;
            if (Math.abs(dx) <= 4 && Math.abs(dz) <= 4 && dx * dx + dz * dz <= 16) return false;
        }
        return state.sawmill == null || Math.abs((long) site.x - state.sawmill.x) > 2
                || Math.abs((long) site.z - state.sawmill.z) > 2;
    }

    private static boolean sameColumn(Pos first, Pos second) {
        return second != null && first.x == second.x && first.z == second.z;
    }

    private List<LiveSociety.Observation> societyObservations() {
        return data.residents.stream().map(person -> new LiveSociety.Observation(person.id,
                person.x, person.y, person.z, person.health, person.hunger, person.thirst, person.fatigue,
                LiveEnvironment.stress(world, BlockPos.ofFloored(person.x, person.y, person.z)))).toList();
    }

    private int housingCapacity() {
        int capacity = 0;
        // Every twelve cells form one paid, planned lean-to, accommodating four residents.
        for (int first = 0; first + 12 <= data.shelterBlocks.size(); first += 12) {
            boolean complete = true;
            for (int cell = first; cell < first + 12; cell++) {
                BlockPos pos = data.shelterBlocks.get(cell).block();
                if (!world.isChunkLoaded(pos) || !world.getBlockState(pos).isOf(Blocks.OAK_LOG)) { complete = false; break; }
            }
            if (complete) capacity += 4;
        }
        return capacity;
    }

    private LiveSociety.Habitat societyHabitat() throws IOException {
        return new LiveSociety.Habitat(edibleCount(counts(inventory())), housingCapacity(),
                resourceIndex.observedWater(world, stockpile()));
    }

    private void advanceSociety() throws IOException {
        var observations = societyObservations();
        var habitat = societyHabitat();
        int previousPlans = data.society.plans().size();
        data.society = LiveSociety.advance(data.society, data.tick, observations, habitat, socialMode(data));
        if (data.society.plans().size() > previousPlans) event(data, "Adults independently agreed to a family plan; birth still depends on food, water and shelter");
        for (Resident resident : data.residents) {
            var life = data.society.person(resident.id);
            var entity = entities.get(resident.id);
            if (!life.alive() && resident.health > 0) {
                recordResidentDeath(resident, entity, "the simulation age limit");
            }
            if (entity != null && !entity.isRemoved()) LiveResidentAppearance.apply(entity, resident.id, life.child());
        }
        // Age deaths must reach disk before any subsequent birth, craft, or resource transaction.
        persistResidentChanges();
        if (agentStopFailed) throw new IOException("Agent work termination is unconfirmed");
        if (data.paused || closing) return;
        // Relocation already commits a separate inventory migration; wait until its destination is established.
        if (data.relocation != null) return;
        if (!agentControlled() && data.tick % 1200 == 0 && data.residents.size() < LiveSociety.MAX_PEOPLE
                && data.shelterBlocks.size() < 96 && housingCapacity() * 3 == data.shelterBlocks.size()) {
            long living = data.residents.stream().filter(person -> person.health > 0).count();
            if (living >= housingCapacity() && habitat.foodItems() >= living * 2 && habitat.waterAvailable()) {
                Set<BlockPos> reserved = new HashSet<>(structuralPlan().keySet());
                data.farmPlots.forEach(pos -> reserved.add(pos.block()));
                data.retiredBlocks.forEach(pos -> reserved.add(pos.block()));
                if (data.exchangeInput != null) reserved.add(data.exchangeInput.block());
                if (data.exchangeOutput != null) reserved.add(data.exchangeOutput.block());
                reserved.addAll(engineeringFootprint());
                if (data.quarryCenter != null) {
                    // Excavated cells are air but remain part of the player's designated quarry.
                    // The site planner reserves columns, so this bounded disk covers its mining footprint.
                    for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++)
                        if (dx * dx + dz * dz <= 16) reserved.add(data.quarryCenter.block().add(dx, 0, dz));
                }
                try {
                    var extension = LiveSitePlanner.shelters(world, stockpile(), 1, reserved);
                    Data next = copyData();
                    next.shelterBlocks.addAll(extension.stream().map(Pos::of).toList());
                    // An automatic plan must satisfy the same persisted infrastructure exclusions
                    // as an operator command; reject before changing the authoritative in-memory state.
                    LiveSnapshotValidator.validate(encode(next));
                    event(next, "Population needs more housing; one additional shelter planned using existing construction and real materials");
                    data = next;
                } catch (IllegalArgumentException noSite) {
                    event(data, "Housing expansion is waiting for a clear supported site");
                }
            }
        }
        for (LiveSociety.Birth birth : LiveSociety.dueBirths(data.society, data.tick, societyObservations(), societyHabitat())) {
            Resident mother = data.residents.stream().filter(person -> person.id.equals(birth.ovaId())).findFirst().orElseThrow();
            BlockPos position = BlockPos.ofFloored(mother.x, mother.y, mother.z);
            if (!world.isChunkLoaded(position) || !LiveEcology.walkable(world, position)) continue;
            var before = inventory(); var after = copy(before);
            Map<String, Integer> consumed = new LinkedHashMap<>();
            for (int meal = 0; meal < birth.foodCost(); meal++) {
                String food = availableFood(counts(after));
                if (food == null || !remove(after, food, 1)) break;
                add(consumed, food, 1);
            }
            if (consumed.values().stream().mapToInt(Integer::intValue).sum() != birth.foodCost()) continue;
            Data next = copyData();
            Resident child = new Resident();
            int number = next.residents.stream().mapToInt(person -> Integer.parseInt(person.id.substring(9))).max().orElse(0) + 1;
            child.id = "resident-" + number; child.x = mother.x; child.y = mother.y; child.z = mother.z;
            child.resourceMemory = LiveResourceMemory.empty(child.id);
            child.agentExperience = AgentExperience.empty(child.id);
            child.spatialMemory = AgentSpatialMemory.empty(child.id);
            child.witnessMemory = AgentPerception.empty(child.id);
            if (next.personalLearningEnabled)
                child.personalLearning = PersonalLearning.fresh(child.id, enabledPersonalContract(next), child.agentSequence);
            child.lastDecision = "Born into the physical settlement; needs care";
            next.society = LiveSociety.completeBirth(next.society, birth, child.id, next.tick);
            next.residents.add(child);
            consumed.forEach((item, amount) -> add(next.consumed, item, amount));
            event(next, child.id + " born; caregivers " + birth.ovaId() + ", " + birth.spermId() + "; real food used " + consumed);
            commit(next, List.of(inventoryChange(before, after)));
            synchronizeResidents();
        }
    }

    private static String availableFood(Map<String, Integer> stock) {
        return stock.getOrDefault(BREAD, 0) > 0 ? BREAD : stock.getOrDefault(BERRY, 0) > 0 ? BERRY
                : stock.getOrDefault(APPLE, 0) > 0 ? APPLE : null;
    }

    private boolean chooseChildCare(Resident caregiver, LiveResident entity) throws IOException {
        if (caregiver.fatigue >= 75 || caregiver.hunger >= 65 || caregiver.thirst >= 65) return false;
        for (Resident child : data.residents) {
            var life = data.society.person(child.id);
            if (child.health <= 0 || !life.child() || child.hunger < 40 || !life.caregivers().contains(caregiver.id)
                    || data.residents.stream().anyMatch(other -> child.id.equals(other.careTarget))) continue;
            var childEntity = entities.get(child.id);
            if (childEntity == null || !entity.canReach(childEntity.getBlockPos(), 2.4)) continue;
            BlockPos food = foodStore(entity);
            if (food == null) return false;
            assign(caregiver, entity, "TAKE_CHILD_FOOD", food);
            if (!caregiver.task.equals("TAKE_CHILD_FOOD")) continue;
            caregiver.careTarget = child.id;
            caregiver.lastDecision = "Taking a real meal to dependent " + child.id;
            return true;
        }
        return false;
    }

    private LiveSociety.Observation observation(Resident resident, LiveResident entity) {
        return new LiveSociety.Observation(resident.id, entity.getX(), entity.getY(), entity.getZ(),
                resident.health, resident.hunger, resident.thirst, resident.fatigue,
                LiveEnvironment.stress(world, entity.getBlockPos()));
    }

    private boolean locallyVisible(LiveResident observer, LiveResident other) {
        return other != null && other.isAlive() && observer.squaredDistanceTo(other) <= 64
                && world.isChunkLoaded(other.getBlockPos())
                && LiveEcology.loadedSightline(world, observer.getEyePos(), other.getEyePos()) && observer.canSee(other);
    }

    private boolean dependentCareNeeded(Resident helper) {
        return data.residents.stream().anyMatch(child -> child.health > 0 && child.hunger >= 40
                && data.society.person(child.id).child() && data.society.person(child.id).caregivers().contains(helper.id));
    }

    private boolean chooseAdultAid(Resident helper, LiveResident entity) throws IOException {
        if (data.relocation != null || !LiveAdultAid.available(data.society.person(helper.id), observation(helper, entity))
                || dependentCareNeeded(helper) || observedThreats.containsKey(helper.id)) return false;
        boolean meal = availableFood(counts(inventory())) != null;
        if (!meal) return false;
        for (Resident recipient : data.residents) {
            if (recipient.id.equals(helper.id) || recipient.task.equals("FLEE")
                    || data.residents.stream().anyMatch(other -> recipient.id.equals(other.careTarget))) continue;
            LiveResident other = entities.get(recipient.id);
            if (!locallyVisible(entity, other)) continue;
            var decision = LiveAdultAid.evaluate(data.society.person(helper.id), observation(helper, entity),
                    data.society.person(recipient.id), observation(recipient, other), true, false, false, true, data.tick);
            if (!decision.accepted() || !reachable(entity, "FEED_ADULT", other.getBlockPos())) continue;
            assign(helper, entity, "TAKE_AID_FOOD", stockpile());
            if (!helper.task.equals("TAKE_AID_FOOD")) continue;
            helper.careTarget = recipient.id;
            helper.lastDecision = "genesis.reason.adult_aid_offer";
            Data next = copyData();
            next.society = LiveSociety.recordAdultAidRequest(next.society, helper.id, recipient.id, next.tick);
            commit(next, List.of());
            return true;
        }
        return false;
    }

    /** A consenting recipient may wait briefly for a visible offer; thirst and danger still interrupt. */
    private boolean waitingForAdultAid(Resident recipient, LiveResident entity) {
        if (!LiveAdultAid.acceptsMeal(data.society.person(recipient.id), observation(recipient, entity))) return false;
        for (Resident helper : data.residents) {
            if (!recipient.id.equals(helper.careTarget) || !Set.of("TAKE_AID_FOOD", "FEED_ADULT").contains(helper.task)) continue;
            var other = entities.get(helper.id);
            if (!locallyVisible(entity, other) || !LiveAdultAid.available(data.society.person(helper.id), observation(helper, other))) continue;
            for (var entry : data.society.person(helper.id).memory().entries()) {
                var request = entry.event();
                if (entry.provenance() == dev.genesis.core.social.PersonalMemory.Provenance.DIRECT
                        && request.kind() == dev.genesis.core.social.PersonalMemory.Kind.REQUEST
                        && request.actor() == data.society.person(recipient.id).memory().ownerId()
                        && request.target() == data.society.person(helper.id).memory().ownerId()
                        && data.tick - request.tick() >= 0 && data.tick - request.tick() <= 200) return true;
            }
        }
        return false;
    }

    private Resident adultAidRecipient(Resident helper, LiveResident entity) {
        if (data.relocation != null || helper.careTarget == null || observedThreats.containsKey(helper.id)
                || dependentCareNeeded(helper)
                || !LiveAdultAid.available(data.society.person(helper.id), observation(helper, entity))) return null;
        for (Resident recipient : data.residents) if (recipient.id.equals(helper.careTarget)) {
            var other = entities.get(recipient.id);
            return !recipient.task.equals("FLEE") && locallyVisible(entity, other)
                    && observation(recipient, other).environmentStress() < 0.6
                    && LiveAdultAid.acceptsMeal(data.society.person(recipient.id), observation(recipient, other))
                    ? recipient : null;
        }
        return null;
    }

    private void childTick(int index, LiveResident entity) throws IOException {
        Resident child = data.residents.get(index);
        if (!Set.of("IDLE", "DRINK", "REST", "CHILD_FOLLOW").contains(child.task))
            cancel(child, entity, "Children receive care and do not perform adult work");
        if (!child.task.equals("IDLE")) { work(index, entity); return; }
        if (data.tick % 20 != index % 20) return;
        if (child.thirst >= 55) {
            BlockPos water = findWater(entity);
            if (water != null) { assign(child, entity, "DRINK", water); return; }
        }
        // A child following four blocks behind a parent may remain outside the colony's
        // six-block arrival boundary. Complete its own physical walk to the new stockpile.
        if (data.relocation != null && data.relocation.phase.equals("HAUL")
                && !entity.near(data.relocation.target.block(), 6)) {
            assign(child, entity, "CHILD_FOLLOW", data.relocation.target.block());
            return;
        }
        var life = data.society.person(child.id);
        for (String id : life.caregivers()) {
            var caregiver = entities.get(id);
            if (caregiver == null || !caregiver.isAlive()) continue;
            if (entity.squaredDistanceTo(caregiver) > 16) {
                assign(child, entity, "CHILD_FOLLOW", caregiver.getBlockPos()); return;
            }
            if (child.fatigue >= 50) { assign(child, entity, "REST", entity.getBlockPos()); return; }
            break;
        }
        child.lastDecision = child.hunger >= 40 ? "Waiting for a caregiver to deliver food" : "Staying near caregivers";
        entity.freeze();
    }

    private record ThreatObservation(BlockPos position, long tick) { }

    private boolean respondToDanger(Resident resident, LiveResident entity, int index) {
        Incident danger = null;
        long duration = 200 + Math.floorMod(resident.id.hashCode(), 201);
        for (int i = data.incidents.size() - 1; i >= 0; i--) {
            Incident incident = data.incidents.get(i);
            if (data.tick - incident.tick > duration) break;
            if (incident.witnesses.contains(resident.id)) { danger = incident; break; }
        }
        boolean observationStep = data.tick % THREAT_SCAN_INTERVAL == index % THREAT_SCAN_INTERVAL;
        if (observationStep) {
            observedThreats.entrySet().removeIf(entry -> data.tick - entry.getValue().tick >= THREAT_SCAN_INTERVAL);
            ThreatObservation observation = observeLocalThreat(entity, danger);
            if (observation == null) observedThreats.remove(resident.id);
            else observedThreats.put(resident.id, observation);
        }
        ThreatObservation observed = observedThreats.get(resident.id);
        if (observed != null && data.tick - observed.tick >= THREAT_SCAN_INTERVAL) {
            observedThreats.remove(resident.id); observed = null;
        }
        if (observed == null && danger == null) {
            if (resident.task.equals("FLEE")) cancel(resident, entity, "No current local threat; work may resume with cargo retained");
            return false;
        }
        BlockPos threat = observed != null ? observed.position : danger.position.block();
        if (!resident.task.equals("FLEE") && !resident.task.equals("IDLE"))
            cancel(resident, entity, "Local danger interrupted work with cargo retained");
        entity.setActivity("FLEE");
        // A remembered incident is a location, not a live tracker. A visible pursuer overrides it.
        if (observed == null && entity.getBlockPos().getSquaredDistance(threat) >= 64) {
            if (resident.task.equals("FLEE")) clear(resident);
            resident.lastDecision = "Keeping distance from remembered violence; attacker not currently observed";
            entity.freeze(); return true;
        }
        if (!observationStep) return true;
        BlockPos origin = entity.getBlockPos();
        boolean continuingRetreat = resident.task.equals("FLEE") && resident.target != null
                && !entity.getNavigation().isIdle()
                && resident.target.block().getSquaredDistance(threat) > origin.getSquaredDistance(threat) + 4;
        if (continuingRetreat && entity.squaredDistanceTo(Vec3d.ofBottomCenter(resident.target.block())) > 9) {
            resident.lastDecision = observed != null ? "Retreating from a locally observed pursuer"
                    : "Retreating from remembered violence";
            return true;
        }
        // Replan before the endpoint, or when the route no longer increases separation.
        // An obsolete route may now lead toward a newly observed attacker. Do not follow it while replanning.
        if (resident.task.equals("FLEE") && !continuingRetreat) entity.freeze();
        var candidates = new ArrayList<BlockPos>();
        for (int dx : new int[]{-6, 0, 6}) for (int dz : new int[]{-6, 0, 6}) {
            if (dx == 0 && dz == 0) continue;
            for (int dy : new int[]{0, 1, -1}) {
                BlockPos candidate = origin.add(dx, dy, dz);
                if (world.isChunkLoaded(candidate) && LiveEcology.walkable(world, candidate)) { candidates.add(candidate); break; }
            }
        }
        candidates.sort(java.util.Comparator.comparingDouble((BlockPos pos) -> pos.getSquaredDistance(threat)).reversed());
        for (BlockPos candidate : candidates) {
            if (candidate.getSquaredDistance(threat) <= origin.getSquaredDistance(threat)) continue;
            // Start only a complete native path, with one claim from the existing shared path budget.
            // clear() leaves all paid cargo, tools, wear and exact-stack hauling untouched.
            if (entity.moveNear(candidate, 1.0, RETREAT_REACH)) {
                clear(resident);
                resident.task = "FLEE";
                resident.target = Pos.of(candidate);
                resident.lastDecision = observed != null ? "Retreating from a locally observed pursuer"
                        : "Retreating from remembered violence";
                residentStateDirty = true;
                return true;
            }
            if (entity.pathDeferred()) break;
        }
        resident.lastDecision = entity.pathDeferred() ? "Local danger; retreat waiting for path capacity"
                : "Local danger; no safe reachable retreat yet";
        return true;
    }

    private ThreatObservation observeLocalThreat(LiveResident observer, Incident recentIncident) {
        // This spatial query visits loaded sections only and caps returned candidates before line-of-sight work.
        // Dense crowds can conceal an attacker beyond this bounded sample; they never trigger an unbounded scan.
        var nearby = new ArrayList<LivingEntity>();
        world.collectEntitiesByType(TypeFilter.instanceOf(LivingEntity.class),
                observer.getBoundingBox().expand(THREAT_RADIUS), candidate -> candidate != observer
                        && (!(candidate instanceof LiveResident)
                        || recentIncident != null && recentIncident.attacker.equals(candidate.getUuidAsString())),
                nearby, THREAT_CANDIDATE_LIMIT);
        LivingEntity nearest = null;
        double distance = Double.POSITIVE_INFINITY;
        for (LivingEntity candidate : nearby) {
            if (!candidate.isAlive() || candidate.squaredDistanceTo(observer) > THREAT_RADIUS * THREAT_RADIUS) continue;
            boolean pursuingColony = candidate instanceof MobEntity mob && mob.getTarget() instanceof LiveResident target
                    && target.isAlive() && entities.get(target.residentId()) == target;
            boolean witnessedAttacker = recentIncident != null && recentIncident.attacker.equals(candidate.getUuidAsString());
            if (!(pursuingColony || witnessedAttacker) || !observer.canSee(candidate)) continue;
            double candidateDistance = candidate.squaredDistanceTo(observer);
            if (nearest == null || candidateDistance < distance
                    || candidateDistance == distance && candidate.getUuidAsString().compareTo(nearest.getUuidAsString()) < 0) {
                nearest = candidate; distance = candidateDistance;
            }
        }
        return nearest == null ? null : new ThreatObservation(nearest.getBlockPos().toImmutable(), data.tick);
    }

    private void observeViolence(LiveResident victim, net.minecraft.entity.damage.DamageSource source, boolean lethal) {
        if (source.getAttacker() == null || data.society == null) return;
        List<String> witnesses = new ArrayList<>();
        for (Resident resident : data.residents) {
            LiveResident witness = entities.get(resident.id);
            if (witness == null || resident.health <= 0) continue;
            if (resident.id.equals(victim.residentId()) || witness.squaredDistanceTo(victim) <= 144 && witness.canSee(victim)) {
                witnesses.add(resident.id);
                if (!agentControlled() && !resident.id.equals(victim.residentId()) && !resident.task.equals("FLEE"))
                    cancel(resident, witness, "Witnessed violence against " + victim.residentId());
            }
        }
        data.incidents.add(new Incident(victim.residentId(), source.getAttacker().getUuidAsString(),
                Pos.of(victim.getBlockPos()), data.tick, lethal, List.copyOf(witnesses)));
        if (data.incidents.size() > 32) data.incidents.removeFirst();
        data.society = LiveSociety.observeThreat(data.society, victim.residentId(), witnesses, data.tick, lethal, socialMode(data));
        event(data, "Violence against " + victim.residentId() + " observed locally by " + witnesses);
        residentStateDirty = true;
    }

    private Set<BlockPos> quarryExclusions() {
        // Agent-chosen paid structures are real infrastructure even outside old blueprints.
        Set<BlockPos> protectedCells = new HashSet<>(structuralPlan().keySet());
        data.farmPlots.forEach(pos -> protectedCells.add(pos.block()));
        data.retiredBlocks.forEach(pos -> protectedCells.add(pos.block()));
        protectedCells.add(stockpile());
        if (data.exchangeInput != null) protectedCells.add(data.exchangeInput.block());
        if (data.exchangeOutput != null) protectedCells.add(data.exchangeOutput.block());
        protectedCells.addAll(engineeringFootprint());
        data.agentBlocks.forEach(cell -> protectedCells.add(cell.position.block()));
        Set<BlockPos> excluded = new HashSet<>(protectedCells);
        protectedCells.forEach(pos -> excluded.add(pos.down()));
        return excluded;
    }

    /** Re-observe real transmission cells; connected shafts and their ground are not mining stock. */
    private Set<BlockPos> engineeringFootprint() {
        Set<BlockPos> result = new HashSet<>();
        if (data.mechanicalPlan != null) result.addAll(data.mechanicalPlan.proposal().footprint());
        if (data.smelter != null) {
            result.add(data.smelter.block()); result.add(data.smelter.block().down());
        }
        if (data.sawmill != null) {
            // Preserve the small legacy water channel reservation as well as the extended graph.
            for (BlockPos pos : BlockPos.iterate(data.sawmill.block().add(-2, -1, -2), data.sawmill.block().add(2, 1, 2))) {
                result.add(pos.toImmutable());
            }
            result.addAll(LiveMechanicalNetwork.inspect(world, data.sawmill.block()).footprint());
        }
        return result;
    }

    private boolean inQuarry(BlockPos target) {
        return data.quarryCenter != null && target.getSquaredDistance(data.quarryCenter.block()) <= 16
                && target.getY() >= stockpile().getY() && target.getSquaredDistance(stockpile()) <= RADIUS * RADIUS;
    }

    private boolean chooseMining(Resident resident, LiveResident entity, Map<String, Integer> stock, Set<BlockPos> reserved,
                                 boolean bootstrap) throws IOException {
        Set<BlockPos> excluded = quarryExclusions();
        excluded.addAll(reserved);
        if (chooseTool(resident, entity, ToolCatalog.Kind.PICKAXE, stock, reserved, !bootstrap)) return true;
        String pickaxe = toolFor(resident, ToolCatalog.Kind.PICKAXE);
        if (pickaxe == null) return false;
        int tier = ToolCatalog.find(pickaxe).orElseThrow().rank();
        var target = LiveGeology.findMineable(world, data.quarryCenter.block(), 4, tier, excluded, pos -> {
            if (!inQuarry(pos)) return false;
            var mineral = MineralCatalog.findByBlock(Registries.BLOCK.getId(world.getBlockState(pos).getBlock()).toString());
            return mineral.isPresent() && stock.getOrDefault(mineral.get().dropItem(), 0) + incoming(mineral.get().dropItem()) < 32;
        }, resourceRoute(entity, "MINE"));
        if (target.isEmpty()) return false;
        assign(resident, entity, "MINE", target.get());
        return true;
    }

    private static String toolFor(Resident resident, ToolCatalog.Kind kind) {
        return ToolCatalog.bestAvailable(kind, resident.tools).map(ToolCatalog.Tool::itemId).orElse(null);
    }

    /** Upgrade by tier, never by silently repairing an existing tool. The old tool returns to inventory. */
    private boolean chooseTool(Resident resident, LiveResident entity, ToolCatalog.Kind kind,
                               Map<String, Integer> stock, Set<BlockPos> reserved) throws IOException {
        return chooseTool(resident, entity, kind, stock, reserved, true);
    }

    private boolean chooseTool(Resident resident, LiveResident entity, ToolCatalog.Kind kind,
                               Map<String, Integer> stock, Set<BlockPos> reserved, boolean allowCraft) throws IOException {
        String equipped = toolFor(resident, kind);
        int rank = ToolCatalog.find(equipped).map(ToolCatalog.Tool::rank).orElse(-1);
        Map<String, Integer> usable = new LinkedHashMap<>();
        for (ItemStack stack : inventory()) if (LiveItemExchange.acceptableImport(stack)) {
            String id = Registries.ITEM.getId(stack.getItem()).toString();
            if (ToolCatalog.find(id).isPresent()) usable.merge(id, stack.getCount(), Integer::sum);
        }
        var available = ToolCatalog.bestAvailable(kind, usable);
        if (available.isPresent() && available.get().rank() > rank) {
            assign(resident, entity, "TAKE_TOOL", stockpile());
            if (resident.task.equals("TAKE_TOOL")) resident.material = available.get().itemId();
            return true;
        }
        if (!allowCraft || !workbenchReady()) return false;
        // One supplied or already ordered hoe can serve the initial field. Do not
        // duplicate it for an unequipped worker just because its tier differs.
        // Existing-tool pickup above and upgrades by an equipped worker remain valid.
        if (kind == ToolCatalog.Kind.HOE && equipped == null && ToolCatalog.tools().values().stream()
                .filter(tool -> tool.kind() == ToolCatalog.Kind.HOE)
                .anyMatch(tool -> toolCount(tool.itemId(), usable) > 0)) return false;
        for (String tier : List.of("iron", "stone", "wooden")) {
            String id = "minecraft:" + tier + "_" + kind.name().toLowerCase(java.util.Locale.ROOT);
            var tool = ToolCatalog.find(id).orElseThrow();
            if (tool.rank() <= rank || toolCount(id, usable) >= Math.min(2, data.residents.size())) continue;
            Recipe recipe = ProductionCatalog.require(id);
            // Preserve the first three useful minerals for the pickaxe that unlocks further mining.
            String material = tier.equals("iron") ? "minecraft:iron_ingot" : "minecraft:cobblestone";
            if (kind != ToolCatalog.Kind.PICKAXE && !tier.equals("wooden") && data.quarryCenter != null
                    && toolCount("minecraft:" + tier + "_pickaxe", usable) == 0
                    && stock.getOrDefault(material, 0) < recipe.inputs().getOrDefault(material, 0) + 3) continue;
            if ((recipe.canCraft(stock, true) || tool.rank() > 0 && stock.getOrDefault(material, 0) >= recipe.inputs().get(material))
                    && requestRecipe(resident, entity, recipe, stock, reserved)) return true;
        }
        if (equipped != null) return false;
        String basic = "minecraft:wooden_" + kind.name().toLowerCase(java.util.Locale.ROOT);
        return toolCount(basic, usable) < Math.min(2, data.residents.size())
                && requestRecipe(resident, entity, ProductionCatalog.require(basic), stock, reserved);
    }

    private boolean chooseSmelting(Resident resident, LiveResident entity, Map<String, Integer> stock, Set<BlockPos> reserved) {
        BlockPos station = data.smelter.block();
        if (!world.isChunkLoaded(station) || reserved.contains(station)) return false;
        if (world.getBlockState(station).isAir()) {
            if (!constructionSpaceClear(station, entity) || !world.isChunkLoaded(station.down())
                    || !world.getBlockState(station.down()).isSolidBlock(world, station.down())) return false;
            if (stock.getOrDefault("minecraft:furnace", 0) > 0) {
                if (!reachable(entity, "PLACE_FURNACE", station)) return false;
                assign(resident, entity, "TAKE_FURNACE", stockpile());
                if (resident.task.equals("TAKE_FURNACE")) resident.destination = data.smelter;
                return true;
            }
            if (incoming("minecraft:furnace") > 0) return false;
            return requestRecipe(resident, entity, ProductionCatalog.require("minecraft:furnace"), stock, reserved);
        }
        if (!smelterReady() || stock.getOrDefault("minecraft:coal", 0) == 0) return false;
        for (String material : List.of("iron", "copper", "gold", "stone")) {
            for (int size = 8; size >= 1; size--) {
                var batch = SmeltingCatalog.find("genesis:smelt_" + material + "_" + size).orElseThrow();
                if (stock.getOrDefault(batch.outputItem(), 0) + incoming(batch.outputItem()) + size > 32) continue;
                int stoneReserve = data.residents.stream().anyMatch(worker -> worker.health > 0
                        && ToolCatalog.find(toolFor(worker, ToolCatalog.Kind.PICKAXE)).map(tool -> tool.rank() >= 1).orElse(false))
                        || stock.getOrDefault("minecraft:stone_pickaxe", 0) > 0 || stock.getOrDefault("minecraft:iron_pickaxe", 0) > 0 ? 0 : 3;
                if (material.equals("stone") && stock.getOrDefault(batch.sourceItem(), 0) - size < stoneReserve) continue;
                if (batch.recipe().canCraft(stock, false) && requestRecipe(resident, entity, batch.recipe(), stock, reserved)) return true;
            }
        }
        return false;
    }

    private boolean chooseMechanicalConstruction(Resident resident, LiveResident entity, Map<String, Integer> stock,
                                                   Set<BlockPos> reserved) throws IOException {
        MechanicalPlan plan = data.mechanicalPlan;
        if (plan == null || data.relocation != null) return false;
        // A missing paid part needs a fresh item; its old consumption is never refunded.
        boolean missingMachine = plan.machinePaid && world.isChunkLoaded(plan.machine.block()) && world.getBlockState(plan.machine.block()).isAir();
        boolean missingShaft = plan.shaftPaid && world.isChunkLoaded(plan.shaft.block()) && world.getBlockState(plan.shaft.block()).isAir();
        if (missingMachine || missingShaft) {
            Data next = copyData();
            if (missingMachine) next.mechanicalPlan.machinePaid = false;
            if (missingShaft) next.mechanicalPlan.shaftPaid = false;
            event(next, "Water sawmill part is missing; replacement requires fresh materials");
            commit(next, List.of());
            return true;
        }
        if (plan.machinePaid && plan.shaftPaid
                || !LiveMechanicalDevelopment.available(world, stockpile(), plan.proposal(), plan.machinePaid, plan.shaftPaid)) return false;
        Pos target = !plan.shaftPaid ? plan.shaft : plan.machine;
        String material = plan.proposal().material(target.block());
        if (reserved.contains(target.block())) return false;
        if (stock.getOrDefault(material, 0) == 0) {
            if (incoming(material) > 0) return false;
            return material.equals(LOG) ? requestMaterial(resident, entity, LOG, 1, stock, reserved)
                    : requestRecipe(resident, entity, ProductionCatalog.require(material), stock, reserved);
        }
        if (!reachable(entity, "PLACE_MECHANICAL", target.block())) return false;
        assign(resident, entity, "TAKE_MECHANICAL", stockpile());
        if (resident.task.equals("TAKE_MECHANICAL")) { resident.material = material; resident.destination = target; }
        return true;
    }

    private java.util.Optional<LiveEcology.Change> mechanicalPlacement(Resident resident, BlockPos target) {
        MechanicalPlan plan = data.mechanicalPlan;
        if (plan == null || data.relocation != null || target == null
                || !target.equals(plan.machine.block()) && !target.equals(plan.shaft.block())
                || !plan.proposal().material(target).equals(resident.material) || !constructionSpaceClear(target))
            return java.util.Optional.empty();
        return LiveMechanicalDevelopment.placement(world, stockpile(), plan.proposal(), target, plan.machinePaid, plan.shaftPaid);
    }

    private boolean smelterReady() {
        return data.smelter != null && data.relocation == null && LiveSmelter.inspect(world, data.smelter.block()).usable();
    }

    private boolean urgentNeedCanBeMet(Resident resident, LiveResident entity) throws IOException {
        if (resident.task.equals("DRINK")) return false;
        if (resident.thirst > 85 && findWater(entity) != null) return true;
        if (waitingForAdultAid(resident, entity)) return false;
        if (resident.hunger <= 85 || Set.of("EAT", "BERRIES", "DEPOSIT", "WHEAT").contains(resident.task)
                || BREAD.equals(resident.recipe)) return false;
        // Do not repeatedly cancel useful work when no immediate food source exists.
        Map<String, Integer> stock = counts(inventory());
        if (foodStore(entity) != null) return true;
        Set<BlockPos> reserved = reserved(resident);
        return LiveEcology.findBerries(world, stockpile(), RADIUS, reserved, resourceRoute(entity, "BERRIES")).isPresent()
                || data.developing && workbenchReady() && (stock.getOrDefault(WHEAT, 0) >= 3
                || LiveFarming.findMatureWheat(world, stockpile(), 16, reserved, resourceRoute(entity, "WHEAT")).isPresent());
    }

    private boolean chooseFarming(Resident resident, LiveResident entity, Map<String, Integer> stock, Set<BlockPos> reserved) {
        for (Pos plot : data.farmPlots) {
            BlockPos soil = plot.block();
            if (reserved.contains(soil) || reserved.contains(soil.up()) || !world.isChunkLoaded(soil)) continue;
            if (LiveFarming.matureWheat(world.getBlockState(soil.up())) && reachable(entity, "WHEAT", soil.up())) {
                assign(resident, entity, "WHEAT", soil.up());
                return true;
            }
        }
        int emptyPlots = (int) data.farmPlots.stream().filter(plot -> world.isChunkLoaded(plot.block())
                && world.getBlockState(plot.block().up()).isAir()).count();
        var seedPlan = CropPolicy.plan(stock.getOrDefault(SEED, 0), emptyPlots);
        if (seedPlan.plantableSeeds() > 0) {
            boolean hasHoe = toolFor(resident, ToolCatalog.Kind.HOE) != null;
            for (Pos plot : data.farmPlots) {
                if (reserved.contains(plot.block()) || reserved.contains(plot.block().up())) continue;
                if (LiveFarming.planPlantWheat(world, plot.block()).isPresent()) {
                    if (!reachable(entity, "PLANT_WHEAT", plot.block())) continue;
                    assign(resident, entity, "TAKE_SEED", stockpile());
                    if (resident.task.equals("TAKE_SEED")) { resident.destination = plot; resident.material = SEED; }
                    return true;
                }
                if (hasHoe && LiveFarming.planTill(world, plot.block()).isPresent()
                        && reachable(entity, "TILL", plot.block())) {
                    assign(resident, entity, "TILL", plot.block());
                    return true;
                }
            }
        }
        // A small positive stock should not leave the rest of the field without seed supply.
        // Keep at most one grass collector so uncertain vanilla loot cannot occupy every
        // worker needed for the workshop and first hoe. In-flight loot is counted only once
        // it actually exists in cargo; a SEEDS task is not a promise of a successful drop.
        if (emptyPlots > 0 && seedPlan.missingSeeds() > incoming(SEED)) {
            var crop = LiveFarming.findMatureWheat(world, stockpile(), 16, reserved, resourceRoute(entity, "WHEAT"));
            if (crop.isPresent()) { assign(resident, entity, "WHEAT", crop.get()); return true; }
            if (data.residents.stream().noneMatch(worker -> worker.health > 0 && worker.task.equals("SEEDS"))) {
                var grass = LiveFarming.findSeedGrass(world, stockpile(), RADIUS, reserved, resourceRoute(entity, "SEEDS"));
                if (grass.isPresent()) { assign(resident, entity, "SEEDS", grass.get()); return true; }
            }
        }
        return false;
    }

    private boolean chooseDevelopment(Resident resident, LiveResident entity, Map<String, Integer> stock,
                                      Set<BlockPos> reserved, boolean bootstrap) throws IOException {
        boolean bench = workbenchReady();
        boolean needsHoe = stock.getOrDefault(SEED, 0) + incoming(SEED) > 0
                && data.farmPlots.stream().anyMatch(plot -> LiveFarming.planTill(world, plot.block()).isPresent());
        if (needsHoe && chooseTool(resident, entity, ToolCatalog.Kind.HOE, stock, reserved)) return true;
        if (bench && chooseTool(resident, entity, ToolCatalog.Kind.AXE, stock, reserved, !bootstrap)) return true;
        return chooseDevelopmentConstruction(resident, entity, stock, reserved, false, bootstrap);
    }

    /** Reuses the normal paid construction pipeline; completed markers remain historical and unique. */
    private boolean chooseRepair(Resident resident, LiveResident entity, Map<String, Integer> stock,
                                 Set<BlockPos> reserved, boolean bootstrap) {
        Pos site = bootstrap ? null : nextBuildSite(reserved, entity, true, stock.getOrDefault(LOG, 0) > 0);
        if (site != null) {
            if (stock.getOrDefault(LOG, 0) > 0) {
                assign(resident, entity, "TAKE_LOG", stockpile());
                if (resident.task.equals("TAKE_LOG")) resident.destination = site;
                return true;
            }
            if (requestMaterial(resident, entity, LOG, 1, stock, reserved)) return true;
        }
        return data.developing && chooseDevelopmentConstruction(resident, entity, stock, reserved, true, bootstrap);
    }

    private boolean chooseDevelopmentConstruction(Resident resident, LiveResident entity, Map<String, Integer> stock,
                                                  Set<BlockPos> reserved, boolean repairsOnly, boolean bootstrap) {
        for (BuildCell cell : data.developmentPlan) {
            if (bootstrap && !cell.project.equals("WORKSHOP")) continue;
            if (repairsOnly && !data.developmentBuilt.contains(cell.position)
                    || reserved.contains(cell.position.block()) || !emptyBuildingCell(cell.position.block())) continue;
            if (!supportedPlacement(cell.position.block(), cell.block, entity)) continue;
            // The workbench is the last workshop block, so production starts only after its shelter is built.
            if (cell.block.equals(ProductionCatalog.CRAFTING_TABLE) && data.developmentPlan.stream()
                    .anyMatch(other -> other.project.equals("WORKSHOP") && !other.equals(cell)
                            && (!data.developmentBuilt.contains(other.position)
                            || !matchesBuildingBlock(other.position, other.block)))) continue;
            if (stock.getOrDefault(cell.material, 0) > 0) {
                if (!reachable(entity, "BUILD_EXTRA", cell.position.block())) continue;
                assign(resident, entity, "TAKE_BUILD", stockpile());
                if (resident.task.equals("TAKE_BUILD")) { resident.destination = cell.position; resident.material = cell.material; }
                return true;
            }
            if (requestMaterial(resident, entity, cell.material, 1, stock, reserved)) return true;
        }
        return false;
    }

    private boolean requestRecipe(Resident resident, LiveResident entity, Recipe recipe, Map<String, Integer> stock,
                                  Set<BlockPos> reserved) {
        if (recipe.requiresWorkbench() && !workbenchReady()) return false;
        boolean sawing = recipe.id().equals(ProductionCatalog.SAWN_PLANKS);
        boolean smelting = SmeltingCatalog.find(recipe.id()).isPresent();
        if (sawing && !sawmillPowered()) return false;
        if (smelting && (!smelterReady()
                || data.residents.stream().anyMatch(other -> other.health > 0 && SmeltingCatalog.find(other.recipe).isPresent()))) return false;
        if (data.residents.stream().anyMatch(other -> other.health > 0 && recipe.id().equals(other.recipe))) return false;
        if (recipe.canCraft(stock, workbenchReady())) {
            if ((sawing || smelting) && !reachable(entity, "CRAFT", recipeStation(recipe))) return false;
            assign(resident, entity, "TAKE_RECIPE", stockpile());
            if (resident.task.equals("TAKE_RECIPE")) resident.recipe = recipe.id();
            return true;
        }
        for (var input : recipe.inputs().entrySet()) {
            if (stock.getOrDefault(input.getKey(), 0) < input.getValue()
                    && requestMaterial(resident, entity, input.getKey(), input.getValue(), stock, reserved)) return true;
        }
        return false;
    }

    private boolean requestMaterial(Resident resident, LiveResident entity, String item, int amount,
                                    Map<String, Integer> stock, Set<BlockPos> reserved) {
        if (stock.getOrDefault(item, 0) + incoming(item) >= amount) return false;
        if (item.equals(LOG)) {
            Set<BlockPos> excluded = new HashSet<>(reserved);
            excluded.addAll(quarryExclusions());
            data.shelterBlocks.forEach(pos -> excluded.add(pos.block()));
            data.developmentPlan.forEach(cell -> excluded.add(cell.position.block()));
            data.retiredBlocks.forEach(pos -> excluded.add(pos.block()));
            var tree = LiveEcology.findOakLog(world, stockpile(), RADIUS, excluded, resourceRoute(entity, "WOOD"));
            if (tree.isPresent()) { assign(resident, entity, "WOOD", tree.get()); return true; }
            var obstruction = LiveEcology.findOakObstruction(world, stockpile(), RADIUS, excluded, resourceRoute(entity, "LEAVES"));
            if (obstruction.isPresent()) { assign(resident, entity, "LEAVES", obstruction.get()); return true; }
            return false;
        }
        if (item.equals(ProductionCatalog.OAK_PLANKS) && sawmillPowered()
                && requestRecipe(resident, entity, ProductionCatalog.require(ProductionCatalog.SAWN_PLANKS), stock, reserved)) return true;
        return ProductionCatalog.find(item).map(recipe -> requestRecipe(resident, entity, recipe, stock, reserved)).orElse(false);
    }

    private boolean sawmillPowered() {
        return data.sawmill != null && data.relocation == null && LiveSawmill.inspect(world, data.sawmill.block()).powered();
    }

    private boolean recipeAvailable(Recipe recipe) {
        return (!recipe.requiresWorkbench() || workbenchReady())
                && (!recipe.id().equals(ProductionCatalog.SAWN_PLANKS) || sawmillPowered())
                && (SmeltingCatalog.find(recipe.id()).isEmpty() || smelterReady());
    }

    private BlockPos recipeStation(Recipe recipe) {
        return SmeltingCatalog.find(recipe.id()).isPresent() ? data.smelter.block()
                : recipe.id().equals(ProductionCatalog.SAWN_PLANKS) ? data.sawmill.block()
                : recipe.requiresWorkbench() ? workbench() : stockpile();
    }

    private int incoming(String item) {
        int result = 0;
        for (Resident resident : data.residents) {
            if (resident.health <= 0) continue;
            result += resident.cargo.getOrDefault(item, 0);
            if (resident.recipe != null) result += ProductionCatalog.require(resident.recipe).outputs().getOrDefault(item, 0);
            if (item.equals(LOG) && resident.task.equals("WOOD")) result += 4;
            if (resident.task.equals("MINE") && resident.target != null && world.isChunkLoaded(resident.target.block())) {
                result += MineralCatalog.findByBlock(Registries.BLOCK.getId(world.getBlockState(resident.target.block()).getBlock()).toString())
                        .filter(mineral -> item.equals(mineral.dropItem())).map(MineralCatalog.Mineral::dropCount).orElse(0);
            }
        }
        return result;
    }

    private int toolCount(String item, Map<String, Integer> stock) {
        return stock.getOrDefault(item, 0) + incoming(item)
                + (int) data.residents.stream().filter(resident -> resident.health > 0 && resident.tools.containsKey(item)).count();
    }

    private BlockPos workbench() {
        if (temporaryWorkbenchReady()) return data.relocation.workbench.block();
        return data.developmentPlan.stream().filter(cell -> cell.block.equals(ProductionCatalog.CRAFTING_TABLE))
                .map(cell -> cell.position.block()).findFirst().orElse(stockpile().add(-6, 0, -4));
    }
    private boolean workbenchReady() {
        if (temporaryWorkbenchReady()) return true;
        Map<BlockPos, String> workshop = new LinkedHashMap<>();
        data.developmentPlan.stream().filter(cell -> cell.project.equals("WORKSHOP"))
                .forEach(cell -> workshop.put(cell.position.block(), cell.block));
        return LiveStructuralSupport.assess(world, workshop).stable()
                && data.developmentBuilt.contains(Pos.of(workbench())) && world.isChunkLoaded(workbench())
                && world.getBlockState(workbench()).isOf(Blocks.CRAFTING_TABLE)
                && data.developmentPlan.stream().filter(cell -> cell.project.equals("WORKSHOP"))
                .allMatch(cell -> data.developmentBuilt.contains(cell.position)
                        && matchesBuildingBlock(cell.position, cell.block));
    }

    private boolean emptyBuildingCell(BlockPos position) {
        return world.isChunkLoaded(position) && world.getBlockState(position).isAir();
    }

    private boolean matchesBuildingBlock(Pos position, String block) {
        return world.isChunkLoaded(position.block())
                && world.getBlockState(position.block()).isOf(Registries.BLOCK.get(Identifier.of(block)));
    }

    private long intactShelterBlocks() {
        return data.built.stream().filter(pos -> matchesBuildingBlock(pos, LOG)).count();
    }

    private long intactDevelopmentBlocks() {
        return data.developmentPlan.stream().filter(cell -> data.developmentBuilt.contains(cell.position)
                && matchesBuildingBlock(cell.position, cell.block)).count();
    }

    private long unobservedBuiltBlocks() {
        return data.built.stream().filter(pos -> !world.isChunkLoaded(pos.block())).count()
                + data.developmentBuilt.stream().filter(pos -> !world.isChunkLoaded(pos.block())).count();
    }

    private long damagedBlocks() {
        return data.built.size() + data.developmentBuilt.size() - intactShelterBlocks()
                - intactDevelopmentBlocks() - unobservedBuiltBlocks();
    }

    private boolean repairTask(Resident worker) {
        Pos target = switch (worker.task) {
            case "TAKE_LOG", "TAKE_BUILD" -> worker.destination;
            case "BUILD", "BUILD_EXTRA" -> worker.target;
            default -> null;
        };
        if (target == null || !world.isChunkLoaded(target.block())) return false;
        if (data.built.contains(target)) return !matchesBuildingBlock(target, LOG);
        return data.developmentBuilt.contains(target) && data.developmentPlan.stream()
                .anyMatch(cell -> cell.position.equals(target) && !matchesBuildingBlock(target, cell.block));
    }

    private static int edibleCount(Map<String, Integer> items) {
        return items.getOrDefault(BERRY, 0) + items.getOrDefault(APPLE, 0) + items.getOrDefault(BREAD, 0);
    }

    private void updateHeldItem(Resident resident, LiveResident entity) throws IOException {
        if (resident.haul != null) {
            entity.equipStack(EquipmentSlot.MAINHAND, haulInventory(resident.haul).getFirst().copy());
            return;
        }
        String tool = Set.of("TILL", "AGENT_TILL").contains(resident.task) ? toolFor(resident, ToolCatalog.Kind.HOE)
                : resident.task.equals("WOOD") ? toolFor(resident, ToolCatalog.Kind.AXE)
                : Set.of("MINE", "AGENT_MINE").contains(resident.task) ? toolFor(resident, ToolCatalog.Kind.PICKAXE) : null;
        if (tool != null && resident.tools.containsKey(tool)) {
            ItemStack display = new ItemStack(Registries.ITEM.get(Identifier.of(tool)));
            display.setDamage(display.getMaxDamage() - resident.tools.get(tool));
            entity.equipStack(EquipmentSlot.MAINHAND, display);
        } else {
            String carried = resident.cargo.isEmpty() ? null : resident.cargo.keySet().iterator().next();
            entity.equipStack(EquipmentSlot.MAINHAND, carried == null ? ItemStack.EMPTY
                    : new ItemStack(Registries.ITEM.get(Identifier.of(carried))));
        }
    }

    private void assign(Resident resident, LiveResident entity, String task, BlockPos target) {
        resident.task = task;
        resident.target = Pos.of(target);
        resident.work = 0;
        resident.stalled = 0;
        resident.destination = null;
        resident.recipe = null;
        resident.material = null;
        resident.lastDecision = task + " at " + target.toShortString();
        if (!nearWork(entity, task, target) && !moveToWork(entity, task, target)) {
            if (entity.pathDeferred()) return; // Retain the task and retry; exhaustion is not a blocked route.
            defer(entity, target, 200);
            rememberFailedRoute(resident, task, target);
            cancel(resident, entity, "No navigable approach; retry another target");
        }
    }

    /** Recover only after physically reaching the last position of a deceased resident. */
    private boolean chooseEstate(Resident resident, LiveResident entity) {
        if (!resident.cargo.isEmpty() || resident.haul != null || resident.fatigue >= 70) return false;
        for (Resident deceased : data.residents) {
            if (!recoverableEstate(deceased, resident)) continue;
            if (data.residents.stream().anyMatch(other -> other.health > 0 && other != resident
                    && other.task.equals("TAKE_ESTATE") && deceased.id.equals(other.careTarget))) continue;
            BlockPos position = BlockPos.ofFloored(deceased.x, deceased.y, deceased.z);
            if (!world.isChunkLoaded(position) || !reachable(entity, "TAKE_ESTATE", position)) continue;
            assign(resident, entity, "TAKE_ESTATE", position);
            if (resident.task.equals("TAKE_ESTATE")) {
                resident.careTarget = deceased.id;
                resident.lastDecision = "Recovering the retained belongings of " + deceased.id;
                return true;
            }
        }
        return false;
    }

    private static boolean recoverableEstate(Resident deceased, Resident recipient) {
        return deceased.health <= 0 && (!deceased.cargo.isEmpty() || deceased.haul != null
                || deceased.tools.keySet().stream().anyMatch(item -> toolFor(recipient, ToolCatalog.require(item).kind()) == null));
    }

    private void recoverEstate(int index, LiveResident entity) throws IOException {
        Resident resident = data.residents.get(index);
        Resident deceased = data.residents.stream().filter(person -> person.id.equals(resident.careTarget)).findFirst().orElse(null);
        if (deceased == null || !recoverableEstate(deceased, resident)
                || !resident.cargo.isEmpty() || resident.haul != null
                || !entity.near(BlockPos.ofFloored(deceased.x, deceased.y, deceased.z), workReach("TAKE_ESTATE"))) {
            cancel(resident, entity, "Estate already recovered or no longer accessible");
            return;
        }
        Data next = copyData();
        Resident worker = next.residents.get(index);
        Resident estate = next.residents.stream().filter(person -> person.id.equals(worker.careTarget)).findFirst().orElseThrow();
        estate.cargo.forEach((item, count) -> add(worker.cargo, item, count));
        estate.cargo.clear();
        worker.haul = estate.haul;
        estate.haul = null;
        var tools = estate.tools.entrySet().iterator();
        while (tools.hasNext()) {
            var tool = tools.next();
            if (toolFor(worker, ToolCatalog.require(tool.getKey()).kind()) != null) continue;
            worker.tools.put(tool.getKey(), tool.getValue());
            tools.remove();
        }
        clear(worker);
        if (worker.haul != null) {
            worker.task = "HAUL_DEPOSIT";
            worker.target = next.relocation.target;
        } else if (!worker.cargo.isEmpty()) {
            worker.task = "DEPOSIT";
            worker.target = next.stockpile;
        }
        event(next, worker.id + " recovered the retained belongings of " + estate.id + "; exact carried stacks and tool wear preserved");
        // One durable ownership change; no loose item entity or second resource authority.
        commit(next, List.of());
        if (worker.target != null) moveToWork(entity, worker.task, worker.target.block());
    }

    private void work(int index, LiveResident entity) throws IOException {
        Resident resident = data.residents.get(index);
        if (Set.of("TAKE_AID_FOOD", "FEED_ADULT").contains(resident.task)) {
            Resident recipient = adultAidRecipient(resident, entity);
            if (recipient == null) { cancel(resident, entity, "Adult aid cancelled; carried food retained"); return; }
            if (resident.task.equals("FEED_ADULT")) resident.target = Pos.of(entities.get(recipient.id).getBlockPos());
        }
        if (resident.task.equals("FEED_CHILD")) {
            LiveResident child = entities.get(resident.careTarget);
            if (child == null || !child.isAlive()) { cancel(resident, entity, "Care recipient unavailable; food retained"); return; }
            resident.target = Pos.of(child.getBlockPos());
        }
        // Eating carried food belongs to this body, not the acceptance position or a container.
        if (resident.task.equals("AGENT_EAT_CARRIED")) resident.target = Pos.of(entity.getBlockPos());
        BlockPos target = resident.target.block();
        if (!world.isChunkLoaded(target)) { cancel(resident, entity, "Target chunk unloaded"); return; }
        if (resident.task.equals("AGENT_MOVE") && !LiveAgentMovement.walkableCell(world, target)) {
            cancel(resident, entity, "Selected standing cell is no longer safely traversable"); return;
        }
        if (!nearWork(entity, resident.task, target)) {
            if (++resident.stalled > 400) {
                defer(entity, target, 400);
                rememberFailedRoute(resident, resident.task, target);
                cancel(resident, entity, "Navigation timed out; task cancelled");
            } else if (resident.stalled % 20 == 1 && entity.canPlanRoute()
                    && !moveToWork(entity, resident.task, target)) {
                if (entity.pathDeferred()) { resident.stalled--; return; }
                defer(entity, target, 200);
                rememberFailedRoute(resident, resident.task, target);
                cancel(resident, entity, "Route blocked; carried resources retained");
            }
            return;
        }
        entity.freeze();
        resident.stalled = 0;
        if (ProductionCatalog.SAWN_PLANKS.equals(resident.recipe) && !sawmillPowered()) {
            cancel(resident, entity, "Sawmill drive stopped; all ingredients retained"); return;
        }
        if (SmeltingCatalog.find(resident.recipe).isPresent() && !smelterReady()) {
            cancel(resident, entity, "Smelter changed or is occupied; all ingredients retained"); return;
        }
        resident.work++;
        if (resident.task.equals("REST")) {
            resident.fatigue = Math.max(0, resident.fatigue
                    - data.needs.restPerTick(shelteredAt(entity)));
            if (resident.fatigue <= 10) {
                cancel(resident, entity, "Recovered");
                if ("AGENT".equals(resident.decisionSource)) resident.actionResult = "COMPLETED";
            }
            return;
        }
        int duration = switch (resident.task) {
            case "WOOD" -> resident.tools.getOrDefault(toolFor(resident, ToolCatalog.Kind.AXE), 0) >= LiveEcology.planOakTree(world, target)
                    .map(plan -> plan.changes().size()).orElse(Integer.MAX_VALUE) ? 20 : 40;
            case "CRAFT" -> SmeltingCatalog.find(resident.recipe).map(SmeltingCatalog.Batch::durationTicks)
                    .orElse(ProductionCatalog.SAWN_PLANKS.equals(resident.recipe) ? 80 : 24);
            case "AGENT_CRAFT" -> 24;
            case "MINE", "AGENT_MINE" -> miningDuration(resident, target);
            case "AGENT_EQUIP" -> 1;
            case "AGENT_EAT_CARRIED" -> AgentFood.WORK_TICKS;
            case "TILL", "AGENT_TILL" -> 20;
            default -> 12;
        };
        if (resident.work < duration) return;
        switch (resident.task) {
            case "AGENT_TILL", "AGENT_PLANT" -> {
                var plan = agentFarmPlan(resident, entity, resident.task, target, resident.material, null);
                if (plan.isEmpty()) {
                    cancel(resident, entity, "Selected farming pair or own inputs changed; items and durability retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                plan.get().itemCost().forEach((item, amount) -> {
                    add(worker.cargo, item, -amount); add(next.consumed, item, amount);
                });
                plan.get().toolWear().forEach((tool, amount) -> wearTool(next, worker, tool, amount));
                event(next, worker.id + " completed explicit " + worker.task + " at " + target.toShortString());
                clear(worker);
                // Plants/soil are living native blocks, never permanent construction expectations.
                commit(next, List.of(change(plan.get().change())));
            }
            case "AGENT_EQUIP" -> {
                if (!canEquip(resident, resident.material)) {
                    cancel(resident, entity, "Equipment unavailable; cargo and worn tools retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                String item = worker.material;
                add(worker.cargo, item, -1);
                worker.tools.put(item, ToolCatalog.require(item).maxUses());
                event(next, worker.id + " equipped own " + item);
                clear(worker); commit(next, List.of());
            }
            case "AGENT_WITHDRAW" -> {
                if (!target.equals(stockpile()) || resident.agentCount < 1
                        || cargoSize(resident.cargo) + resident.agentCount > MAX_HARVEST_CARGO) {
                    cancel(resident, entity, "Withdrawal unavailable; inventory retained"); return;
                }
                var before = inventory(); var after = copy(before);
                if (!removePlain(after, resident.material, resident.agentCount)) {
                    cancel(resident, entity, "Requested plain items unavailable; inventory retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                add(worker.cargo, worker.material, worker.agentCount);
                event(next, worker.id + " withdrew " + worker.agentCount + " " + worker.material);
                clear(worker); commit(next, List.of(inventoryChange(before, after)));
            }
            case "AGENT_CRAFT" -> {
                Recipe recipe = agentRecipe(resident.recipe);
                if (recipe == null || !agentCraftStationReady(recipe, target)) {
                    cancel(resident, entity, "Selected crafting station unavailable; ingredients retained"); return;
                }
                var result = recipe.craft(resident.cargo, true);
                if (result.isEmpty() || cargoSize(result.get()) > MAX_HARVEST_CARGO) {
                    cancel(resident, entity, "Crafting inputs or carrying capacity unavailable; ingredients retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                worker.cargo.clear(); worker.cargo.putAll(result.get());
                recipe.inputs().forEach((item, count) -> add(next.consumed, item, count));
                recipe.outputs().forEach((item, count) -> add(next.crafted, item, count));
                event(next, worker.id + " explicitly crafted " + recipe.id() + " from carried materials");
                clear(worker); commit(next, List.of());
            }
            case "AGENT_PLACE" -> {
                String block = resident.material;
                if (resident.cargo.getOrDefault(block, 0) < 1 || !agentSpaceClear(target, null)
                        || !LiveAgentConstruction.canPlace(world, agentStructuralPlan(), target, block)
                        || data.agentBlocks.size() >= 256 && data.agentBlocks.stream().noneMatch(cell -> cell.position.block().equals(target))) {
                    cancel(resident, entity, "Selected block placement unavailable; material retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                add(worker.cargo, block, -1); add(next.consumed, block, 1);
                next.agentBlocks.removeIf(cell -> cell.position.block().equals(target));
                next.agentBlocks.add(new AgentBlock(Pos.of(target), block));
                event(next, worker.id + " placed paid " + block + " at " + target.toShortString());
                clear(worker);
                commit(next, List.of(change(new LiveEcology.Change(target, world.getBlockState(target),
                        Registries.BLOCK.get(Identifier.of(block)).getDefaultState()))));
            }
            case "AGENT_MOVE" -> {
                clear(resident); resident.lastDecision = "Reached the location selected by the agent";
            }
            case "TAKE_AID_FOOD" -> {
                Resident recipient = adultAidRecipient(resident, entity);
                if (recipient == null || !target.equals(stockpile())) {
                    cancel(resident, entity, "Adult aid recipient or store unavailable; no items removed"); return;
                }
                var before = inventory(); var after = copy(before);
                String food = availableFood(counts(before));
                if (food == null || !remove(after, food, 1)) { cancel(resident, entity, "No communal meal available"); return; }
                Data next = copyData(); Resident worker = next.residents.get(index);
                add(worker.cargo, food, 1);
                worker.task = "FEED_ADULT"; worker.target = Pos.of(entities.get(recipient.id).getBlockPos());
                worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
            }
            case "FEED_ADULT" -> {
                Resident recipient = adultAidRecipient(resident, entity);
                String food = availableFood(resident.cargo);
                if (recipient == null || food == null || !entity.near(entities.get(recipient.id).getBlockPos(), 2.4)) {
                    cancel(resident, entity, "Adult declined or unavailable; food retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                Resident receiver = next.residents.stream().filter(person -> person.id.equals(recipient.id)).findFirst().orElseThrow();
                add(worker.cargo, food, -1); add(next.consumed, food, 1);
                receiver.hunger = Math.max(0, receiver.hunger - (food.equals(BREAD) ? 50 : 35));
                boolean satisfiedOwnMeal = receiver.hunger < 55 && receiver.task.equals("EAT");
                if (satisfiedOwnMeal) clear(receiver);
                next.society = LiveSociety.recordAdultAid(next.society, worker.id, receiver.id, next.tick, 1);
                event(next, worker.id + " delivered 1 " + food + " to consenting adult " + receiver.id);
                clear(worker); commit(next, List.of());
                if (satisfiedOwnMeal) entities.get(receiver.id).freeze();
            }
            case "TAKE_MECHANICAL" -> {
                if (resident.destination == null || mechanicalPlacement(resident, resident.destination.block()).isEmpty()) {
                    cancel(resident, entity, "Mechanical site changed; no items removed"); return;
                }
                if (!reachable(entity, "PLACE_MECHANICAL", resident.destination.block())) {
                    if (!entity.pathDeferred()) cancel(resident, entity, "Mechanical site unreachable");
                    return;
                }
                var before = inventory(); var after = copy(before);
                if (!remove(after, resident.material, 1)) { cancel(resident, entity, "Mechanical material already taken"); return; }
                Data next = copyData(); Resident worker = next.residents.get(index);
                add(worker.cargo, worker.material, 1);
                worker.task = "PLACE_MECHANICAL"; worker.target = worker.destination; worker.destination = null;
                worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, worker.task, worker.target.block());
            }
            case "PLACE_MECHANICAL" -> {
                var placement = mechanicalPlacement(resident, target);
                if (placement.isEmpty() || !resident.cargo.equals(Map.of(resident.material, 1))) {
                    cancel(resident, entity, "Mechanical site obstructed; carried part retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                add(worker.cargo, worker.material, -1); add(next.consumed, worker.material, 1);
                if (target.equals(next.mechanicalPlan.machine.block())) next.mechanicalPlan.machinePaid = true;
                else next.mechanicalPlan.shaftPaid = true;
                event(next, worker.id + " placed paid sawmill part " + worker.material + " at " + target.toShortString());
                clear(worker); commit(next, List.of(change(placement.get())));
            }
            case "FLEE", "CHILD_FOLLOW" -> cancel(resident, entity,
                    resident.task.equals("FLEE") ? "Reached a retreat point" : "Reached caregiver");
            case "TAKE_CHILD_FOOD" -> {
                var child = entities.get(resident.careTarget);
                if (child == null || !child.isAlive() || !data.society.person(resident.careTarget).child()) {
                    cancel(resident, entity, "Care recipient unavailable"); return;
                }
                if (!target.equals(stockpile()) && (data.relocation == null || !data.relocation.phase.equals("HAUL")
                        || !target.equals(data.relocation.target.block()))) {
                    cancel(resident, entity, "Care food store changed; no items removed"); return;
                }
                var before = copy(journalBarrel(target)); var after = copy(before);
                String food = availableFood(counts(before));
                if (food == null || !remove(after, food, 1)) { cancel(resident, entity, "No food for care"); return; }
                Data next = copyData(); Resident worker = next.residents.get(index);
                add(worker.cargo, food, 1);
                worker.task = "FEED_CHILD"; worker.target = Pos.of(child.getBlockPos()); worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(target, before, after)));
            }
            case "FEED_CHILD" -> {
                String food = availableFood(resident.cargo);
                String recipient = resident.careTarget;
                if (food == null || recipient == null || !data.society.person(recipient).child()
                        || !data.society.person(recipient).caregivers().contains(resident.id)) {
                    cancel(resident, entity, "Care conditions changed; food retained"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                Resident child = next.residents.stream().filter(person -> person.id.equals(recipient)).findFirst().orElseThrow();
                if (child.health <= 0) { cancel(resident, entity, "Care recipient died; food retained"); return; }
                add(worker.cargo, food, -1); add(next.consumed, food, 1);
                child.hunger = Math.max(0, child.hunger - (food.equals(BREAD) ? 50 : 35));
                next.society = LiveSociety.recordCare(next.society, worker.id, child.id, next.tick, 1);
                event(next, worker.id + " delivered 1 " + food + " to " + child.id);
                clear(worker); commit(next, List.of());
            }
            case "TAKE_ESTATE" -> recoverEstate(index, entity);
            case "TAKE_MOVE_BUILD" -> {
                if (data.relocation == null || resident.destination == null || resident.material == null) {
                    cancel(resident, entity, "Relocation construction is no longer assigned"); return;
                }
                var before = inventory();
                var after = copy(before);
                if (!remove(after, resident.material, 1)) { cancel(resident, entity, "Relocation material already taken"); return; }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, worker.material, 1);
                worker.task = "PLACE_MOVE_BUILD"; worker.target = worker.destination; worker.destination = null;
                worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, worker.task, worker.target.block());
            }
            case "PLACE_MOVE_BUILD" -> {
                boolean barrel = ProductionCatalog.BARREL.equals(resident.material);
                Pos expected = data.relocation == null ? null : barrel ? data.relocation.target : data.relocation.workbench;
                if (expected == null || !expected.block().equals(target) || !world.getBlockState(target).isAir()
                        || !constructionSpaceClear(target)
                        || !world.getBlockState(target.down()).isSolidBlock(world, target.down())
                        || resident.cargo.getOrDefault(resident.material, 0) == 0) {
                    cancel(resident, entity, "Relocation site obstructed; carried material retained"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, worker.material, -1); add(next.consumed, worker.material, 1);
                event(next, resident.id + " placed relocation " + worker.material + " at " + target.toShortString());
                if (barrel) next.relocation.phase = "HAUL";
                clear(worker);
                commit(next, List.of(change(new LiveEcology.Change(target, world.getBlockState(target),
                        (barrel ? Blocks.BARREL : Blocks.CRAFTING_TABLE).getDefaultState()))));
                // Inventory keys become available only after the empty barrel has been durably placed.
                checkpoint();
            }
            case "HAUL_TAKE" -> {
                if (data.relocation == null || !data.relocation.phase.equals("HAUL") || resident.haul != null) {
                    cancel(resident, entity, "No pending stockpile transfer"); return;
                }
                var before = inventory();
                var after = copy(before);
                int slot = -1;
                for (int i = 0; i < after.size(); i++) if (!after.get(i).isEmpty()) { slot = i; break; }
                if (slot < 0) { cancel(resident, entity, "Old barrel emptied"); return; }
                var carried = DefaultedList.ofSize(1, ItemStack.EMPTY);
                carried.set(0, after.get(slot).copy());
                after.set(slot, ItemStack.EMPTY);
                Data next = copyData();
                Resident worker = next.residents.get(index);
                worker.haul = inventoryString(carried);
                // Reject an unsupported stack before removing it or publishing an unreadable after-state.
                haulInventory(worker.haul);
                worker.task = "HAUL_DEPOSIT"; worker.target = next.relocation.target;
                worker.work = 0; worker.stalled = 0;
                event(next, resident.id + " picked up relocation stack " + counts(carried));
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, worker.task, worker.target.block());
            }
            case "HAUL_DEPOSIT" -> {
                if (data.relocation == null || resident.haul == null || !target.equals(data.relocation.target.block())) {
                    cancel(resident, entity, "No carried relocation stack"); return;
                }
                var before = copy(journalBarrel(target));
                var after = copy(before);
                if (!insertExact(after, haulInventory(resident.haul).getFirst())) {
                    cancel(resident, entity, "New barrel is full; exact cargo retained"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                worker.haul = null; clear(worker);
                event(next, resident.id + " delivered relocation stack");
                commit(next, List.of(inventoryChange(target, before, after)));
            }
            case "ARRIVE" -> cancel(resident, entity, "Reached the new settlement on foot");
            case "WOOD", "BERRIES", "LEAVES", "WHEAT", "SEEDS", "MINE", "AGENT_MINE" -> {
                if (resident.task.equals("AGENT_MINE") && !agentMiningAvailable(resident, entity, target)) {
                    cancel(resident, entity, "Selected mineral or equipped pickaxe unavailable; resources retained"); return;
                }
                if (resident.task.equals("MINE") && (!inQuarry(target) || toolFor(resident, ToolCatalog.Kind.PICKAXE) == null)) {
                    cancel(resident, entity, "Mining requires a designated surface site and a pickaxe"); return;
                }
                var plan = switch (resident.task) {
                    case "WOOD" -> LiveEcology.planOakTree(world, target);
                    case "BERRIES" -> LiveEcology.planBerries(world, target);
                    case "WHEAT" -> LiveFarming.planHarvestWheat(world, target, entity);
                    case "SEEDS" -> {
                        Set<BlockPos> otherTargets = new HashSet<>();
                        for (Resident other : data.residents) if (other.health > 0 && !other.id.equals(resident.id)) {
                            if (other.target != null) otherTargets.add(other.target.block());
                            if (other.destination != null) otherTargets.add(other.destination.block());
                        }
                        yield LiveFarming.planSeedGrass(world, target, entity, otherTargets);
                    }
                    case "MINE" -> LiveGeology.planMine(world, target, quarryExclusions(), toolFor(resident, ToolCatalog.Kind.PICKAXE));
                    case "AGENT_MINE" -> LiveGeology.planAgentMine(world, target, quarryExclusions(), toolFor(resident, ToolCatalog.Kind.PICKAXE));
                    default -> LiveEcology.planOakLeaves(world, target, entity);
                };
                if (plan.isEmpty()) {
                    observeResource(resident, entity, resident.task, target, false);
                    cancel(resident, entity, "Resource changed or is no longer ripe"); return;
                }
                if (resident.task.equals("WOOD") && plan.get().changes().stream()
                        .anyMatch(edit -> quarryExclusions().contains(edit.position()))) {
                    defer(entity, target, 400);
                    cancel(resident, entity, "Tree overlaps protected infrastructure; harvest cancelled"); return;
                }
                long carried = resident.cargo.values().stream().mapToLong(Integer::longValue).sum();
                long incoming = plan.get().yields().stream().mapToLong(ItemStack::getCount).sum();
                if (carried + incoming > MAX_HARVEST_CARGO) {
                    cancel(resident, entity, "Harvest would exceed the 64 item carry limit; resource unchanged"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                // Experience and the sampled yield are published in the same durable after-state.
                // The known renewable bush remains a source even while its berries regrow.
                worker.resourceMemory = LiveResourceMemory.harvested(worker.resourceMemory, resourceKind(resident.task),
                        memoryCell(target), memoryCell(entity.getBlockPos()), next.tick, resident.task.equals("BERRIES"));
                for (ItemStack yield : plan.get().yields()) {
                    String item = Registries.ITEM.getId(yield.getItem()).toString();
                    add(worker.cargo, item, yield.getCount());
                    add(next.produced, item, yield.getCount());
                }
                if (resident.task.equals("WOOD") && !next.replantSites.contains(Pos.of(target))) {
                    next.replantSites.add(Pos.of(target));
                }
                if (resident.task.equals("WOOD")) wearTool(next, worker, toolFor(worker, ToolCatalog.Kind.AXE), plan.get().changes().size());
                if (Set.of("MINE", "AGENT_MINE").contains(resident.task)) wearTool(next, worker, toolFor(worker, ToolCatalog.Kind.PICKAXE), 1);
                event(next, resident.id + " harvested " + resident.task + ": " + worker.cargo);
                clear(worker);
                commit(next, plan.get().changes().stream().map(this::change).toList());
            }
            case "DEPOSIT" -> {
                DefaultedList<ItemStack> before = inventory();
                DefaultedList<ItemStack> after = copy(before);
                for (var entry : resident.cargo.entrySet()) {
                    if (!insert(after, entry.getKey(), entry.getValue())) {
                        cancel(resident, entity, "Barrel is full; cargo retained"); return;
                    }
                }
                Data next = copyData();
                next.residents.get(index).cargo.clear();
                clear(next.residents.get(index));
                event(next, resident.id + " deposited " + resident.cargo);
                commit(next, List.of(inventoryChange(before, after)));
            }
            case "TAKE_BERRY" -> {
                var before = inventory();
                var stock = counts(before);
                if (resident.destination == null || !availableBerrySite(resident, resident.destination.block())
                        || !LiveBerryCultivation.maySpendBerry(stock.getOrDefault(BERRY, 0), edibleCount(stock), livingPeople(), false)) {
                    cancel(resident, entity, "Berry garden waits for spare food and an available site"); return;
                }
                var after = copy(before);
                if (!remove(after, BERRY, 1)) { cancel(resident, entity, "Seed berry already taken"); return; }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, BERRY, 1);
                worker.task = LiveBerryCultivation.PLANT_TASK; worker.target = worker.destination;
                worker.destination = null; worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, worker.task, worker.target.block());
            }
            case "PLANT_BERRY" -> {
                var plan = LiveEcology.planPlantBerries(world, target);
                // Count this carried berry in the decision, then keep the remaining food reserve intact.
                if (resident.cargo.getOrDefault(BERRY, 0) < 1 || plan.isEmpty() || !availableBerrySite(resident, target)
                        || !LiveBerryCultivation.maySpendBerry(1, edibleCount(counts(inventory())) + 1, livingPeople(), false)) {
                    cancel(resident, entity, "Berry planting blocked or food reserve needed; berry retained"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, BERRY, -1); add(next.consumed, BERRY, 1);
                clear(worker);
                event(next, resident.id + " planted a young berry bush with one berry at " + target.toShortString());
                commit(next, List.of(change(plan.get())));
            }
            case "TAKE_LOG", "TAKE_SAPLING" -> {
                String item = resident.task.equals("TAKE_LOG") ? LOG : SAPLING;
                DefaultedList<ItemStack> before = inventory();
                DefaultedList<ItemStack> after = copy(before);
                if (!remove(after, item, 1) || resident.destination == null) {
                    cancel(resident, entity, "Required material no longer available"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, item, 1);
                worker.task = item.equals(LOG) ? "BUILD" : "PLANT";
                worker.target = worker.destination;
                worker.destination = null;
                worker.work = 0;
                worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, data.residents.get(index).task, data.residents.get(index).target.block());
            }
            case "TAKE_SEED", "TAKE_BUILD" -> {
                if (resident.destination == null || resident.material == null) {
                    cancel(resident, entity, "No assigned material destination"); return;
                }
                DefaultedList<ItemStack> before = inventory();
                DefaultedList<ItemStack> after = copy(before);
                if (!remove(after, resident.material, 1)) { cancel(resident, entity, "Material already taken"); return; }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, worker.material, 1);
                worker.task = resident.task.equals("TAKE_SEED") ? "PLANT_WHEAT" : "BUILD_EXTRA";
                worker.target = worker.destination; worker.destination = null; worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, worker.task, worker.target.block());
            }
            case "TAKE_FURNACE" -> {
                if (data.smelter == null || !data.smelter.equals(resident.destination)
                        || !world.isChunkLoaded(data.smelter.block()) || !world.getBlockState(data.smelter.block()).isAir()) {
                    cancel(resident, entity, "Furnace site unavailable"); return;
                }
                if (!reachable(entity, "PLACE_FURNACE", data.smelter.block())) {
                    if (!entity.pathDeferred()) cancel(resident, entity, "Furnace site unreachable");
                    return;
                }
                var before = inventory();
                var after = copy(before);
                if (!remove(after, "minecraft:furnace", 1)) { cancel(resident, entity, "Furnace already taken"); return; }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, "minecraft:furnace", 1);
                worker.task = "PLACE_FURNACE"; worker.target = worker.destination; worker.destination = null;
                worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, worker.task, worker.target.block());
            }
            case "PLACE_FURNACE" -> {
                if (data.smelter == null || !data.smelter.block().equals(target) || !world.getBlockState(target).isAir()
                        || !constructionSpaceClear(target)
                        || !world.isChunkLoaded(target.down()) || !world.getBlockState(target.down()).isSolidBlock(world, target.down())
                        || resident.cargo.getOrDefault("minecraft:furnace", 0) == 0) {
                    cancel(resident, entity, "Furnace site obstructed; carried furnace retained"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, "minecraft:furnace", -1); add(next.consumed, "minecraft:furnace", 1);
                clear(worker);
                event(next, resident.id + " placed paid furnace at " + target.toShortString());
                commit(next, List.of(change(new LiveEcology.Change(target, world.getBlockState(target), Blocks.FURNACE.getDefaultState()))));
            }
            case "TAKE_TOOL" -> {
                var chosen = ToolCatalog.require(resident.material);
                String previous = toolFor(resident, chosen.kind());
                if (previous != null && ToolCatalog.require(previous).rank() >= chosen.rank()) {
                    cancel(resident, entity, "Equal or better tool already equipped"); return;
                }
                var before = inventory();
                var after = copy(before);
                ItemStack taken = after.stream().filter(stack -> !stack.isEmpty()
                        && Registries.ITEM.getId(stack.getItem()).toString().equals(chosen.itemId())
                        && LiveItemExchange.acceptableImport(stack)).findFirst().orElse(ItemStack.EMPTY);
                if (taken.isEmpty()) { cancel(resident, entity, "Usable tool already taken"); return; }
                int remaining = taken.getMaxDamage() - taken.getDamage();
                taken.decrement(1);
                if (previous != null) {
                    ItemStack returned = new ItemStack(Registries.ITEM.get(Identifier.of(previous)));
                    returned.setDamage(returned.getMaxDamage() - resident.tools.get(previous));
                    if (!insertExact(after, returned)) { cancel(resident, entity, "No room to return worn tool"); return; }
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                if (previous != null) worker.tools.remove(previous);
                worker.tools.put(chosen.itemId(), remaining);
                clear(worker);
                event(next, resident.id + " equipped " + chosen.itemId() + " with " + remaining + " uses; returned " + previous);
                commit(next, List.of(inventoryChange(before, after)));
            }
            case "TAKE_HOE", "TAKE_AXE", "TAKE_PICKAXE" -> {
                String tool = resident.task.equals("TAKE_HOE") ? HOE : resident.task.equals("TAKE_PICKAXE") ? PICKAXE : AXE;
                if (toolFor(resident, ToolCatalog.require(tool).kind()) != null) { cancel(resident, entity, "Tool already equipped"); return; }
                DefaultedList<ItemStack> before = inventory();
                DefaultedList<ItemStack> after = copy(before);
                ItemStack taken = after.stream().filter(stack -> !stack.isEmpty()
                        && Registries.ITEM.getId(stack.getItem()).toString().equals(tool)
                        && LiveItemExchange.acceptableImport(stack)
                        && stack.getDamage() < stack.getMaxDamage()).findFirst().orElse(ItemStack.EMPTY);
                if (taken.isEmpty()) { cancel(resident, entity, "No usable tool remains in stockpile"); return; }
                int remaining = taken.getMaxDamage() - taken.getDamage();
                taken.decrement(1);
                Data next = copyData();
                Resident worker = next.residents.get(index);
                worker.tools.put(tool, remaining);
                clear(worker);
                event(next, resident.id + " equipped " + tool + " with " + remaining + " uses");
                commit(next, List.of(inventoryChange(before, after)));
            }
            case "TAKE_RECIPE" -> {
                Recipe recipe = ProductionCatalog.require(resident.recipe);
                DefaultedList<ItemStack> before = inventory();
                DefaultedList<ItemStack> after = copy(before);
                if (!recipeAvailable(recipe) || !recipe.canCraft(counts(before), workbenchReady())) {
                    cancel(resident, entity, "Recipe materials or workbench unavailable"); return;
                }
                if ((recipe.id().equals(ProductionCatalog.SAWN_PLANKS) || SmeltingCatalog.find(recipe.id()).isPresent())
                        && !reachable(entity, "CRAFT", recipeStation(recipe))) {
                    if (!entity.pathDeferred()) cancel(resident, entity, "Recipe station unreachable");
                    return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                for (var input : recipe.inputs().entrySet()) {
                    if (!remove(after, input.getKey(), input.getValue())) throw new IllegalStateException("Recipe input changed");
                    add(worker.cargo, input.getKey(), input.getValue());
                }
                worker.task = "CRAFT"; worker.target = Pos.of(recipeStation(recipe));
                worker.work = 0; worker.stalled = 0;
                commit(next, List.of(inventoryChange(before, after)));
                moveToWork(entity, worker.task, worker.target.block());
            }
            case "CRAFT" -> {
                Recipe recipe = ProductionCatalog.require(resident.recipe);
                if (!recipeAvailable(recipe) || !target.equals(recipeStation(recipe)) || !recipe.canCraft(resident.cargo, workbenchReady())) {
                    cancel(resident, entity, "Crafting interrupted; ingredients retained"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                // The shared core owns recipe quantities; the adapter owns the actual stacks and WAL.
                var result = recipe.craft(worker.cargo, workbenchReady()).orElseThrow();
                worker.cargo.clear(); worker.cargo.putAll(result);
                recipe.inputs().forEach((item, count) -> add(next.consumed, item, count));
                recipe.outputs().forEach((item, count) -> add(next.crafted, item, count));
                event(next, resident.id + " crafted " + recipe.id() + " from " + recipe.inputs());
                clear(worker);
                commit(next, List.of());
            }
            case "TILL" -> {
                var plan = LiveFarming.planTill(world, target);
                if (toolFor(resident, ToolCatalog.Kind.HOE) == null || plan.isEmpty()) {
                    cancel(resident, entity, "Tilling needs a hoe, empty soil and nearby water"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                wearTool(next, worker, toolFor(worker, ToolCatalog.Kind.HOE), 1);
                event(next, resident.id + " tilled soil " + target.toShortString());
                clear(worker);
                commit(next, List.of(change(plan.get())));
            }
            case "PLANT_WHEAT" -> {
                var plan = LiveFarming.planPlantWheat(world, target);
                if (!data.farmPlots.contains(Pos.of(target)) || plan.isEmpty() || resident.cargo.getOrDefault(SEED, 0) < 1) {
                    cancel(resident, entity, "Planting blocked; seed retained"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, SEED, -1); add(next.consumed, SEED, 1);
                event(next, resident.id + " planted wheat with one seed at " + target.toShortString());
                clear(worker);
                commit(next, List.of(change(plan.get())));
            }
            case "BUILD_EXTRA" -> {
                BuildCell cell = data.developmentPlan.stream().filter(part -> part.position.equals(Pos.of(target))).findFirst().orElse(null);
                if (cell == null || !cell.material.equals(resident.material)
                        || !world.getBlockState(target).isAir() || !supportedPlacement(target, cell.block)
                        || resident.cargo.getOrDefault(cell.material, 0) < 1) {
                    cancel(resident, entity, "Construction blocked; material retained"); return;
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, cell.material, -1); add(next.consumed, cell.material, 1);
                boolean repair = next.developmentBuilt.contains(cell.position);
                if (!repair) next.developmentBuilt.add(cell.position);
                event(next, resident.id + (repair ? " repaired " : " built ") + cell.project + " block " + cell.block);
                clear(worker);
                BlockState placed = Registries.BLOCK.get(Identifier.of(cell.block)).getDefaultState();
                commit(next, List.of(change(new LiveEcology.Change(target, world.getBlockState(target), placed))));
            }
            case "BUILD", "PLANT" -> {
                String item = resident.task.equals("BUILD") ? LOG : SAPLING;
                if (resident.cargo.getOrDefault(item, 0) == 0) { cancel(resident, entity, "No carried material"); return; }
                BlockState before = world.getBlockState(target);
                BlockState after;
                if (resident.task.equals("BUILD")) {
                    if (!before.isAir() || !data.shelterBlocks.contains(Pos.of(target)) || !supportedPlacement(target, LOG)) {
                        cancel(resident, entity, "Building site obstructed; material retained"); return;
                    }
                    after = Blocks.OAK_LOG.getDefaultState();
                } else {
                    if (!usableReplantSite(data, Pos.of(target))) {
                        cancel(resident, entity, "Planting site outside current area or reserved; sapling retained"); return;
                    }
                    var plan = LiveEcology.planPlantOak(world, target);
                    if (plan.isEmpty()) { cancel(resident, entity, "Planting site obstructed; sapling retained"); return; }
                    after = plan.get().after();
                }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                add(worker.cargo, item, -1);
                add(next.consumed, item, 1);
                boolean repair = resident.task.equals("BUILD") && next.built.contains(Pos.of(target));
                if (resident.task.equals("BUILD")) {
                    if (!repair) next.built.add(Pos.of(target));
                } else next.replantSites.remove(Pos.of(target));
                event(next, resident.id + " " + (repair ? "REPAIR " : "") + resident.task + " used 1 " + item);
                clear(worker);
                commit(next, List.of(change(new LiveEcology.Change(target, before, after))));
            }
            case "AGENT_EAT_CARRIED" -> {
                String item = resident.material;
                if (!AgentFood.supported(item) || resident.cargo.getOrDefault(item, 0) < 1) {
                    cancel(resident, entity, "Selected carried food is no longer available"); return;
                }
                Data next = copyData(); Resident worker = next.residents.get(index);
                add(worker.cargo, item, -1); add(next.consumed, item, 1);
                worker.hunger = Math.max(0, worker.hunger - AgentFood.hungerReduction(item));
                event(next, resident.id + " ate 1 carried " + item);
                clear(worker);
                // Cargo, need effect, ledger and terminal own experience share one durable after-state.
                commit(next, List.of());
            }
            case "EAT" -> {
                if (!target.equals(stockpile()) && (data.relocation == null || !data.relocation.phase.equals("HAUL")
                        || !target.equals(data.relocation.target.block()))) { cancel(resident, entity, "Food store changed"); return; }
                DefaultedList<ItemStack> before = copy(journalBarrel(target));
                DefaultedList<ItemStack> after = copy(before);
                String item = counts(before).getOrDefault(BREAD, 0) > 0 ? BREAD
                        : counts(before).getOrDefault(BERRY, 0) > 0 ? BERRY : APPLE;
                if (!remove(after, item, 1)) { cancel(resident, entity, "No edible food remains in this stockpile"); return; }
                Data next = copyData();
                Resident worker = next.residents.get(index);
                worker.hunger = Math.max(0, worker.hunger - (item.equals(BREAD) ? 50 : 35));
                add(next.consumed, item, 1);
                event(next, resident.id + " ate 1 " + item);
                clear(worker);
                commit(next, List.of(inventoryChange(target, before, after)));
            }
            case "DRINK" -> {
                if (!LiveEcology.hasWater(world, target)) {
                    cancel(resident, entity, "Water source changed; did not drink");
                    return;
                }
                resident.thirst = Math.max(0, resident.thirst - 55);
                resident.resourceMemory = LiveResourceMemory.harvested(resident.resourceMemory, LiveResourceMemory.Kind.WATER,
                        memoryCell(target), memoryCell(entity.getBlockPos()), data.tick, true);
                cancel(resident, entity, "Drank from accessible world water");
                if ("AGENT".equals(resident.decisionSource)) resident.actionResult = "COMPLETED";
            }
            default -> cancel(resident, entity, "Unknown task cancelled");
        }
    }

    private void checkpoint() throws IOException {
        store.checkpoint(access);
        WorldMutationProtection.release(world, blockOwner);
    }

    private BlockPos mutationPosition(String key) {
        if (key.equals("inventory")) return stockpile();
        if (key.startsWith("inventory/")) return inventoryPosition(key);
        if (key.startsWith("exchange/")) return exchangePosition(key);
        return parseBlockKey(key);
    }

    private void commit(Data next, List<Change> changes) throws IOException {
        overlayTerminalResidents(next);
        reconcileAgentExperience(next);
        validate(next);
        for (Change change : changes)
            WorldMutationProtection.bind(world, mutationPosition(change.key()), blockOwner);
        insideWorldCommit = true;
        try {
            store.transact(encode(next), changes, access);
            data = next;
            if (overlayTerminalResidents(data)) residentStateDirty = true;
        } finally { insideWorldCommit = false; }
        drainDeferredAgentStops();
        persistResidentChanges();
        checkInventoryBalance(data);
    }

    private static void wearTool(Data next, Resident worker, String tool, int actions) {
        Integer remaining = worker.tools.get(tool);
        if (remaining == null) return;
        var result = ToolWear.use(tool, remaining, Math.min(remaining, actions));
        if (result.broken()) {
            worker.tools.remove(tool);
            add(next.consumed, tool, 1);
            event(next, worker.id + " broke " + tool + " after its remaining uses were spent");
        } else worker.tools.put(tool, result.remainingUses());
    }

    private int miningDuration(Resident worker, BlockPos target) {
        int base = MineralCatalog.findByBlock(Registries.BLOCK.getId(world.getBlockState(target).getBlock()).toString())
                .map(MineralCatalog.Mineral::workTicks).orElse(60);
        int tier = ToolCatalog.find(toolFor(worker, ToolCatalog.Kind.PICKAXE)).map(ToolCatalog.Tool::rank).orElse(0);
        return tier == 2 ? (base + 1) / 2 : tier == 1 ? (base * 2 + 2) / 3 : base;
    }

    private static double workReach(String task) {
        // Distance is measured from feet. Roof blocks sit 2.5 blocks above ground.
        return switch (task) {
            case "AGENT_MOVE" -> LiveAgentMovement.ARRIVAL_REACH;
            case "BUILD", "BUILD_EXTRA" -> 3.3;
            case "PLACE_MOVE_BUILD" -> 3.3;
            case "LEAVES" -> 3.8;
            default -> 2.4;
        };
    }

    /** Local cover only; an unrelated finished canopy cannot improve rest across the settlement. */
    private boolean shelteredAt(LiveResident entity) {
        BlockPos feet = entity.getBlockPos();
        for (int height = 2; height <= 4; height++) {
            BlockPos roof = feet.up(height);
            if (!world.isInBuildLimit(roof) || !world.isChunkLoaded(roof)) return false;
            if (!world.getBlockState(roof).isSideSolidFullSquare(world, roof, Direction.DOWN)) continue;
            if (data.agentBlocks.stream().anyMatch(cell -> cell.position.block().equals(roof)))
                return LiveAgentConstruction.supportsExisting(world, agentStructuralPlan(), roof);
            int planned = data.shelterBlocks.indexOf(Pos.of(roof));
            if (planned < 0) return true; // Native terrain or another real solid roof.
            int first = planned / 12 * 12;
            if (first + 12 > data.shelterBlocks.size()) return false;
            Map<BlockPos, String> shelter = new LinkedHashMap<>();
            for (int cell = first; cell < first + 12; cell++) shelter.put(data.shelterBlocks.get(cell).block(), LOG);
            return LiveStructuralSupport.assess(world, shelter).stable();
        }
        return false;
    }

    private Set<BlockPos> reserved(Resident worker) {
        Set<BlockPos> result = new HashSet<>(unreachable.getOrDefault(worker.id, Map.of()).keySet());
        for (Resident resident : data.residents) {
            if (resident.health <= 0) continue;
            if (resident.target != null && !resident.target.equals(data.stockpile)) result.add(resident.target.block());
            if (resident.destination != null) result.add(resident.destination.block());
        }
        return result;
    }

    private Pos nextBuildSite(Set<BlockPos> reserved, LiveResident entity, boolean repairsOnly, boolean checkRoute) {
        for (Pos block : data.shelterBlocks) {
            if ((!repairsOnly || data.built.contains(block)) && !reserved.contains(block.block())
                    && emptyBuildingCell(block.block()) && supportedPlacement(block.block(), LOG, entity)
                    && (!checkRoute || reachable(entity, "BUILD", block.block()))) return block;
        }
        return null;
    }

    private void defer(LiveResident entity, BlockPos target, int ticks) {
        unreachable.computeIfAbsent(entity.residentId(), ignored -> new HashMap<>()).put(target.toImmutable(), data.tick + ticks);
    }

    private boolean reachable(LiveResident entity, String task, BlockPos target) {
        if (unreachable.getOrDefault(entity.residentId(), Map.of()).containsKey(target)) return false;
        Resident resident = data.residents.stream().filter(person -> person.id.equals(entity.residentId())).findFirst().orElseThrow();
        var kind = resourceKind(task);
        if (kind != null && LiveResourceMemory.blocked(resident.resourceMemory, kind, memoryCell(target), data.tick)) return false;
        if (entity.canReachAvoiding(target, workReach(task), constructionObstacles(task, target))) return true;
        if (!entity.pathDeferred() && entity.canPlanRoute()) {
            defer(entity, target, 200);
            rememberFailedRoute(resident, task, target);
        }
        return false;
    }

    private static LiveResourceMemory.Kind resourceKind(String task) {
        return switch (task) {
            case "DRINK" -> LiveResourceMemory.Kind.WATER;
            case "WOOD" -> LiveResourceMemory.Kind.OAK_LOG;
            case "LEAVES" -> LiveResourceMemory.Kind.OAK_LEAVES;
            case "BERRIES" -> LiveResourceMemory.Kind.BERRIES;
            case "WHEAT" -> LiveResourceMemory.Kind.WHEAT;
            case "SEEDS" -> LiveResourceMemory.Kind.SEED_GRASS;
            case "MINE", "AGENT_MINE" -> LiveResourceMemory.Kind.MINERAL;
            default -> null;
        };
    }

    private static LiveResourceMemory.Cell memoryCell(BlockPos pos) {
        return new LiveResourceMemory.Cell(pos.getX(), pos.getY(), pos.getZ());
    }

    private void rememberFailedRoute(Resident resident, String task, BlockPos target) {
        var kind = resourceKind(task);
        if (kind != null) resident.resourceMemory = LiveResourceMemory.routeFailure(
                resident.resourceMemory, kind, memoryCell(target), data.tick);
    }

    /** Record only nearby visible, loaded observations; the shared index never fills anyone's personal memory. */
    private void observeResource(Resident resident, LiveResident entity, String task, BlockPos target, boolean present) {
        var kind = resourceKind(task);
        if (kind == null || !world.isChunkLoaded(target) || target.getSquaredDistance(entity.getBlockPos()) > 64) return;
        if (!LiveEcology.loadedSightline(world, entity.getEyePos(), Vec3d.ofCenter(target))) return;
        var hit = world.raycast(new net.minecraft.world.RaycastContext(entity.getEyePos(), Vec3d.ofCenter(target),
                net.minecraft.world.RaycastContext.ShapeType.COLLIDER, net.minecraft.world.RaycastContext.FluidHandling.NONE, entity));
        if (hit.getType() != net.minecraft.util.hit.HitResult.Type.MISS && !hit.getBlockPos().equals(target)) return;
        resident.resourceMemory = LiveResourceMemory.observeNearby(resident.resourceMemory, kind,
                memoryCell(target), memoryCell(entity.getBlockPos()), data.tick, present);
    }

    private LiveEcology.ResourceRoute resourceRoute(LiveResident entity, String task) {
        return new LiveEcology.ResourceRoute() {
            private Resident resident() {
                return data.residents.stream().filter(person -> person.id.equals(entity.residentId())).findFirst().orElseThrow();
            }
            @Override public int priority(BlockPos target) {
                return LiveResourceMemory.priority(resident().resourceMemory, resourceKind(task), memoryCell(target), data.tick);
            }
            @Override public boolean test(BlockPos target) {
                // The finder has already checked that this resource exists in the loaded world.
                observeResource(resident(), entity, task, target, true);
                return reachable(entity, task, target);
            }
        };
    }

    private boolean nearWork(LiveResident entity, String task, BlockPos target) {
        if (task.equals("AGENT_EAT_CARRIED")) return true;
        if (task.equals("AGENT_MOVE")) return LiveAgentMovement.reached(entity, target);
        return entity.nearAvoiding(target, workReach(task), constructionObstacles(task, target));
    }

    private boolean moveToWork(LiveResident entity, String task, BlockPos target) {
        if (task.equals("AGENT_MOVE")) return entity.moveToCell(target, 0.6);
        return entity.moveNearAvoiding(target, 0.6, workReach(task), constructionObstacles(task, target));
    }

    private Set<BlockPos> constructionObstacles(String task, BlockPos target) {
        if (task.equals("AGENT_PLACE") || task.equals("AGENT_PLANT")) return Set.of(target);
        if (task.equals("AGENT_TILL")) return Set.of(target.up());
        if (!Set.of("BUILD", "BUILD_EXTRA", "PLACE_MOVE_BUILD", "PLACE_FURNACE", "PLACE_MECHANICAL").contains(task)) return Set.of();
        // A worker on top of a barrel must step down before neighbouring roof cells
        // close a ring around its head. Test the whole bounded final plan, not only
        // today's target. These cells restrict work endpoints; native walking still
        // crosses the real, currently open world without teleporting or placing blocks.
        Set<BlockPos> obstacles = new HashSet<>();
        data.shelterBlocks.forEach(pos -> obstacles.add(pos.block()));
        data.developmentPlan.forEach(cell -> obstacles.add(cell.position.block()));
        if (data.relocation != null) {
            obstacles.add(data.relocation.target.block()); obstacles.add(data.relocation.workbench.block());
            data.relocation.shelterBlocks.forEach(pos -> obstacles.add(pos.block()));
            data.relocation.developmentPlan.forEach(cell -> obstacles.add(cell.position.block()));
        }
        if (data.smelter != null) obstacles.add(data.smelter.block());
        if (data.mechanicalPlan != null) { obstacles.add(data.mechanicalPlan.machine.block()); obstacles.add(data.mechanicalPlan.shaft.block()); }
        obstacles.add(target);
        return obstacles;
    }

    private BlockPos findWater(LiveResident entity) {
        Set<BlockPos> candidates = new HashSet<>();
        Set<BlockPos> anchors = new HashSet<>();
        anchors.add(stockpile());
        if (data.relocation != null) anchors.add(data.relocation.target.block());
        for (BlockPos anchor : anchors) for (BlockPos pos : LiveResourceIndex.candidates(world, anchor, RADIUS, LiveResourceIndex.Kind.WATER)) {
            if (unreachable.getOrDefault(entity.residentId(), Map.of()).containsKey(pos)
                    || pos.getSquaredDistance(anchor) > RADIUS * RADIUS
                    || !LiveEcology.hasWater(world, pos)
                    || LiveEcology.standingPositions(world, pos).isEmpty()) continue;
            candidates.add(pos.toImmutable());
        }
        var route = resourceRoute(entity, "DRINK");
        return candidates.stream().sorted(LiveEcology.resourceOrder(entity.getBlockPos(), route))
                .limit(16).filter(route).findFirst().orElse(null);
    }

    private String displayTask(Resident resident) {
        return repairTask(resident) ? "REPAIR " + resident.task
                : resident.task.equals("CRAFT") && SmeltingCatalog.find(resident.recipe).isPresent() ? "SMELT" : resident.task;
    }

    private void refreshActivities() {
        for (Resident resident : data.residents) {
            LiveResident entity = entities.get(resident.id);
            if (entity != null && !entity.isRemoved())
                entity.setActivity(displayTask(resident), resident.lastDecision, data.paused, waiting);
        }
    }

    private void synchronizeResidents() {
        if (overlayTerminalResidents(data)) residentStateDirty = true;
        for (Resident resident : data.residents) {
            LiveResident entity = entities.get(resident.id);
            if (terminalResidents.contains(resident.id) || resident.health <= 0) {
                if (entity != null) { entity.discard(); entities.remove(resident.id); }
                continue;
            }
            if (entity != null && !entity.isRemoved()) continue;
            var position = new Vec3d(resident.x, resident.y, resident.z);
            if (!world.isChunkLoaded(BlockPos.ofFloored(position))) continue;
            entity = new LiveResident(world, resident.id, ResidentNames.key(resident.id), position);
            entity.setUuid(UUID.nameUUIDFromBytes(("genesis-live:" + data.dimension + ":" + data.origin + ":" + resident.id)
                    .getBytes(StandardCharsets.UTF_8)));
            var existing = world.getEntity(entity.getUuid());
            if (existing instanceof LiveResident same) entity = same;
            else if (existing != null) throw new IllegalStateException("Resident UUID is occupied by another entity");
            else {
                applyResidentHealth(resident, entity);
                if (!world.spawnEntity(entity)) throw new IllegalStateException("Could not spawn resident " + resident.id);
            }
            entity.setDeathListener(this::residentDied);
            LiveResidentAppearance.apply(entity, resident.id, data.society.person(resident.id).child());
            entity.setDamageListener(this::residentInjured);
            entities.put(resident.id, entity);
        }
        refreshActivities();
    }

    /** Only actual loaded line-of-sight witnesses receive a fact. No opinions, global incident IDs or unseen assailants. */
    private void captureWitnesses(LiveResident victim, net.minecraft.entity.Entity attacker, AgentPerception.EventKind kind) {
        var identities = LiveAgentSocialView.residentIds(entities.values());
        for (Resident observer : data.residents) {
            if (observer.id.equals(victim.residentId()) && kind == AgentPerception.EventKind.DEATH
                    || observer.health <= 0 || terminalResidents.contains(observer.id)) continue;
            LiveResident body = entities.get(observer.id);
            if (body == null || observer.witnessMemory.nextSequence() == Long.MAX_VALUE) continue;
            var seen = LiveAgentSocialView.witness(world, body, victim, attacker, identities, kind,
                    observer.witnessMemory.nextSequence(), data.tick);
            if (seen.isEmpty()) continue;
            var fact = seen.get();
            observer.witnessMemory = AgentPerception.remember(observer.witnessMemory, fact.tick(), fact.kind(),
                    fact.position(), fact.subjectId(), fact.actorId());
            witnessOverlay.put(observer.id, observer.witnessMemory);
            residentStateDirty = true;
        }
    }

    /** A corpse's cargo stays in the authoritative ledger; it is never dropped and recreated. */
    private void residentDied(LiveResident entity, net.minecraft.entity.damage.DamageSource source) {
        if (closed || terminalResidents.contains(entity.residentId())) return;
        observeViolence(entity, source, true);
        for (Resident resident : data.residents) {
            if (!resident.id.equals(entity.residentId()) || resident.health <= 0) continue;
            recordResidentDeath(resident, entity, "external " + source.getName(), source.getAttacker());
            break;
        }
        // Persist inside the native death callback, including when paused: a save or restart
        // before the next controller tick must not resurrect a killed resident.
        try { persistResidentChanges(); }
        catch (IOException exception) {
            data.paused = true;
            waiting = "Resident death could not be saved: " + exception.getMessage();
            suspendAgentWork();
            entities.values().forEach(LiveResident::freeze);
            // Keep the dirty tombstone in memory and retry on the next tick/save. Do not turn
            // an I/O failure in an entity callback into an unhandled server exception.
        }
    }

    private void residentInjured(LiveResident entity, net.minecraft.entity.damage.DamageSource source) {
        if (closed) return;
        captureWitnesses(entity, source.getAttacker(), AgentPerception.EventKind.INJURY);
        observeViolence(entity, source, false);
        if (closed) return;
        for (Resident resident : data.residents) {
            if (!resident.id.equals(entity.residentId()) || resident.health <= 0) continue;
            resident.health = Math.max(0, Math.min(100, 100.0 * entity.getHealth() / entity.getMaxHealth()));
            residentStateDirty = true;
            event(data, resident.id + " injured by " + source.getName() + "; health=" + Math.round(resident.health));
            break;
        }
        try { persistResidentChanges(); }
        catch (IOException exception) {
            data.paused = true;
            waiting = "Resident injury could not be saved: " + exception.getMessage();
            suspendAgentWork();
            entities.values().forEach(LiveResident::freeze);
        }
    }

    private void recordResidentDeath(Resident resident, LiveResident entity, String cause) {
        recordResidentDeath(resident, entity, cause, null);
    }

    private void recordResidentDeath(Resident resident, LiveResident entity, String cause, net.minecraft.entity.Entity attacker) {
        if (!terminalResidents.contains(resident.id) && entity != null)
            captureWitnesses(entity, attacker, AgentPerception.EventKind.DEATH);
        terminalResidents.add(resident.id);
        terminalDeathTicks.putIfAbsent(resident.id, data.tick);
        terminalDeathHistory.putIfAbsent(resident.id, data.tick + ": " + resident.id + " died from " + cause
                + "; carried resources retained in the ledger");
        resident.health = 0;
        if (resident.personalLearning != null) resident.personalLearning = PersonalLearning.terminate(resident.personalLearning);
        resident.spatialMemory = AgentSpatialMemory.terminate(resident.spatialMemory);
        agentObservations.remove(resident.id);
        if (!closing) {
            agentWork.register(resident.id, true);
            agentWork.terminate(resident.id);
        }
        if (data.society != null && data.society.person(resident.id).alive())
            data.society = LiveSociety.observeThreat(data.society, resident.id, List.of(), data.tick, true, socialMode(data));
        if (entity != null) {
            resident.x = entity.getX(); resident.y = entity.getY(); resident.z = entity.getZ();
        }
        cancel(resident, entity, "Died from " + cause + "; carried resources retained in the ledger");
        restoreDeathHistory(data, resident.id);
        unreachable.remove(resident.id);
        residentStateDirty = true;
        if (entity != null) { entity.setHealth(0); entity.discard(); entities.remove(resident.id, entity); }
        reportAgentStopFailures();
    }

    /** Overlay death only. Never merge pre-failure cargo, costs, or world operations into a WAL after-state. */
    private boolean overlayTerminalResidents(Data state) {
        boolean changed = false;
        for (Resident resident : state.residents) {
            var latest = witnessOverlay.get(resident.id);
            if (latest != null && latest.nextSequence() > resident.witnessMemory.nextSequence()) {
                resident.witnessMemory = latest;
                changed = true;
            }
            if (!resident.witnessMemory.events().isEmpty()) {
                long witnessedTick = resident.witnessMemory.events().getLast().tick();
                if (state.tick < witnessedTick) { state.tick = witnessedTick; changed = true; }
            }
        }
        // Recovered resources can come from an earlier tick; an observed death's clock must not rewind.
        for (Resident resident : state.residents) {
            boolean biographyDead = state.society != null && !state.society.person(resident.id).alive();
            if (resident.health <= 0 || biographyDead) {
                terminalResidents.add(resident.id);
                terminalDeathTicks.putIfAbsent(resident.id,
                        biographyDead ? state.society.person(resident.id).deathTick() : state.tick);
            }
        }
        for (long deathTick : terminalDeathTicks.values()) if (state.tick < deathTick) {
            state.tick = deathTick;
            changed = true;
        }
        for (Resident resident : state.residents) {
            boolean dead = terminalResidents.contains(resident.id) || resident.health <= 0
                    || state.society != null && !state.society.person(resident.id).alive();
            if (!dead) {
                if (!closing) agentWork.register(resident.id, true);
                continue;
            }
            terminalResidents.add(resident.id);
            agentObservations.remove(resident.id);
            if (!resident.spatialMemory.dead()) {
                resident.spatialMemory = AgentSpatialMemory.terminate(resident.spatialMemory);
                changed = true;
            }
            if (resident.personalLearning != null && resident.personalLearning.status() != PersonalLearning.Status.DEAD) {
                resident.personalLearning = PersonalLearning.terminate(resident.personalLearning);
                changed = true;
            }
            if (!closing) agentWork.register(resident.id, false);
            if (restoreDeathHistory(state, resident.id)) changed = true;
            if (resident.health != 0 || !resident.task.equals("IDLE") || resident.target != null
                    || resident.destination != null || resident.work != 0 || resident.stalled != 0
                    || resident.recipe != null || resident.material != null || resident.careTarget != null
                    || resident.agentCount != 0 || "ACCEPTED".equals(resident.actionResult)) {
                resident.health = 0;
                clear(resident);
                if ("AGENT".equals(resident.decisionSource)) resident.actionResult = "CANCELLED";
                resident.lastDecision = "Deceased; carried resources retained in the ledger";
                changed = true;
            }
            if (state.society != null && state.society.person(resident.id).alive()) {
                state.society = LiveSociety.observeThreat(state.society, resident.id, List.of(), state.tick, true, socialMode(state));
                changed = true;
            }
            LiveResident entity = entities.get(resident.id);
            if (entity != null) entity.freeze();
        }
        reportAgentStopFailures();
        if (restoreAgentStopHistory(state)) changed = true;
        if (agentStopFailed && !state.paused) { state.paused = true; changed = true; }
        return changed;
    }

    private boolean restoreDeathHistory(Data state, String residentId) {
        String recorded = terminalDeathHistory.get(residentId);
        if (recorded == null || state.history.contains(recorded)) return false;
        state.history.add(recorded);
        if (state.history.size() > 2000) state.history.removeFirst();
        return true;
    }

    private boolean restoreAgentStopHistory(Data state) {
        boolean changed = false;
        for (String recorded : agentStopHistory) if (!state.history.contains(recorded)) {
            state.history.add(recorded);
            if (state.history.size() > 2000) state.history.removeFirst();
            changed = true;
        }
        return changed;
    }

    private void reconcileResidentHealth() throws IOException {
        if (overlayTerminalResidents(data)) residentStateDirty = true;
        for (Resident resident : data.residents) {
            LiveResident entity = entities.get(resident.id);
            if (entity == null || resident.health <= 0) continue;
            if (entity.physicallyDead()) {
                recordResidentDeath(resident, entity, "native world damage");
            } else {
                double health = Math.max(0, Math.min(100, 100.0 * entity.getHealth() / entity.getMaxHealth()));
                // The native field is a float; do not mistake conversion noise from our own
                // needs update for damage and perform an unnecessary durable write each tick.
                if (Math.abs(resident.health - health) > 0.001) {
                    resident.health = health;
                    residentStateDirty = true;
                }
            }
        }
        persistResidentChanges();
    }

    private static void applyResidentHealth(Resident resident, LiveResident entity) {
        entity.setHealth((float) (entity.getMaxHealth() * resident.health / 100.0));
    }

    private void persistResidentChanges() throws IOException {
        // Native callbacks during a world write must not overwrite its authoritative resource after-state.
        // commit() or the rollback handler will first adopt that state and then overlay terminal identities.
        if (insideWorldCommit) return;
        if (reconcileAgentExperience(data)) residentStateDirty = true;
        if (!residentStateDirty) return;
        updateState(data);
        residentStateDirty = false;
    }

    /** Capture only this body's state, never another resident or shared inventories. */
    private AgentExperience.Body agentBody(Data state, Resident resident) {
        LiveResident entity = entities.get(resident.id);
        BlockPos position = entity != null && !entity.isRemoved() ? entity.getBlockPos()
                : BlockPos.ofFloored(resident.x, resident.y, resident.z);
        return new AgentExperience.Body(state.tick, LiveAgentView.position(position),
                new WorldAgentProtocol.Needs(resident.hunger, resident.thirst, resident.fatigue, resident.health),
                resident.cargo, AgentEquipment.observed(resident.tools));
    }

    /**
     * Reconcile only final results. clear()/cancel() can be intermediate steps (e.g. REST),
     * so neither records an episode. Economic results enter the same WAL after-state;
     * a native death during that write is reconciled only after its authoritative adoption.
     */
    private boolean reconcileAgentExperience(Data state) {
        boolean changed = false;
        for (Resident resident : state.residents) {
            boolean dead = resident.health <= 0 || terminalResidents.contains(resident.id)
                    || state.society != null && !state.society.person(resident.id).alive();
            if (!resident.agentExperience.episodes().isEmpty()) {
                AgentExperience.Episode pending = resident.agentExperience.episodes().getLast();
                if ("ACCEPTED".equals(pending.result())) {
                    String result = dead ? "DIED" : !"AGENT".equals(resident.decisionSource) ? "CANCELLED"
                            : "COMPLETED".equals(resident.actionResult) || "CANCELLED".equals(resident.actionResult)
                            ? resident.actionResult : null;
                    if (result != null) {
                        AgentExperience.State next = AgentExperience.finish(resident.agentExperience, pending.sequence(),
                                agentBody(state, resident), result);
                        if (next != resident.agentExperience) { resident.agentExperience = next; changed = true; }
                    }
                }
            }
            // Same durable after-state as the action result; replay cannot increment a visit twice.
            var spatial = dead ? AgentSpatialMemory.terminate(resident.spatialMemory)
                    : AgentSpatialMemory.resolve(resident.spatialMemory, resident.agentExperience, state.tick, resident.agentSequence);
            if (spatial != resident.spatialMemory) { resident.spatialMemory = spatial; changed = true; }
        }
        return changed;
    }

    /** Every direct durable state write closes finalized episodes before serialization. */
    private void updateState(Data state) throws IOException {
        if (reconcileAgentExperience(state) && state == data) residentStateDirty = true;
        store.updateState(encode(state));
    }

    private void capturePositions() {
        for (Resident resident : data.residents) {
            LiveResident entity = entities.get(resident.id);
            if (entity != null && !entity.isRemoved()) {
                resident.x = entity.getX(); resident.y = entity.getY(); resident.z = entity.getZ();
            }
        }
    }

    private boolean chunksReady() {
        if (!world.isChunkLoaded(stockpile())) return false;
        if (data.relocation != null && (!world.isChunkLoaded(data.relocation.target.block())
                || !world.isChunkLoaded(data.relocation.workbench.block()))) return false;
        for (Resident resident : data.residents) {
            if (resident.health <= 0) continue;
            if (!world.isChunkLoaded(BlockPos.ofFloored(resident.x, resident.y, resident.z))) return false;
        }
        for (var pending : store.pending()) {
            if (pending.key().startsWith("block/") && !world.isChunkLoaded(parseBlockKey(pending.key()))) return false;
            if (pending.key().startsWith("exchange/") && !world.isChunkLoaded(exchangePosition(pending.key()))) return false;
            if (pending.key().startsWith("inventory/") && !world.isChunkLoaded(inventoryPosition(pending.key()))) return false;
        }
        return true;
    }

    private boolean entityTicksReady() {
        if (!world.shouldTickEntity(stockpile())) return false;
        if (data.relocation != null && (!world.shouldTickEntity(data.relocation.target.block())
                || !world.shouldTickEntity(data.relocation.workbench.block()))) return false;
        for (Resident resident : data.residents) {
            if (resident.health > 0 && !world.shouldTickEntity(BlockPos.ofFloored(resident.x, resident.y, resident.z)))
                return false;
        }
        return true;
    }

    public void save() throws IOException {
        reconcileResidentHealth();
        capturePositions();
        updateState(data);
        if (chunksReady()) { checkpoint(); recoveryNeeded = false; }
    }

    @Override public void close() throws IOException {
        if (closed || closeInProgress) return;
        if (insideAgentStopCallback.get())
            throw new IOException("Request colony close after the agent stop callback returns");
        closeInProgress = true;
        closing = true;
        try {
            agentObservations.clear();
            agentWork.close();
            drainDeferredAgentStops();
            reportAgentStopFailures();
            entities.values().forEach(LiveResident::freeze);
            save();
            synchronized (deferredAgentStops) {
                if (!deferredAgentStops.isEmpty()) throw new IOException("Deferred agent stops still await completion");
            }
            if (!store.pending().isEmpty()) throw new IOException("Cannot release inventories while journal chunks await recovery");
            if (agentStopFailed) throw new IOException("Agent work termination is unconfirmed");
            unbindInventories();
            // A failed save retains this frozen object and its only not-yet-durable death records for retry.
            closed = true;
            entities.values().forEach(LiveResident::discard);
            entities.clear();
        } catch (IOException | RuntimeException exception) {
            if (!data.paused) { data.paused = true; residentStateDirty = true; }
            freezeInventories();
            throw exception;
        } finally {
            // Reentrant stop callbacks share the outer close; a later failed-save retry is a new attempt.
            closeInProgress = false;
        }
    }

    private DefaultedList<ItemStack> inventory() throws IOException {
        if (!world.isChunkLoaded(stockpile()) || !(world.getBlockEntity(stockpile()) instanceof BarrelBlockEntity barrel)) {
            throw new IOException("Managed stockpile barrel is missing or unloaded; no resources will be recreated");
        }
        return copy(barrel);
    }

    private static DefaultedList<ItemStack> copy(BarrelBlockEntity barrel) {
        DefaultedList<ItemStack> items = DefaultedList.ofSize(barrel.size(), ItemStack.EMPTY);
        for (int slot = 0; slot < items.size(); slot++) items.set(slot, barrel.getStack(slot).copy());
        return items;
    }

    private static DefaultedList<ItemStack> copy(DefaultedList<ItemStack> input) {
        DefaultedList<ItemStack> output = DefaultedList.ofSize(input.size(), ItemStack.EMPTY);
        for (int slot = 0; slot < input.size(); slot++) output.set(slot, input.get(slot).copy());
        return output;
    }

    private String inventoryString(DefaultedList<ItemStack> items) {
        NbtCompound nbt = new NbtCompound();
        Inventories.writeNbt(nbt, items, world.getRegistryManager());
        return nbt.toString();
    }

    private Change inventoryChange(DefaultedList<ItemStack> before, DefaultedList<ItemStack> after) {
        return inventoryChange(stockpile(), before, after);
    }

    private Change inventoryChange(BlockPos position, DefaultedList<ItemStack> before, DefaultedList<ItemStack> after) {
        return new Change("inventory/" + position.getX() + "/" + position.getY() + "/" + position.getZ(),
                inventoryString(before), inventoryString(after));
    }

    private BlockPos inventoryPosition(String key) {
        BlockPos pos = parseBlockKey("block/" + key.substring("inventory/".length()));
        if (!pos.equals(stockpile()) && (data.relocation == null || !pos.equals(data.relocation.target.block()))) {
            throw new IllegalArgumentException("Journal refers to an unmanaged stockpile");
        }
        return pos;
    }

    private static String exchangeKey(BlockPos pos) { return "exchange/" + pos.getX() + "/" + pos.getY() + "/" + pos.getZ(); }

    private BlockPos exchangePosition(String key) {
        if (!key.startsWith("exchange/")) throw new IllegalArgumentException("Invalid exchange inventory key");
        BlockPos pos = parseBlockKey("block/" + key.substring("exchange/".length()));
        if ((data.exchangeInput == null || !data.exchangeInput.block().equals(pos))
                && (data.exchangeOutput == null || !data.exchangeOutput.block().equals(pos))) {
            throw new IllegalArgumentException("Journal refers to an unconfigured exchange barrel");
        }
        return pos;
    }

    private BarrelBlockEntity journalBarrel(BlockPos position) throws IOException {
        if (!world.isChunkLoaded(position) || !(world.getBlockEntity(position) instanceof BarrelBlockEntity barrel)) {
            throw new IOException("Journal barrel is missing or unloaded: " + position.toShortString());
        }
        return barrel;
    }

    private Change change(LiveEcology.Change change) {
        return new Change(blockKey(change.position()), blockString(change.before()), blockString(change.after()));
    }

    private static String blockString(BlockState state) { return NbtHelper.fromBlockState(state).toString(); }
    private static String blockKey(BlockPos pos) { return "block/" + pos.getX() + "/" + pos.getY() + "/" + pos.getZ(); }
    private static BlockPos parseBlockKey(String key) {
        String[] parts = key.split("/");
        if (parts.length != 4 || !parts[0].equals("block")) throw new IllegalArgumentException("Invalid journal block key");
        return new BlockPos(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
    }

    private final class WorldAccess implements WorldTransactionStore.WorldAccess {
        @Override public String read(String key) throws IOException {
            if (key.equals("inventory")) return inventoryString(inventory());
            if (key.startsWith("inventory/")) return inventoryString(copy(journalBarrel(inventoryPosition(key))));
            if (key.startsWith("exchange/")) return inventoryString(copy(journalBarrel(exchangePosition(key))));
            BlockPos pos = parseBlockKey(key);
            if (!world.isChunkLoaded(pos)) throw new IOException("Journal needs loaded chunk at " + pos);
            return blockString(world.getBlockState(pos));
        }
        @Override public void write(String key, String value) throws IOException {
            try {
                NbtCompound nbt = StringNbtReader.parse(value);
                if (key.equals("inventory") || key.startsWith("inventory/") || key.startsWith("exchange/")) {
                    BarrelBlockEntity barrel = journalBarrel(key.equals("inventory") ? stockpile()
                            : key.startsWith("inventory/") ? inventoryPosition(key) : exchangePosition(key));
                    DefaultedList<ItemStack> items = DefaultedList.ofSize(barrel.size(), ItemStack.EMPTY);
                    Inventories.readNbt(nbt, items, world.getRegistryManager());
                    for (int slot = 0; slot < items.size(); slot++) barrel.setStack(slot, items.get(slot));
                    barrel.markDirty();
                } else {
                    BlockPos pos = parseBlockKey(key);
                    if (!world.isChunkLoaded(pos)) throw new IOException("Journal target chunk unloaded");
                    BlockState target = NbtHelper.toBlockState(world.getRegistryManager().getWrapperOrThrow(RegistryKeys.BLOCK), nbt);
                    try (var permit = WorldMutationProtection.permit(blockOwner)) {
                        if (!world.getBlockState(pos).equals(target) && !world.setBlockState(pos, target, Block.NOTIFY_ALL)) {
                            throw new IOException("Could not apply journal block at " + pos);
                        }
                    }
                }
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) {
                throw new IOException("Malformed journal NBT", exception);
            }
        }
        @Override public void flush() throws IOException {
            List<BlockPos> positions = new ArrayList<>();
            positions.add(stockpile());
            for (var pending : store.pending()) {
                if (pending.key().startsWith("block/")) positions.add(parseBlockKey(pending.key()));
                if (pending.key().startsWith("exchange/")) positions.add(exchangePosition(pending.key()));
                if (pending.key().startsWith("inventory/")) positions.add(inventoryPosition(pending.key()));
            }
            CheckedWorldFlush.flush(world, positions);
        }
    }

    private void checkInventoryBalance(Data state) throws IOException {
        Map<String, Integer> actual = counts(inventory());
        if (state.relocation != null && state.relocation.phase.equals("HAUL")) {
            counts(copy(journalBarrel(state.relocation.target.block()))).forEach((item, count) -> add(actual, item, count));
        }
        for (Resident resident : state.residents) {
            if (resident.haul != null) counts(haulInventory(resident.haul)).forEach((item, count) -> add(actual, item, count));
            resident.cargo.forEach((item, count) -> add(actual, item, count));
            resident.tools.keySet().forEach(item -> add(actual, item, 1));
        }
        Map<String, Integer> expected = new LinkedHashMap<>(state.initialItems);
        state.produced.forEach((item, count) -> add(expected, item, count));
        state.crafted.forEach((item, count) -> add(expected, item, count));
        state.imported.forEach((item, count) -> add(expected, item, count));
        state.consumed.forEach((item, count) -> add(expected, item, -count));
        state.exported.forEach((item, count) -> add(expected, item, -count));
        if (!actual.equals(expected)) throw new IOException("Stockpile balance changed outside Genesis; paused without overwriting inventory");
    }

    private static Map<String, Integer> counts(DefaultedList<ItemStack> items) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (ItemStack item : items) if (!item.isEmpty()) add(result, Registries.ITEM.getId(item.getItem()).toString(), item.getCount());
        return result;
    }

    private static boolean insert(DefaultedList<ItemStack> inventory, String item, int count) {
        var type = Registries.ITEM.get(Identifier.of(item));
        for (int i = 0; i < inventory.size() && count > 0; i++) {
            ItemStack stack = inventory.get(i);
            if (!stack.isEmpty() && stack.isOf(type) && stack.getComponents().equals(new ItemStack(type).getComponents())) {
                int moved = Math.min(count, stack.getMaxCount() - stack.getCount());
                stack.increment(moved); count -= moved;
            }
        }
        for (int i = 0; i < inventory.size() && count > 0; i++) if (inventory.get(i).isEmpty()) {
            int moved = Math.min(count, type.getMaxCount());
            inventory.set(i, new ItemStack(type, moved)); count -= moved;
        }
        return count == 0;
    }

    /** Count-only cargo must never strip names, damage or other components from an existing stack. */
    private static boolean removePlain(DefaultedList<ItemStack> inventory, String item, int count) {
        var type = Registries.ITEM.get(Identifier.of(item));
        var components = new ItemStack(type).getComponents();
        int available = inventory.stream().filter(stack -> !stack.isEmpty() && stack.isOf(type)
                && stack.getComponents().equals(components)).mapToInt(ItemStack::getCount).sum();
        if (available < count) return false;
        for (ItemStack stack : inventory) if (!stack.isEmpty() && stack.isOf(type) && stack.getComponents().equals(components)) {
            int moved = Math.min(count, stack.getCount()); stack.decrement(moved); count -= moved;
            if (count == 0) return true;
        }
        return false;
    }

    private static boolean remove(DefaultedList<ItemStack> inventory, String item, int count) {
        if (counts(inventory).getOrDefault(item, 0) < count) return false;
        for (ItemStack stack : inventory) if (!stack.isEmpty() && Registries.ITEM.getId(stack.getItem()).toString().equals(item)) {
            int moved = Math.min(count, stack.getCount()); stack.decrement(moved); count -= moved;
            if (count == 0) return true;
        }
        return false;
    }

    private static void add(Map<String, Integer> inventory, String item, int delta) {
        int value = Math.addExact(inventory.getOrDefault(item, 0), delta);
        if (value < 0) throw new IllegalStateException("Negative item balance: " + item);
        if (value == 0) inventory.remove(item); else inventory.put(item, value);
    }
    private static void clear(Resident resident) {
        if ("AGENT".equals(resident.decisionSource) && "ACCEPTED".equals(resident.actionResult))
            resident.actionResult = "COMPLETED";
        resident.task = "IDLE"; resident.target = null; resident.destination = null; resident.work = 0; resident.stalled = 0;
        resident.recipe = null; resident.material = null; resident.careTarget = null; resident.agentCount = 0;
    }
    private static void cancel(Resident resident, LiveResident entity, String reason) {
        clear(resident); resident.lastDecision = reason; if (entity != null) entity.freeze();
        if ("AGENT".equals(resident.decisionSource)) resident.actionResult = "CANCELLED";
    }
    private static void event(Data data, String message) {
        data.history.add(data.tick + ": " + message);
        if (data.history.size() > 2000) data.history.removeFirst();
    }
    private Data copyData() {
        // This is a private typed state, already checked when loaded. Re-running the external
        // schema upgrader and canonical JSON comparison for every inventory action is wasteful.
        Data copy = COPY_JSON.fromJson(COPY_JSON.toJsonTree(data), Data.class);
        copy.society = data.society; // Immutable biographies, memories and relationships can be shared.
        for (int index = 0; index < copy.residents.size(); index++) {
            copy.residents.get(index).resourceMemory = data.residents.get(index).resourceMemory;
            copy.residents.get(index).agentExperience = data.residents.get(index).agentExperience;
            copy.residents.get(index).witnessMemory = data.residents.get(index).witnessMemory;
            copy.residents.get(index).personalLearning = data.residents.get(index).personalLearning;
            copy.residents.get(index).spatialMemory = data.residents.get(index).spatialMemory;
        }
        overlayTerminalResidents(copy);
        reconcileAgentExperience(copy);
        validate(copy);
        return copy;
    }
    private static JsonObject encode(Data data) { return JSON.toJsonTree(data).getAsJsonObject(); }
    private static Data decode(JsonObject json) {
        json = LiveSnapshotValidator.upgrade(json);
        LiveSnapshotValidator.validate(json);
        Data data = JSON.fromJson(json, Data.class); validate(data); return data;
    }
    private static void validate(Data data) {
        if (data == null || data.version != 18 || data.needs == null || data.dimension == null || data.stockpile == null || data.origin == null || data.tick < 0
                || data.lastDevelopmentPlanTick < 0 || data.lastDevelopmentPlanTick > data.tick || data.autonomousDevelopment && !data.developing
                || data.residents == null || data.residents.isEmpty() || data.residents.size() > LiveSociety.MAX_PEOPLE
                || data.shelterBlocks == null || data.built == null || data.agentBlocks == null || data.agentBlocks.size() > 256 || data.replantSites == null || data.history == null
                || data.initialItems == null || data.produced == null || data.consumed == null || data.crafted == null
                || data.imported == null || data.exported == null || data.exportReserves == null
                || data.farmPlots == null || data.developmentPlan == null || data.developmentBuilt == null) {
            throw new IllegalArgumentException("Invalid live colony snapshot");
        }
        Set<String> ids = new HashSet<>();
        PersonalLearning.Contract commonPersonalContract = null;
        if (data.personalLearningEnabled && !"AGENT".equals(data.controller))
            throw new IllegalArgumentException("Enabled personal learning requires the AGENT controller");
        for (Resident resident : data.residents) {
            if (resident == null || resident.id == null || !ids.add(resident.id) || resident.cargo == null || resident.tools == null
                    || resident.task == null || resident.lastDecision == null
                    || !Set.of("IDLE", "AGENT_MOVE", "AGENT_WITHDRAW", "AGENT_CRAFT", "AGENT_PLACE", "AGENT_EQUIP", "AGENT_MINE", "AGENT_TILL", "AGENT_PLANT", "AGENT_EAT_CARRIED", "WOOD", "BERRIES", "LEAVES", "DEPOSIT", "TAKE_LOG", "TAKE_SAPLING", "BUILD", "PLANT", "EAT", "DRINK", "REST",
                    "TAKE_RECIPE", "CRAFT", "TAKE_HOE", "TAKE_AXE", "TAKE_BUILD", "BUILD_EXTRA", "TAKE_SEED", "PLANT_WHEAT", "TILL", "WHEAT", "SEEDS",
                    "TAKE_MOVE_BUILD", "PLACE_MOVE_BUILD", "HAUL_TAKE", "HAUL_DEPOSIT", "ARRIVE", "TAKE_PICKAXE", "MINE",
                    "TAKE_TOOL", "TAKE_FURNACE", "PLACE_FURNACE", "TAKE_CHILD_FOOD", "FEED_CHILD", "CHILD_FOLLOW", "FLEE", "TAKE_ESTATE",
                    "TAKE_BERRY", "PLANT_BERRY", "TAKE_MECHANICAL", "PLACE_MECHANICAL", "TAKE_AID_FOOD", "FEED_ADULT").contains(resident.task)
                    || !resident.task.equals("IDLE") && resident.target == null
                    || !Double.isFinite(resident.x) || !Double.isFinite(resident.y) || !Double.isFinite(resident.z)) {
                throw new IllegalArgumentException("Invalid live resident");
            }
            for (double value : new double[]{resident.hunger, resident.thirst, resident.fatigue, resident.health}) {
                if (!Double.isFinite(value) || value < 0 || value > 100) throw new IllegalArgumentException("Invalid live resident need");
            }
            checkItems(resident.cargo);
            LiveResourceMemory.validate(resident.resourceMemory, resident.id, data.tick);
            AgentExperience.validate(resident.agentExperience, resident.id, data.tick, resident.agentSequence);
            boolean dead = resident.health <= 0 || data.society != null && !data.society.person(resident.id).alive();
            LiveAgentSpatialMemoryJson.validate(resident.spatialMemory, resident.id, data.tick, resident.agentSequence, dead);
            LivePersonalLearningJson.validate(resident.personalLearning, resident.id, data.tick, resident.agentSequence, dead, resident.agentExperience);
            if (data.personalLearningEnabled && !dead) {
                if (resident.personalLearning == null || !resident.personalLearning.contract().controllerId().equals(data.controllerId))
                    throw new IllegalArgumentException("Enabled life lacks the recorded personal base contract");
                if (commonPersonalContract == null) commonPersonalContract = resident.personalLearning.contract();
                else if (!commonPersonalContract.equals(resident.personalLearning.contract()))
                    throw new IllegalArgumentException("Enabled lives disagree about their base feature/rule contract");
            }
            if (resident.witnessMemory == null || !resident.id.equals(resident.witnessMemory.ownerId())
                    || resident.environmentalBurden == null) throw new IllegalArgumentException("Missing or foreign personal body state");
            AgentPerception.eventsFor(resident.id, data.tick, resident.witnessMemory.events());
        }
        checkItems(data.initialItems); checkItems(data.produced); checkItems(data.consumed); checkItems(data.crafted);
        checkItems(data.imported); checkItems(data.exported);
        if (data.society != null) LiveSociety.validate(data.society, data.residents.stream().map(person -> person.id).toList(), data.tick);
        if (data.incidents == null || data.incidents.size() > 32) throw new IllegalArgumentException("Invalid incident history");
        if (new HashSet<>(data.built).size() != data.built.size() || !data.shelterBlocks.containsAll(data.built)) {
            throw new IllegalArgumentException("Invalid built block record");
        }
    }
    private static void checkItems(Map<String, Integer> items) {
        for (var item : items.entrySet()) if (item.getKey() == null || item.getValue() == null || item.getValue() <= 0
                || !Registries.ITEM.containsId(Identifier.of(item.getKey()))) throw new IllegalArgumentException("Invalid live inventory");
    }

    public record Pos(int x, int y, int z) {
        static Pos of(BlockPos pos) { return new Pos(pos.getX(), pos.getY(), pos.getZ()); }
        public BlockPos block() { return new BlockPos(x, y, z); }
    }
    private record BuildCell(Pos position, String block, String material, String project) { }
    private static final class Data {
        int version = 18;
        String controller = "BASELINE", controllerId = "baseline";
        boolean personalLearningEnabled;
        boolean autonomousDevelopment;
        long lastDevelopmentPlanTick;
        LiveNeeds.Config needs = LiveNeeds.Config.legacy();
        String dimension;
        Pos stockpile;
        Pos origin;
        Pos quarryCenter, sawmill, smelter;
        MechanicalPlan mechanicalPlan;
        Relocation relocation;
        int unusableTicks;
        List<Pos> retiredBlocks = new ArrayList<>();
        long tick;
        boolean paused;
        List<Resident> residents = new ArrayList<>();
        LiveSociety.State society;
        List<Incident> incidents = new ArrayList<>();
        List<Pos> shelterBlocks = new ArrayList<>();
        // Historical completion markers. Actual integrity is observed in the loaded world.
        List<Pos> built = new ArrayList<>();
        List<AgentBlock> agentBlocks = new ArrayList<>();
        List<Pos> replantSites = new ArrayList<>();
        Map<String, Integer> initialItems = new LinkedHashMap<>();
        Map<String, Integer> produced = new LinkedHashMap<>();
        Map<String, Integer> consumed = new LinkedHashMap<>();
        boolean developing;
        List<Pos> farmPlots = new ArrayList<>();
        List<BuildCell> developmentPlan = new ArrayList<>();
        List<Pos> developmentBuilt = new ArrayList<>();
        Map<String, Integer> crafted = new LinkedHashMap<>();
        Map<String, Integer> imported = new LinkedHashMap<>();
        Map<String, Integer> exported = new LinkedHashMap<>();
        Pos exchangeInput, exchangeOutput;
        Map<String, Integer> exportReserves = new LinkedHashMap<>();
        List<String> history = new ArrayList<>();
    }
    private static final class Resident {
        String id;
        long agentSequence;
        int agentCount;
        String decisionSource = "BASELINE", actionResult = "NONE";
        double x, y, z, hunger, thirst, fatigue;
        double health = 100;
        String task = "IDLE";
        Pos target, destination;
        int work, stalled;
        Map<String, Integer> cargo = new LinkedHashMap<>();
        Map<String, Integer> tools = new LinkedHashMap<>();
        String recipe, material;
        String haul;
        String careTarget;
        LiveResourceMemory.State resourceMemory;
        AgentExperience.State agentExperience;
        PersonalLearning.State personalLearning;
        AgentSpatialMemory.State spatialMemory;
        AgentPerception.WitnessMemory witnessMemory;
        EnvironmentalBurden.State environmentalBurden = EnvironmentalBurden.State.clear();
        String lastDecision = "Arrived without an assigned profession";
    }
    private record AgentBlock(Pos position, String block) { }
    private record Incident(String victim, String attacker, Pos position, long tick, boolean lethal, List<String> witnesses) { }
    private static final class MechanicalPlan {
        Pos machine, shaft, water;
        String axis;
        boolean machinePaid, shaftPaid;
        static MechanicalPlan of(LiveMechanicalDevelopment.Proposal proposal) {
            MechanicalPlan plan = new MechanicalPlan();
            plan.machine = Pos.of(proposal.machine()); plan.shaft = Pos.of(proposal.shaft()); plan.water = Pos.of(proposal.water());
            plan.axis = proposal.axis().name();
            return plan;
        }
        LiveMechanicalDevelopment.Proposal proposal() {
            return new LiveMechanicalDevelopment.Proposal(machine.block(), shaft.block(), water.block(), Direction.Axis.valueOf(axis));
        }
    }
    private static final class Relocation {
        Pos target, workbench;
        String phase = "PREPARE";
        List<Pos> shelterBlocks = new ArrayList<>();
        List<BuildCell> developmentPlan = new ArrayList<>();
        List<Pos> farmPlots = new ArrayList<>();
    }
}
