package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentWorkRegistry;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
import dev.genesis.core.agent.SelectionDiagnostic;
import dev.genesis.core.agent.WorldAgentProtocol;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * One bounded, opt-in local inference worker. Minecraft state is only touched by tick()
 * on the server thread; the worker receives an immutable, locally sensed observation.
 * Cancellation revokes publication immediately. The separate exited flag proves that
 * resident computation has actually left its finally block, unlike Future.isDone().
 */
public final class LiveLocalAgentRuntime implements AutoCloseable {
    public static final String ID_PREFIX = "local-v1:";
    public static final String MODEL_RESOURCE = "/data/genesis/agent/local-policy-v1.txt";
    public static final String V2_MODEL_RESOURCE = "/data/genesis/agent/local-policy-v2.txt";
    public static final String V3_MODEL_RESOURCE = "/data/genesis/agent/local-policy-v3.txt";
    public static final String V4_MODEL_RESOURCE = "/data/genesis/agent/local-policy-v4.txt";
    public static final String V5_MODEL_RESOURCE = "/data/genesis/agent/local-policy-v5.txt";
    static final int MAX_ARTIFACT_BYTES = AgentPolicy.MAX_MODEL_BYTES;
    static final long DECISION_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final AtomicInteger THREAD_IDS = new AtomicInteger();

    @FunctionalInterface interface Inference { CandidatePolicy.Decision decide(WorldAgentProtocol.Observation observation); }
    @FunctionalInterface interface PersonalInference {
        PersonalPolicyAdapter.Selection select(WorldAgentProtocol.Observation observation, PersonalLearning.State state);
    }
    @FunctionalInterface interface Learning {
        PersonalLearning.Update propose(PersonalLearning.State state, AgentExperience.State ownMemory);
    }
    private enum Work { SELECT, LEARN }
    private static final int MAX_LEARNING_EVENTS = 32;

    private final LiveSettlement settlement;
    private final AgentPolicy model;
    private final Inference inference;
    private final PersonalInference personalInference;
    private final Learning learning;
    private final LongSupplier clock;
    private final ThreadPoolExecutor worker;
    private PersonalPolicyAdapter personalAdapter;
    private final ArrayDeque<JsonObject> learningEvents = new ArrayDeque<>();
    private Job inFlight;
    private int cursor;
    private long lastDispatchWorldTick = Long.MIN_VALUE;
    private long dispatched, exited, accepted, rejected, cancelled;
    private long generation;
    private long personalSelections, personalAccepted, learningJobs, learningApplied, learningSkipped, learningStale, learningEventSequence;
    private String lastDecisionMode = "NONE";
    private boolean learningModeObserved;
    private String fault = "", lastResult = "No inference requested", lastResident = "", lastAction = "";
    private boolean closed;
    private boolean recordableInference;
    private LiveAgentDecisionRecorder decisionRecorder;

    public LiveLocalAgentRuntime(LiveSettlement settlement, CandidatePolicy model) {
        this(settlement, model, model::decide, System::nanoTime);
        recordableInference = true;
    }

    public LiveLocalAgentRuntime(LiveSettlement settlement, AgentPolicy model) {
        this(settlement, model, model::decide, System::nanoTime);
        recordableInference = true;
    }

    /** Explicit inference injection is only used by native lifecycle tests, never by a command. */
    LiveLocalAgentRuntime(LiveSettlement settlement, AgentPolicy model, Inference inference, LongSupplier clock) {
        this(settlement, model, inference, null, PersonalLearning::propose, clock);
    }

    /** Test-only hooks exercise real interruption of selection AND learning on the same worker. */
    LiveLocalAgentRuntime(LiveSettlement settlement, AgentPolicy model, PersonalInference selection, Learning learning, LongSupplier clock) {
        this(settlement, model, model::decide, Objects.requireNonNull(selection), learning, clock);
    }

