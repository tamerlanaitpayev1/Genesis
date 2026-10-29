package dev.genesis.core.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Future;

/**
 * Bounded lifetime ownership for asynchronous agent work, independent of any model or world.
 * A registered death is permanent for this registry's lifetime. The caller reconstructs
 * registrations from authoritative saved lives when creating a new registry after loading.
 * All state transitions are synchronized; stop callbacks always run outside the state lock.
 */
public final class AgentWorkRegistry implements AutoCloseable {
    public static final int MAX_RESIDENTS = 32, MAX_STOP_FAILURES = 32;
    private static final int MAX_ID_LENGTH = 64, MAX_ERROR_LENGTH = 256;
    private final Object lock = new Object();
    private final Map<String, Resident> residents = new LinkedHashMap<>();
    private final ArrayDeque<StopFailure> stopFailures = new ArrayDeque<>();
    private boolean closed;

    /** Must return promptly. Implementations must not wait for a worker or process to exit. */
    @FunctionalInterface
    public interface StopAction { void stop(); }

    /** Bounded text only: diagnostics do not retain workers, throwables or process handles. */
    public record StopFailure(String residentId, String operation, String exceptionType, String message) {
        public StopFailure {
            if (residentId == null || residentId.length() > MAX_ID_LENGTH || operation == null || operation.length() > 16
                    || exceptionType == null || exceptionType.length() > 128 || message == null || message.length() > MAX_ERROR_LENGTH)
                throw new IllegalArgumentException("Unbounded stop diagnostic");
        }
    }

    private static final class Resident {
        boolean alive;
        Ticket current;
        Resident(boolean alive) { this.alive = alive; }
    }

    private record StopRequest(String residentId, String operation, StopAction action) { }

    /**
     * A capability to publish one completion. Complete and revocation race at the same lock;
     * only completion that wins while active succeeds. Revoked tickets never reactivate.
     */
    public final class Ticket {
        private final String residentId;
        private final Resident resident;
        private StopAction stop;
        private boolean active;

        private Ticket(String residentId, Resident resident, StopAction stop, boolean active) {
            this.residentId = residentId; this.resident = resident; this.stop = stop; this.active = active;
        }

        public boolean active() { synchronized (lock) { return active; } }

        public boolean complete() {
            synchronized (lock) {
                if (!active) return false;
                active = false; stop = null;
                if (resident.current == this) resident.current = null;
                return true;
            }
        }
    }

    /** Returns the registered alive state; registering true can never reverse an earlier death. */
    public boolean register(String id, boolean alive) {
        requireId(id);
        StopRequest stopped = null;
        boolean result;
        synchronized (lock) {
            if (closed) throw new IllegalStateException("Agent work registry is closed");
            Resident resident = residents.get(id);
            if (resident == null) {
                if (residents.size() >= MAX_RESIDENTS) throw new IllegalStateException("Agent resident limit reached");
                resident = new Resident(alive); residents.put(id, resident);
            } else if (!alive) {
                resident.alive = false;
                stopped = invalidate(resident.current, "REGISTER_DEAD");
            }
            result = resident.alive;
        }
        stop(stopped);
        return result;
    }

    /**
     * Replaces any previous work for a live registered resident. Dead/closed registrations
     * return an inactive ticket and stop incoming work. Unknown or malformed IDs also stop
     * incoming work before throwing. No rejected submission can leave its worker unowned.
     */
    public Ticket track(String id, StopAction action) {
        Objects.requireNonNull(action, "stop action");
        if (!validId(id)) {
            reject(id, action);
            throw new IllegalArgumentException("Invalid bounded resident identifier");
        }
        StopRequest previous = null;
        Ticket ticket;
        boolean unknown = false, rejected;
        synchronized (lock) {
            Resident resident = residents.get(id);
            rejected = closed || resident == null || !resident.alive;
            if (rejected) {
                unknown = !closed && resident == null;
                ticket = new Ticket(id, resident, null, false);
            } else {
                previous = invalidate(resident.current, "REPLACED");
                ticket = new Ticket(id, resident, action, true);
                resident.current = ticket;
            }
        }
        stop(previous);
        if (rejected) reject(id, action);
        if (unknown) throw new IllegalStateException("Resident is not registered");
        return ticket;
    }

