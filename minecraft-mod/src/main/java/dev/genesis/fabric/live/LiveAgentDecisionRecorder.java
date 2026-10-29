package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.SelectionDiagnostic;
import dev.genesis.core.agent.WorldAgentProtocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Explicit one-owner diagnostic. No world queries, worker I/O, threads, model calls, or implicit opt-in. */
public final class LiveAgentDecisionRecorder implements AutoCloseable {
    public static final int MAX_SELECTS = 128, MAX_JOBS = 256, MAX_EVENTS = 1024;
    public static final int MAX_BYTES = 8 * 1024 * 1024, MAX_EVENT_BYTES = 256 * 1024;
    private static final int SUMMARY_RESERVE = 16 * 1024;
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    public enum Work { SELECT, LEARN }
    public enum Resolution { ACCEPTED, REJECTED, APPLIED, ALREADY_APPLIED, STALE, CANCELLED, FAILED, REVOKED, NOT_PUBLISHED }
    record Limits(int selects, int bytes, int eventBytes) {
        Limits {
            if (selects < 1 || selects > MAX_SELECTS || bytes < 64 * 1024 || bytes > MAX_BYTES
                    || eventBytes < 256 || eventBytes > MAX_EVENT_BYTES) throw new IllegalArgumentException("Invalid recorder limits");
        }
    }
    private static final class Job {
        final long id, generation, sequence, sourceRevision;
        final Work work;
        final String sourceStateHash;
        String authorityToken; // In-memory guard only. Never serialized or exposed in status.
        boolean cancelled, exited, resolved;
        Job(long id, long generation, Work work, WorldAgentProtocol.Observation view, PersonalLearning.State own) {
            this.id = id; this.generation = generation; this.work = work;
            sequence = work == Work.LEARN ? own.pending().receipt().sequence() : view.nextSequence();
            sourceStateHash = own == null ? "" : own.sha256(); sourceRevision = own == null ? -1 : own.revision(); authorityToken = view.token();
        }
    }
    private final Thread ownerThread = Thread.currentThread();
    private final Path directory;
    private final String residentId, modelHash;
    private final Limits limits;
    private final FileChannel events;
    private final Map<Long, Job> jobs = new LinkedHashMap<>();
    private long bytes;
    private int selects, eventCount;
    private boolean active = true, summaryPersisted;
    private String finishReason = "", failureCode = "";
    private volatile boolean foreignThreadAttempt;

    /** Parent directory must already exist; this method atomically refuses an existing run name. */
    public static LiveAgentDecisionRecorder start(Path parent, String name, String residentId, AgentPolicy base) throws IOException {
        return start(parent, name, residentId, base, new Limits(MAX_SELECTS, MAX_BYTES, MAX_EVENT_BYTES));
    }