    private LiveLocalAgentRuntime(LiveSettlement settlement, AgentPolicy model, Inference inference,
                                  PersonalInference personalInference, Learning learning, LongSupplier clock) {
        this.settlement = Objects.requireNonNull(settlement);
        this.model = Objects.requireNonNull(model);
        this.inference = Objects.requireNonNull(inference);
        this.personalInference = personalInference;
        this.learning = Objects.requireNonNull(learning);
        this.clock = Objects.requireNonNull(clock);
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), task -> {
            Thread thread = new Thread(task, "genesis-local-agent-" + THREAD_IDS.incrementAndGet());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    /** Explicit v1 entry point retained for callers and fixtures which require the original model family. */
    public static CandidatePolicy bundledModel() throws IOException {
        AgentPolicy policy = readBundled(1, null, false);
        if (!(policy instanceof CandidatePolicy first)) throw new IOException("Version1 resource contained a different model family");
        return first;
    }

    /** New explicit selection prefers v2 only once a separately trained artifact is packaged. Invalid v2 never falls back. */
    public static AgentPolicy preferredBundledModel() throws IOException {
        AgentPolicy second = readBundled(2, null, true);
        return second == null ? readBundled(1, null, false) : second;
    }

    /** Reopening always selects the saved family AND exact weights, regardless of the newest packaged artifact. */
    public static AgentPolicy bundledModelForIdentity(String savedIdentity) throws IOException {
        if (savedIdentity == null || !savedIdentity.matches("local-v[12345]:[0-9a-f]{64}"))
            throw new IOException("Unsupported saved local model version or malformed identity; controller preserved");
        return readBundled(savedIdentity.charAt(7) - '0', savedIdentity, false);
    }

    /** Reserve the local version namespace, including unsupported future versions, so no guard silently falls through. */
    public static boolean isLocalControllerId(String identity) { return identity != null && identity.startsWith("local-v"); }

    /** New families remain explicit opt-ins; this does not change the saved-identity loader or default. */
    public static AgentPolicy bundledModelVersion(int version) throws IOException { return readBundled(version, null, false); }

    private static AgentPolicy readBundled(int version, String expectedIdentity, boolean allowMissing) throws IOException {
        String path = switch (version) {
            case 1 -> MODEL_RESOURCE;
            case 2 -> V2_MODEL_RESOURCE;
            case 3 -> V3_MODEL_RESOURCE;
            case 4 -> V4_MODEL_RESOURCE;
            case 5 -> V5_MODEL_RESOURCE;
            default -> throw new IOException("Unsupported bundled model version");
        };
        try (InputStream stream = LiveLocalAgentRuntime.class.getResourceAsStream(path)) {
            if (stream == null) {
                if (allowMissing) return null;
                throw new IOException("Bundled local-v" + version + " model is missing; select a verified build");
            }
            AgentPolicy policy = readModel(stream, expectedIdentity);
            if (policy.version() != version) throw new IOException("Bundled local-v" + version + " contains the wrong model family");
            return policy;
        }
    }

    static AgentPolicy readModel(InputStream stream, String expectedIdentity) throws IOException {
        byte[] bytes = stream.readNBytes(MAX_ARTIFACT_BYTES + 1);
        if (bytes.length == 0 || bytes.length > MAX_ARTIFACT_BYTES)
            throw new IOException("Local model artifact is empty or exceeds its size limit");
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            AgentPolicy policy = AgentPolicy.decode(text);
            if (expectedIdentity != null && !identity(policy).equals(expectedIdentity))
                throw new IOException("Saved local model hash differs from the bundled weights; controller preserved");
            return policy;
        } catch (CharacterCodingException | IllegalArgumentException invalid) {
            throw new IOException("Local model artifact failed validation: " + bounded(invalid.getMessage()), invalid);
        }
    }

    public static String identity(CandidatePolicy model) { return identity((AgentPolicy) model); }
    public static String identity(AgentPolicy model) {
        Objects.requireNonNull(model);
        if (model.version() < 1 || model.version() > 5) throw new IllegalArgumentException("Unsupported local model version");
        return "local-v" + model.version() + ":" + model.sha256();
    }
    public String identity() { return identity(model); }
    /** Immutable, already-bound base; wrappers cannot claim the exact executable feature contract. */
    public AgentPolicy verifiedBasePolicy() {
        if (!(model instanceof CandidatePolicy) && !(model instanceof dev.genesis.core.agent.CandidatePolicyV2)
                && !(model instanceof dev.genesis.core.agent.CandidatePolicyV3)
                && !(model instanceof dev.genesis.core.agent.CandidatePolicyV4)
                && !(model instanceof dev.genesis.core.agent.CandidatePolicyV5))
            throw new IllegalStateException("Runtime base is not a concrete verified policy");
        return model;
    }