    /** Stops an incoming rejected job without registering an ID or touching its current ticket. */
    public void reject(String id, StopAction action) {
        stop(new StopRequest(diagnostic(id, MAX_ID_LENGTH), "REJECTED", Objects.requireNonNull(action, "stop action")));
    }

    /** Returns true only for the first alive-to-dead transition; IDs must already be registered. */
    public boolean terminate(String id) {
        requireId(id);
        StopRequest stopped;
        synchronized (lock) {
            Resident resident = residents.get(id);
            if (resident == null) throw new IllegalStateException("Resident is not registered");
            if (!resident.alive) return false;
            resident.alive = false;
            stopped = invalidate(resident.current, "TERMINATE");
        }
        stop(stopped);
        return true;
    }

    /** Revokes a snapshot of current jobs; living residents may be tracked again afterwards. */
    public void suspendAll() {
        List<StopRequest> stopped;
        synchronized (lock) { stopped = invalidateAll("SUSPEND"); }
        stopped.forEach(this::stop);
    }

    /** Permanently rejects new work, invalidating every current ticket before any callback runs. */
    @Override public void close() {
        List<StopRequest> stopped;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            stopped = invalidateAll("CLOSE");
        }
        stopped.forEach(this::stop);
    }

    /** Returns and clears the latest 32 callback failures, in the order they were recorded. */
    public List<StopFailure> drainStopFailures() {
        synchronized (lock) {
            var result = List.copyOf(stopFailures);
            stopFailures.clear();
            return result;
        }
    }

    /**
     * Requests interruption through Future.cancel(true), without waiting or creating a thread.
     * A worker that ignores interruption may keep running; physical thread termination is not promised.
     */
    public static StopAction stopFuture(Future<?> future) {
        Objects.requireNonNull(future, "future");
        return () -> future.cancel(true);
    }

    /**
     * Requests destroyForcibly on this one caller-owned dedicated process, without waiting.
     * Exit need not be immediate. This neither searches for processes nor kills a process tree.
     * Never attach a shared model process to one resident: its ownership belongs above this registry.
     */
    public static StopAction stopOwnedProcess(Process process) {
        Objects.requireNonNull(process, "owned process");
        return () -> process.destroyForcibly();
    }

    /** Called only while holding lock; returned callbacks are invoked after releasing it. */
    private StopRequest invalidate(Ticket ticket, String operation) {
        if (ticket == null || !ticket.active) return null;
        ticket.active = false;
        if (ticket.resident.current == ticket) ticket.resident.current = null;
        StopAction action = ticket.stop; ticket.stop = null;
        return new StopRequest(ticket.residentId, operation, action);
    }

    private List<StopRequest> invalidateAll(String operation) {
        List<StopRequest> stopped = new ArrayList<>();
        for (Resident resident : residents.values()) {
            StopRequest request = invalidate(resident.current, operation);
            if (request != null) stopped.add(request);
        }
        return stopped;
    }

    private void stop(StopRequest request) {
        if (request == null) return;
        try {
            request.action().stop();
        } catch (RuntimeException failure) {
            String message;
            try { message = failure.getMessage(); }
            catch (RuntimeException unavailable) { message = "Exception message unavailable"; }
            var recorded = new StopFailure(request.residentId(), request.operation(),
                    diagnostic(failure.getClass().getName(), 128), diagnostic(message, MAX_ERROR_LENGTH));
            synchronized (lock) {
                if (stopFailures.size() == MAX_STOP_FAILURES) stopFailures.removeFirst();
                stopFailures.addLast(recorded);
            }
        }
    }

    private static boolean validId(String id) {
        return id != null && id.length() <= MAX_ID_LENGTH && id.matches("[A-Za-z0-9_.:-]+");
    }

    private static void requireId(String id) {
        if (!validId(id)) throw new IllegalArgumentException("Invalid bounded resident identifier");
    }

    private static String diagnostic(String value, int maximum) {
        if (value == null) return "";
        var safe = new StringBuilder(Math.min(value.length(), maximum));
        for (int index = 0; index < value.length() && safe.length() < maximum; index++) {
            char character = value.charAt(index);
            int type = Character.getType(character);
            safe.append(Character.isISOControl(character) || type == Character.FORMAT || Character.isSurrogate(character) ? '?' : character);
        }
        return safe.toString();
    }
}