    static LiveAgentDecisionRecorder start(Path parent, String name, String residentId, AgentPolicy base, Limits limits) throws IOException {
        Objects.requireNonNull(parent); Objects.requireNonNull(base); Objects.requireNonNull(limits);
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                || residentId == null || !residentId.matches("[A-Za-z0-9_.:-]{1,64}"))
            throw new IllegalArgumentException("Invalid diagnostic run or owner");
        Path absolute = parent.toAbsolutePath().normalize();
        if (!Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(absolute)
                || !absolute.toRealPath().equals(absolute)) throw new IOException("Diagnostic parent must be a real existing directory");
        byte[] encoded = base.encode().getBytes(StandardCharsets.UTF_8);
        if (encoded.length > AgentPolicy.MAX_MODEL_BYTES || !digest(encoded).equals(base.sha256()))
            throw new IllegalArgumentException("Base canonical artifact does not match its identity");
        Path directory = Files.createDirectory(absolute.resolve(name));
        LiveAgentDecisionRecorder recorder = new LiveAgentDecisionRecorder(directory, residentId, base.sha256(), limits);
        try {
            var metadata = new JsonObject(); metadata.addProperty("formatVersion", 1);
            metadata.addProperty("kind", "Opt-in actual single-owner decision provenance; not a behavioural experiment or world save");
            metadata.addProperty("startedUtc", Instant.now().toString()); metadata.addProperty("residentId", residentId);
            metadata.addProperty("modelVersion", base.version()); metadata.addProperty("modelHash", base.sha256());
            metadata.addProperty("semantics", base.semantics()); metadata.addProperty("sensorContract", base.sensorContract());
            metadata.add("limits", JSON.toJsonTree(limits)); metadata.addProperty("maximumJobs", MAX_JOBS);
            metadata.addProperty("maximumEvents", MAX_EVENTS); metadata.addProperty("authorityTokensRecorded", false);
            metadata.addProperty("observationScope", "Full issued DTO, including its actual bounded episode memory; no invented omitted historical perceptions");
            metadata.addProperty("threadScope", "Capture in existing inference loop; bounded file writes on the recorder owner thread only");
            metadata.addProperty("physicalOutcomeScope", "Async publication is not physical action completion; subsequent issued memory may record that outcome");
            recorder.newFile("model.txt", encoded, false);
            recorder.newFile("metadata.json", jsonBytes(metadata), false);
            return recorder;
        } catch (IOException | RuntimeException error) {
            recorder.disable("START_FAILED");
            throw error;
        }
    }

    private LiveAgentDecisionRecorder(Path directory, String residentId, String modelHash, Limits limits) throws IOException {
        this.directory = directory; this.residentId = residentId; this.modelHash = modelHash; this.limits = limits;
        events = FileChannel.open(directory.resolve("events.ndjson"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
    public Path directory() { return directory; }
    public boolean active() { return ready(); }
    public boolean wants(String owner) { return ready() && residentId.equals(owner) && selects < limits.selects(); }

    /** Returns false without recording foreign owners or after a cap/fault. Root retains ordinary runtime behaviour. */
    public boolean dispatch(long jobId, long generation, Work work, WorldAgentProtocol.Observation view,
                            PersonalLearning.State own, boolean ticketActive) {
        if (!ready() || view == null || !residentId.equals(view.residentId())) return false;
        try {
            requireThread();
            if (jobs.size() >= MAX_JOBS || work == Work.SELECT && selects >= limits.selects()) { finish("JOB_LIMIT"); return false; }
            if (jobId <= 0 || generation < 0 || jobs.containsKey(jobId) || work == null
                    || own != null && !residentId.equals(own.ownerId())
                    || work == Work.LEARN && (own == null || own.pending() == null)) throw new IllegalArgumentException("Invalid job context");
            Job job = new Job(jobId, generation, work, view, own); jobs.put(jobId, job);
            if (work == Work.SELECT) selects++;
            var row = row(job, "DISPATCHED", view.tick()); row.addProperty("ticketActive", ticketActive);
            var observation = JSON.toJsonTree(view).getAsJsonObject(); observation.remove("token");
            row.add("observation", observation); row.add("sourcePersonalState", LivePersonalLearningJson.json(own));
            row.addProperty("sourceStateHash", job.sourceStateHash);
            return append(row, job);
        } catch (IOException | RuntimeException error) { disable("DISPATCH_RECORD_FAILED"); return false; }
    }

    public void cancelRequested(long jobId, long tick, boolean ticketActive, String reasonCode) {
        if (!ready()) return;
        try {
            requireThread(); Job job = job(jobId);
            if (job.cancelled) return;
            if (job.resolved) throw new IllegalArgumentException("Cancellation after recorded resolution");
            job.cancelled = true;
            var row = row(job, "CANCEL_REQUESTED", tick); row.addProperty("ticketActive", ticketActive);
            row.addProperty("reason", code(reasonCode)); append(row, job);
        } catch (IOException | RuntimeException error) { disable("CANCELLATION_RECORD_FAILED"); }
    }

    /** Call only after the actual worker EXITED barrier, including never-started/cancelled jobs. */
    public void exited(long jobId, long tick, boolean cancelled, boolean ticketActive, String failureClass,
                       SelectionDiagnostic.Snapshot selection, PersonalLearning.Update update) {
        if (!ready()) return;
        try {
            requireThread(); Job job = job(jobId);
            if (job.exited || job.resolved || failureClass == null || !failureClass.matches("[A-Za-z0-9_.$]{0,160}"))
                throw new IllegalArgumentException("Invalid actual-exit record");
            job.exited = true;
            var row = row(job, "ACTUAL_EXIT", tick); row.addProperty("cancelled", cancelled);
            row.addProperty("ticketActive", ticketActive); row.addProperty("failureClass", failureClass);
            row.add("selection", JSON.toJsonTree(selection)); row.add("proposedUpdate", JSON.toJsonTree(update));
            row.addProperty("sourceStateHash", job.sourceStateHash);
            row.addProperty("proposedUpdateHash", update == null ? "" : update.sha256());
            row.addProperty("selectedReceiptHash", selection == null || selection.selected() == null
                    || selection.selected().receipt() == null ? "" : selection.selected().receipt().sha256());
            if (!append(row, job)) return;
            if (!cancelled && failureClass.isEmpty() && job.work == Work.SELECT) {
                if (selection == null || !selection.complete() || selection.selected() == null
                        || !modelHash.equals(selection.selected().modelHash()) || selection.selected().sequence() != job.sequence
                        || job.sourceRevision < 0 && selection.selected().receipt() != null
                        || job.sourceRevision >= 0 && (selection.selected().receipt() == null
                            || !residentId.equals(selection.selected().receipt().ownerId())
                            || selection.selected().receipt().expectedRevision() != job.sourceRevision
                            || selection.selected().receipt().sequence() != job.sequence))
                    disable("MISSING_OR_MISMATCHED_SELECTION_CAPTURE");
            }
        } catch (IOException | RuntimeException error) { disable("EXIT_RECORD_FAILED"); }
    }

    /** Async publication/discard outcome. ACCEPTED means accepted physical work, never claimed world completion. */
    public void resolved(long jobId, long tick, Resolution resolution, boolean publicationTicketWon,
                         String reasonCode, PersonalLearning.State resultingState) {
        if (!ready()) return;
        try {
            requireThread(); Job job = job(jobId);
            if (!job.exited || job.resolved || resolution == null
                    || resultingState != null && !residentId.equals(resultingState.ownerId()))
                throw new IllegalArgumentException("Resolution without actual exit or wrong owner");
            var row = row(job, "RESOLVED", tick); row.addProperty("resolution", resolution.name());
            row.addProperty("publicationTicketWon", publicationTicketWon); row.addProperty("reason", code(reasonCode));
            row.add("resultingPersonalState", LivePersonalLearningJson.json(resultingState));
            row.addProperty("resultingStateHash", resultingState == null ? "" : resultingState.sha256());
            if (!append(row, job)) return;
            job.resolved = true; job.authorityToken = null;
            if (selects >= limits.selects() && jobs.values().stream().allMatch(value -> value.resolved)) finish("SELECT_LIMIT");
        } catch (IOException | RuntimeException error) { disable("RESOLUTION_RECORD_FAILED"); }
    }

    public JsonObject status() {
        if (active && foreignThreadAttempt && Thread.currentThread() == ownerThread) disable("WRONG_THREAD_ATTEMPT");
        var status = new JsonObject(); status.addProperty("active", active); status.addProperty("residentId", residentId);
        status.addProperty("selects", selects); status.addProperty("jobs", jobs.size()); status.addProperty("events", eventCount);
        status.addProperty("bytes", bytes); status.addProperty("finishReason", finishReason);
        status.addProperty("failureCode", failureCode); status.addProperty("summaryPersisted", summaryPersisted);
        status.addProperty("unresolvedJobs", jobs.values().stream().filter(job -> !job.resolved).count()); return status;
    }

    public void finish(String reasonCode) {
        if (!ready()) return;
        try { requireThread(); end(code(reasonCode)); }
        catch (IOException | RuntimeException error) { disable("FINISH_RECORD_FAILED"); }
    }
    @Override public void close() { finish("STOPPED_BY_OPERATOR"); }

    private void end(String reason) throws IOException {
        active = false; finishReason = reason;
        events.close();
        var summary = status(); summary.addProperty("formatVersion", 1);
        summary.addProperty("finishedUtc", Instant.now().toString());
        summary.addProperty("coverageCompleteForRecordedJobs", failureCode.isEmpty() && !jobs.isEmpty()
                && jobs.values().stream().allMatch(job -> job.exited && job.resolved));
        summary.addProperty("physicalOutcomesMayStillBePending", true);
        summary.addProperty("summaryBytesExcludedFromBytesField", true);
        summary.addProperty("selectionCaptureScope", "Actual candidate arithmetic only; uncomputed cancelled work is not a decision");
        summary.add("unresolvedJobIds", JSON.toJsonTree(jobs.values().stream().filter(job -> !job.resolved).map(job -> job.id).toList()));
        long traceSize = Files.size(directory.resolve("events.ndjson"));
        if (traceSize > limits.bytes()) throw new IOException("Trace grew outside its cap");
        summary.addProperty("traceBytes", traceSize);
        summary.addProperty("traceSha256", fileDigest(directory.resolve("events.ndjson"), limits.bytes()));
        summary.addProperty("metadataSha256", fileDigest(directory.resolve("metadata.json"), limits.bytes()));
        summary.addProperty("modelSha256", modelHash); summary.addProperty("summaryPersisted", true);
        newFile("summary.json", jsonBytes(summary), true); summaryPersisted = true;
        jobs.values().forEach(job -> job.authorityToken = null);
    }

    /** A recorder fault never changes a policy result or publication. Partial evidence is retained. */
    private void disable(String reason) {
        if (failureCode.isEmpty()) failureCode = reason;
        if (!active) { try { events.close(); } catch (IOException ignored) { } return; }
        try { end(reason); }
        catch (IOException | RuntimeException ignored) { active = false; finishReason = reason; try { events.close(); } catch (IOException ignoredClose) { } }
        finally { jobs.values().forEach(job -> job.authorityToken = null); }
    }
    private boolean append(JsonObject row, Job job) throws IOException {
        // Fail instead of silently redacting other actual observation fields that might contain a lease.
        if (job.authorityToken != null && containsAuthority(row, job.authorityToken)) { disable("AUTHORITY_TOKEN_IN_PAYLOAD"); return false; }
        String text = JSON.toJson(row) + "\n";
        if (text.length() > limits.eventBytes()) { disable("EVENT_SIZE_LIMIT"); return false; }
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        if (data.length > limits.eventBytes()) { disable("EVENT_SIZE_LIMIT"); return false; }
        if (eventCount >= MAX_EVENTS || bytes + data.length > limits.bytes() - SUMMARY_RESERVE) {
            disable("BYTE_OR_EVENT_LIMIT"); return false;
        }
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) { int count = events.write(buffer); if (count <= 0) throw new IOException("No diagnostic write progress"); bytes += count; }
        eventCount++; return true;
    }
    private void newFile(String name, byte[] data, boolean summary) throws IOException {
        if (data.length > (summary ? SUMMARY_RESERVE : AgentPolicy.MAX_MODEL_BYTES)
                || bytes + data.length > limits.bytes() - (summary ? 0 : SUMMARY_RESERVE)) throw new IOException("Diagnostic byte cap");
        Files.write(directory.resolve(name), data, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); bytes += data.length;
    }
    private JsonObject row(Job job, String event, long tick) {
        if (tick < 0) throw new IllegalArgumentException("Negative recorded tick");
        var row = new JsonObject(); row.addProperty("serial", eventCount + 1); row.addProperty("event", event);
        row.addProperty("residentId", residentId); row.addProperty("jobId", job.id); row.addProperty("generation", job.generation);
        row.addProperty("work", job.work.name()); row.addProperty("sequence", job.sequence); row.addProperty("observedAtTick", tick); return row;
    }
    private Job job(long id) { Job result = jobs.get(id); if (result == null) throw new IllegalArgumentException("Unrecorded job"); return result; }
    private void requireThread() { if (Thread.currentThread() != ownerThread) throw new IllegalStateException("Diagnostic owner thread required"); }
    private boolean ready() {
        // A mistaken worker hook performs no file operation, not even close/hash/failure writes.
        // The next owner-thread call persists its failure and disables the recorder.
        if (Thread.currentThread() != ownerThread) { foreignThreadAttempt = true; return false; }
        if (active && foreignThreadAttempt) disable("WRONG_THREAD_ATTEMPT");
        return active;
    }
    private static String code(String code) {
        if (code == null || !code.matches("[A-Z0-9_]{1,96}")) throw new IllegalArgumentException("Bounded diagnostic code required"); return code;
    }
    private static byte[] jsonBytes(JsonObject object) { return (JSON.toJson(object) + "\n").getBytes(StandardCharsets.UTF_8); }
    private static boolean containsAuthority(JsonElement element, String token) {
        if (element == null || element.isJsonNull()) return false;
        if (element.isJsonPrimitive()) return element.getAsJsonPrimitive().isString() && element.getAsString().contains(token);
        if (element.isJsonArray()) { for (var child : element.getAsJsonArray()) if (containsAuthority(child, token)) return true; return false; }
        for (var entry : element.getAsJsonObject().entrySet()) if (entry.getKey().contains(token) || containsAuthority(entry.getValue(), token)) return true;
        return false;
    }
    private static MessageDigest sha() { try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); } }
    private static String digest(byte[] data) { return HexFormat.of().formatHex(sha().digest(data)); }
    private static String fileDigest(Path path, int cap) throws IOException {
        MessageDigest digest = sha(); int total = 0; byte[] buffer = new byte[8192];
        try (var stream = Files.newInputStream(path)) { int count; while ((count = stream.read(buffer)) >= 0) {
            total += count; if (total > cap) throw new IOException("Hash input cap"); digest.update(buffer, 0, count);
        } }
        return HexFormat.of().formatHex(digest.digest());
    }
}