    /** Explicit paused operator change, including a no-op, is always a computation generation barrier. */
    public void configurePersonalLearning(boolean enabled) throws IOException {
        if (!settlement.world().getServer().isOnThread()) throw new IllegalStateException("Learning configuration requires server thread");
        if (closed || !settlement.agentPaused() || !"AGENT".equals(settlement.controller()) || !identity().equals(settlement.controllerId()))
            throw new IllegalStateException("Learning configuration requires the attached current controller and paused colony");
        AgentPolicy verified = verifiedBasePolicy();
        if (enabled && verified instanceof dev.genesis.core.agent.CandidatePolicyV5)
            throw new IllegalArgumentException("V5 private learning is not supported; retained personal state must remain unchanged");
        suspend();
        if (!computationExited()) throw new IllegalStateException("Computation stop requested; actual exit is not yet confirmed. Retry after exit.");
        settlement.configurePersonalLearning(enabled, verified);
        learningModeObserved = settlement.personalLearningEnabled();
        lastResult = "Private outcome calibration " + (learningModeObserved ? "enabled" : "disabled") + "; retained weights preserved";
    }
    public boolean closed() { return closed; }
    /** Replacing an executor is forbidden until its resident computation has really exited. */
    public boolean computationExited() { return inFlight == null || inFlight.state.get() == Job.EXITED; }
    public boolean workerTerminated() { return worker.isTerminated(); }

    public void startDecisionRecording(Path existingParent, String name, String owner) throws IOException {
        if (!settlement.world().getServer().isOnThread()) throw new IllegalStateException("Recording requires server thread");
        if (closed || !settlement.agentPaused() || !identity().equals(settlement.controllerId()) || !recordableInference)
            throw new IllegalStateException("Recording requires a paused attached concrete model, without injected inference");
        if (!settlement.agentResidentIds().contains(owner)) throw new IllegalArgumentException("Recording owner is not a living agent resident");
        if (decisionRecorder != null && decisionRecorder.active()) throw new IllegalStateException("Stop the existing decision recording first");
        suspend();
        if (!computationExited()) throw new IllegalStateException("Recording waits for actual previous computation exit");
        decisionRecorder = LiveAgentDecisionRecorder.start(existingParent, name, owner, verifiedBasePolicy());
    }

    public void stopDecisionRecording() {
        if (!settlement.agentPaused()) throw new IllegalStateException("Pause the colony before stopping its decision recording");
        suspend();
        if (!computationExited()) throw new IllegalStateException("Computation stop requested; actual exit is not yet confirmed");
        if (decisionRecorder != null) decisionRecorder.finish("STOPPED_BY_OPERATOR");
    }

    public JsonObject decisionRecordingStatus() {
        JsonObject result = decisionRecorder == null ? new JsonObject() : decisionRecorder.status();
        if (decisionRecorder == null) result.addProperty("active", false);
        else result.addProperty("directory", decisionRecorder.directory().toString());
        return result;
    }

    public void tick() throws IOException {
        if (!settlement.world().getServer().isOnThread()) throw new IllegalStateException("Local agent tick requires server thread");
        if (closed) { reapCancelled(); return; }
        learningModeObserved = settlement.personalLearningEnabled();
        boolean available = settlement.world().getTickManager().shouldTick()
                && settlement.agentDispatchAvailable() && identity().equals(settlement.controllerId());
        if (inFlight != null) {
            Job job = inFlight;
            if (!available || !job.ticket.active() || !samePersonalState(job)) cancel(job);
            if (job.state.get() != Job.EXITED && clock.getAsLong() - job.startedAt >= DECISION_TIMEOUT_NANOS)
                throw stopWithFailure(job.work + " exceeded its two-second deadline; stop requested, exit "
                        + (job.state.get() == Job.EXITED ? "confirmed" : "not yet confirmed"));
            if (job.state.get() != Job.EXITED) return;
            diagnosticExit(job);
            inFlight = null;
            exited++;
            if (job.cancelled || !available || !job.ticket.active() || !samePersonalState(job)) {
                cancel(job);
                lastResult = "Cancelled; task exit confirmed";
                diagnosticResolve(job, LiveAgentDecisionRecorder.Resolution.CANCELLED, false, "PUBLICATION_REVOKED");
            } else if (job.finishedAt - job.startedAt >= DECISION_TIMEOUT_NANOS) {
                cancel(job);
                diagnosticResolve(job, LiveAgentDecisionRecorder.Resolution.FAILED, false, "DEADLINE_EXCEEDED");
                throw stopWithFailure(job.work + " finished after its two-second deadline; late result discarded");
            } else if (job.failure != null) {
                cancel(job);
                diagnosticResolve(job, LiveAgentDecisionRecorder.Resolution.FAILED, false, "WORKER_FAILED");
                throw stopWithFailure(job.work + " failed: " + bounded(job.failure.getClass().getSimpleName() + ": " + job.failure.getMessage()));
            } else if (!validOutput(job)) {
                cancel(job);
                diagnosticResolve(job, LiveAgentDecisionRecorder.Resolution.FAILED, false, "INVALID_OUTPUT");
                throw stopWithFailure(job.work + " returned no result or a different owner/base/receipt");
            } else if (job.ticket.complete()) {
                // Death/pause/freshness and resource permissions are checked again by the world executor.
                try { publish(job); }
                catch (IOException | RuntimeException uncertain) {
                    diagnosticResolve(job, LiveAgentDecisionRecorder.Resolution.FAILED, true, "PUBLICATION_RESULT_UNCERTAIN");
                    throw uncertain;
                }
            } else {
                diagnosticResolve(job, LiveAgentDecisionRecorder.Resolution.REVOKED, false, "TICKET_REVOKED");
            }
        }
        if (!available) return;
        long worldTick = settlement.world().getTime();
        if (lastDispatchWorldTick != Long.MIN_VALUE && worldTick >= lastDispatchWorldTick
                && worldTick - lastDispatchWorldTick < 5) return;
        var residents = settlement.agentResidentIds();
        if (residents.isEmpty()) return;
        for (int inspected = 0; inspected < residents.size(); inspected++) {
            String resident = residents.get(Math.floorMod(cursor++, residents.size()));
            if (!settlement.agentIdle(resident)) continue;
            LiveResident body = settlement.residents().stream().filter(entity -> entity.residentId().equals(resident)).findFirst().orElse(null);
            if (body == null) continue;
            PersonalLearning.State personal = null;
            Work work = Work.SELECT;
            if (learningModeObserved) {
                personal = settlement.personalLearningState(resident).orElse(null);
                requirePersonalState(resident, personal);
                if (personal.pending() != null) work = Work.LEARN;
            }
            // Learning needs only immutable own experience/body, never a second resource scan.
            var targets = work == Work.LEARN ? List.<WorldAgentProtocol.Position>of() : modelSensorTargets(body.getBlockPos());
            var observation = model.version() == 5 ? settlement.observeAgentV5(resident, targets)
                    : settlement.observeAgent(resident, targets);
            // Observe is authoritative; a future task vocabulary must not accidentally replace paid work.
            if (!observation.activeTask().isEmpty() && !"IDLE".equals(observation.activeTask())) continue;
            // A temporarily idle-but-unfinished episode must not consume every resident's sensing budget.
            if (work == Work.LEARN && !terminalSample(personal, observation.memory())) return;
            Job job = new Job(observation, personal, work, clock.getAsLong());
            job.ticket = settlement.trackAgentWork(resident, job::cancel);
            if (!job.ticket.active()) { job.cancel(); return; }
            if (job.recorder != null && job.recorder.wants(resident)) {
                job.recorded = job.recorder.dispatch(job.diagnosticId, job.generation,
                        LiveAgentDecisionRecorder.Work.valueOf(work.name()), observation, personal, job.ticket.active());
                if (job.recorded && work == Work.SELECT) job.capture = new SelectionDiagnostic.Capture();
            }
            inFlight = job;
            lastDispatchWorldTick = worldTick;
            dispatched++;
            if (work == Work.LEARN) learningJobs++;
            else if (personal != null) personalSelections++;
            if (personal != null) recordLearning(job, "DISPATCHED", "");
            try {
                // Optional diagnostic disk I/O is not inference time. Queue and worker time remain bounded.
                job.startedAt = clock.getAsLong();
                job.future = worker.submit(job);
                // Stop may have arrived between registration and publication of the Future.
                if (job.cancelled) job.future.cancel(true);
            } catch (RuntimeException rejection) {
                cancel(job);
                throw stopWithFailure("Local executor rejected bounded work");
            }
            return;
        }
    }

    private void requirePersonalState(String resident, PersonalLearning.State state) throws IOException {
        if (personalAdapter == null) {
            try { personalAdapter = new PersonalPolicyAdapter(model); }
            catch (IllegalArgumentException invalid) { throw stopWithFailure("Enabled learning needs a concrete verified base policy; state preserved"); }
        }
        if (state == null || !resident.equals(state.ownerId()) || state.status() == PersonalLearning.Status.DEAD
                || !PersonalLearning.compatible(state.contract()) || !personalAdapter.contract().equals(state.contract()))
            throw stopWithFailure("Incompatible or missing personal state for " + resident + "; preserved without reset or fallback");
    }

    /** Server-thread check only; no worker reads mutable settlement state. */
    private boolean samePersonalState(Job job) {
        if (job.generation != generation) return false;
        if (job.personal == null) return !learningModeObserved;
        if (!learningModeObserved) return false;
        return settlement.personalLearningState(job.observation.residentId()).filter(job.personal::equals).isPresent();
    }

    private boolean terminalSample(PersonalLearning.State state, AgentExperience.State memory) throws IOException {
        if (!state.ownerId().equals(memory.ownerId())) throw stopWithFailure("Personal outcome belongs to another owner");
        long sequence = state.pending().receipt().sequence();
        for (var episode : memory.episodes()) if (episode.sequence() == sequence) return episode.after() != null;
        throw stopWithFailure("Exact pending personal outcome is missing; receipt preserved without inventing experience");
    }

    private boolean validOutput(Job job) {
        if (job.work == Work.LEARN) return job.update != null && job.personal.ownerId().equals(job.update.ownerId())
                && job.personal.contract().equals(job.update.contract()) && job.personal.revision() == job.update.expectedRevision()
                && job.personal.pending().receipt().sequence() == job.update.sequence()
                && job.personal.pending().receipt().sha256().equals(job.update.receiptHash());
        if (job.result == null || !model.sha256().equals(job.result.modelHash())) return false;
        if (job.personal == null) return job.receipt == null;
        return job.receipt != null && job.personal.ownerId().equals(job.receipt.ownerId())
                && job.personal.contract().equals(job.receipt.contract()) && job.personal.revision() == job.receipt.expectedRevision()
                && job.result.intent().sequence() == job.receipt.sequence();
    }

    private void publish(Job job) throws IOException {
        String resident = job.observation.residentId();
        if (job.work == Work.LEARN) {
            var result = settlement.applyPersonalLearningUpdate(resident, job.update);
            if (result == PersonalLearning.ApplyStatus.APPLIED) {
                if (job.update.disposition() == PersonalLearning.Disposition.LEARNED) learningApplied++;
                else learningSkipped++;
            } else if (result == PersonalLearning.ApplyStatus.STALE) learningStale++;
            lastResult = "Learning " + result + ": " + job.update.disposition();
            recordLearning(job, result.name(), job.update.disposition().name(), settlement.personalLearningState(resident).orElse(null));
            diagnosticResolve(job, result == PersonalLearning.ApplyStatus.DEAD ? LiveAgentDecisionRecorder.Resolution.REVOKED
                    : LiveAgentDecisionRecorder.Resolution.valueOf(result.name()), true, "LEARNING_PUBLICATION");
            return;
        }
        lastResident = resident;
        var result = job.personal == null ? settlement.submitAgent(lastResident, job.result.intent())
                : settlement.submitPersonalAgent(lastResident, job.result.intent(), job.receipt);
        lastAction = job.result.intent().kind().name(); lastDecisionMode = job.personal == null ? "BASE" : "PERSONAL";
        if (result.accepted()) { accepted++; if (job.personal != null) personalAccepted++; } else rejected++;
        lastResult = (result.accepted() ? "Accepted: " : "Rejected: ") + result.reason();
        if (job.personal != null) recordLearning(job, result.accepted() ? "ACCEPTED" : "REJECTED", result.reason(), settlement.personalLearningState(resident).orElse(null));
        diagnosticResolve(job, result.accepted() ? LiveAgentDecisionRecorder.Resolution.ACCEPTED
                : LiveAgentDecisionRecorder.Resolution.REJECTED, true, result.reason());
    }

    private void reapCancelled() {
        if (inFlight != null && inFlight.state.get() == Job.EXITED) {
            diagnosticExit(inFlight);
            diagnosticResolve(inFlight, LiveAgentDecisionRecorder.Resolution.CANCELLED, false, "CANCELLED_AT_LIFECYCLE_BARRIER");
            exited++; inFlight = null;
        }
    }

    private void diagnosticExit(Job job) {
        if (!job.recorded || job.diagnosticExited) return;
        if (job.state.get() != Job.EXITED) throw new IllegalStateException("Diagnostic read before actual exit");
        job.diagnosticExited = true;
        job.recorder.exited(job.diagnosticId, settlement.agentTick(), job.cancelled, job.ticket.active(),
                job.failure == null ? "" : job.failure.getClass().getName(),
                job.capture == null ? null : job.capture.snapshot(), job.update);
    }

    private void diagnosticResolve(Job job, LiveAgentDecisionRecorder.Resolution result, boolean won, String reason) {
        if (!job.recorded || job.diagnosticResolved) return;
        job.diagnosticResolved = true;
        job.recorder.resolved(job.diagnosticId, settlement.agentTick(), result, won, reason,
                settlement.personalLearningState(job.observation.residentId()).orElse(null));
    }

    private CandidatePolicy.Decision capturedDecision(WorldAgentProtocol.Observation view, SelectionDiagnostic.Capture capture) {
        if (model instanceof CandidatePolicy first) return first.decide(view, capture);
        if (model instanceof dev.genesis.core.agent.CandidatePolicyV2 second) return second.decide(view, capture);
        if (model instanceof dev.genesis.core.agent.CandidatePolicyV3 third) return third.decide(view, capture);
        if (model instanceof dev.genesis.core.agent.CandidatePolicyV4 fourth) return fourth.decide(view, capture);
        if (model instanceof dev.genesis.core.agent.CandidatePolicyV5 fifth) return fifth.decide(view, capture);
        throw new IllegalStateException("No concrete scoring loop available for diagnostic capture");
    }

    /** Fixed geometry, independent of resource locations: floor/feet/head for nearby navigation and four rays. */
    private List<WorldAgentProtocol.Position> modelSensorTargets(BlockPos origin) {
        if (model.version() == 3 || model.version() == 4 || model.version() == 5) return dev.genesis.core.agent.AgentSensorV3.targets(
                new WorldAgentProtocol.Position(origin.getX(), origin.getY(), origin.getZ()));
        return sensorTargets(origin);
    }

    static List<WorldAgentProtocol.Position> sensorTargets(BlockPos origin) {
        List<WorldAgentProtocol.Position> positions = new ArrayList<>(64);
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) for (int y = -1; y <= 1; y++)
            sensorPosition(positions, origin.add(x, y, z));
        for (int radius = 2; radius <= 4; radius++) for (int y = -1; y <= 1; y++) {
            sensorPosition(positions, origin.add(radius, y, 0)); sensorPosition(positions, origin.add(-radius, y, 0));
            sensorPosition(positions, origin.add(0, y, radius)); sensorPosition(positions, origin.add(0, y, -radius));
        }
        sensorPosition(positions, origin.up(2));
        return List.copyOf(positions);
    }

    private static void sensorPosition(List<WorldAgentProtocol.Position> positions, BlockPos block) {
        // The observer independently checks this world's actual build height, border, loading and visibility.
        if (block.getX() >= -30_000_000 && block.getX() < 30_000_000 && block.getZ() >= -30_000_000
                && block.getZ() < 30_000_000 && block.getY() >= -2048 && block.getY() <= 2047)
            positions.add(new WorldAgentProtocol.Position(block.getX(), block.getY(), block.getZ()));
    }

    private void cancel(Job job) {
        if (!job.cancellationCounted) {
            if (job.recorded && !job.diagnosticResolved)
                job.recorder.cancelRequested(job.diagnosticId, settlement.agentTick(), job.ticket.active(), "STOP_REQUESTED");
            cancelled++; job.cancellationCounted = true;
            if (job.personal != null) recordLearning(job, "CANCELLED", "Computation publication revoked; durable sample preserved");
        }
        job.cancel();
    }

    private void recordLearning(Job job, String event, String reason) { recordLearning(job, event, reason, null); }

    /** Server-thread bounded audit only. No full observations, feature vectors or private bodies are copied here. */
    private void recordLearning(Job job, String event, String reason, PersonalLearning.State after) {
        JsonObject entry = new JsonObject();
        entry.addProperty("serial", ++learningEventSequence); entry.addProperty("event", event); entry.addProperty("work", job.work.name());
        entry.addProperty("generation", job.generation);
        entry.addProperty("residentId", job.personal.ownerId()); entry.addProperty("baseModelIdentity", identity());
        entry.addProperty("sourceRevision", job.personal.revision()); entry.addProperty("sourceStateHash", job.personalHash);
        entry.addProperty("sequence", job.work == Work.LEARN ? job.personal.pending().receipt().sequence() : job.observation.nextSequence());
        entry.addProperty("receiptHash", job.receipt != null ? job.receipt.sha256()
                : job.personal.pending() == null ? "" : job.personal.pending().receipt().sha256());
        entry.addProperty("updateHash", job.update == null ? "" : job.update.sha256());
        entry.addProperty("disposition", job.update == null ? "" : job.update.disposition().name());
        entry.addProperty("reason", bounded(reason));
        if (job.result != null) {
            entry.addProperty("action", job.result.intent().kind().name()); entry.addProperty("adaptedScore", job.result.score());
            entry.addProperty("candidateCount", job.result.candidateCount());
            if (job.receipt != null) entry.addProperty("baseScore", job.receipt.baseScore());
        }
        if (after != null) { entry.addProperty("resultRevision", after.revision()); entry.addProperty("resultStateHash", after.sha256()); }
        if (learningEvents.size() == MAX_LEARNING_EVENTS) learningEvents.removeFirst();
        learningEvents.addLast(entry);
    }

    /** Separate from base Decision: adapted scores always retain their personal-state provenance. */
    public JsonObject learningDiagnostics() {
        JsonObject result = new JsonObject();
        result.addProperty("modeAtLastTick", learningModeObserved ? "PRIVATE_OUTCOME_V1" : "OFF");
        result.addProperty("lastDecisionMode", lastDecisionMode);
        result.addProperty("personalSelections", personalSelections); result.addProperty("personalAccepted", personalAccepted);
        result.addProperty("learningJobs", learningJobs); result.addProperty("learningApplied", learningApplied);
        result.addProperty("learningSkipped", learningSkipped); result.addProperty("learningStale", learningStale);
        result.addProperty("eventSequence", learningEventSequence); result.addProperty("eventLimit", MAX_LEARNING_EVENTS);
        result.addProperty("droppedEvents", learningEventSequence - learningEvents.size());
        result.addProperty("ruleHash", personalAdapter == null ? "" : personalAdapter.contract().ruleHash());
        result.addProperty("featureContract", personalAdapter == null ? "" : personalAdapter.contract().featureHash());
        var events = new com.google.gson.JsonArray();
        for (var event : learningEvents) events.add(event.deepCopy());
        result.add("events", events); return result;
    }

    private IOException stopWithFailure(String reason) {
        fault = bounded(reason); close(); return new IOException(fault);
    }

    /** Revoke computation at a native save/pause boundary without cancelling accepted physical work. */
    public void suspend() {
        if (!settlement.world().getServer().isOnThread()) throw new IllegalStateException("Local agent suspension requires server thread");
        if (!closed) generation++;
        if (inFlight != null) cancel(inFlight);
        reapCancelled();
        if (!closed) lastResult = "Computation suspended at native save/pause boundary; physical action retained";
    }

    @Override public void close() {
        if (!closed) generation++;
        closed = true;
        if (inFlight != null) cancel(inFlight);
        // No awaitTermination/join/get on the server thread. An uncooperative task retains this owner.
        worker.shutdownNow();
        reapCancelled();
        if (decisionRecorder != null) decisionRecorder.finish(inFlight == null ? "RUNTIME_CLOSED" : "RUNTIME_CLOSED_EXIT_UNCONFIRMED");
    }

    public JsonObject diagnostics() {
        JsonObject result = new JsonObject();
        result.addProperty("modelIdentity", identity());
        result.addProperty("modelVersion", model.version());
        result.addProperty("algorithmSemantics", model.semantics());
        result.addProperty("sensorContract", model.sensorContract());
        result.addProperty("closed", closed); result.addProperty("fault", fault);
        result.addProperty("generation", generation);
        result.addProperty("inFlightResident", inFlight == null ? "" : inFlight.observation.residentId());
        result.addProperty("inFlightWork", inFlight == null ? "" : inFlight.work.name());
        result.addProperty("computationExited", computationExited());
        result.addProperty("workerTerminated", workerTerminated());
        result.addProperty("dispatched", dispatched); result.addProperty("exited", exited);
        result.addProperty("accepted", accepted); result.addProperty("rejected", rejected);
        result.addProperty("cancelled", cancelled); result.addProperty("lastResident", lastResident);
        result.addProperty("lastAction", lastAction); result.addProperty("lastResult", lastResult);
        result.addProperty("queueSize", worker.getQueue().size());
        result.add("decisionRecording", decisionRecordingStatus());
        result.add("personalLearning", learningDiagnostics());
        return result;
    }

    public String status() {
        return identity() + "; " + (closed ? computationExited() && workerTerminated() ? "stopped" : "stop requested" : "attached") + "; accepted=" + accepted
                + ", rejected=" + rejected + ", dispatched=" + dispatched + "; taskExit=" + computationExited()
                + "; workerTerminated=" + workerTerminated()
                + "; " + (fault.isEmpty() ? lastResult : fault);
    }

    private static String bounded(String value) {
        if (value == null) return "unknown error";
        value = value.replaceAll("\\p{Cntrl}", " ");
        return value.substring(0, Math.min(value.length(), 240));
    }

    private final class Job implements Runnable {
        private static final int NEW = 0, RUNNING = 1, EXITED = 2;
        private final AtomicInteger state = new AtomicInteger(NEW);
        private final WorldAgentProtocol.Observation observation;
        private final PersonalLearning.State personal;
        private final PersonalPolicyAdapter adapter;
        private final String personalHash;
        private final Work work;
        private final long generation;
        private long startedAt;
        private volatile long finishedAt;
        private volatile boolean cancelled;
        private volatile Future<?> future;
        private volatile CandidatePolicy.Decision result;
        private volatile PersonalLearning.Receipt receipt;
        private volatile PersonalLearning.Update update;
        private volatile Throwable failure;
        private AgentWorkRegistry.Ticket ticket;
        private boolean cancellationCounted;
        private final LiveAgentDecisionRecorder recorder;
        private final long diagnosticId;
        private boolean recorded, diagnosticExited, diagnosticResolved;
        private SelectionDiagnostic.Capture capture;

        private Job(WorldAgentProtocol.Observation observation, PersonalLearning.State personal, Work work, long startedAt) {
            this.observation = observation; this.personal = personal; this.work = work; this.startedAt = startedAt;
            generation = LiveLocalAgentRuntime.this.generation;
            adapter = personalAdapter; personalHash = personal == null ? "" : personal.sha256();
            recorder = decisionRecorder; diagnosticId = dispatched + 1;
        }
        private void cancel() {
            cancelled = true;
            // Retire publication permission even if stop came from world freeze/runtime shutdown
            // rather than LiveSettlement.suspendAll(). This never publishes a world action.
            AgentWorkRegistry.Ticket currentTicket = ticket;
            if (currentTicket != null) currentTicket.complete();
            // If NEW wins, no inference can start, even when cancellation preceded Future publication.
            state.compareAndSet(NEW, EXITED);
            Future<?> current = future;
            if (current != null) current.cancel(true);
        }
        @Override public void run() {
            if (!state.compareAndSet(NEW, RUNNING)) return;
            try {
                if (!cancelled && !Thread.currentThread().isInterrupted()) {
                    if (work == Work.LEARN) update = learning.propose(personal, observation.memory());
                    else if (personal != null) {
                        var selection = personalInference == null ? adapter.select(observation, personal, capture) : personalInference.select(observation, personal);
                        result = selection.decision(); receipt = selection.receipt();
                    } else result = capture == null ? inference.decide(observation) : capturedDecision(observation, capture);
                }
            } catch (CancellationException interrupted) {
                cancelled = true;
            } catch (Throwable exception) {
                failure = exception;
            } finally {
                finishedAt = clock.getAsLong();
                state.set(EXITED);
            }
        }
    }
}
