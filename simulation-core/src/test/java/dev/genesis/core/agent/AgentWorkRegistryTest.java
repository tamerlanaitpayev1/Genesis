package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** No worker threads or real processes: race ordering and cancellation adapters use controlled doubles. */
class AgentWorkRegistryTest {
    @Test
    void completionWinningBeforeDeathSucceedsOnceAndNeedsNoStop() {
        var registry = new AgentWorkRegistry(); var stopped = new AtomicInteger();
        registry.register("resident-1", true);
        var ticket = registry.track("resident-1", stopped::incrementAndGet);
        assertTrue(ticket.active()); assertTrue(ticket.complete());
        assertFalse(ticket.active()); assertFalse(ticket.complete());
        assertTrue(registry.terminate("resident-1"));
        assertFalse(registry.terminate("resident-1"));
        registry.close();
        assertEquals(0, stopped.get());
    }

    @Test
    void deathWinningBeforeCompletionRevokesBeforeCallbackAndCannotResurrect() {
        var registry = new AgentWorkRegistry(); var stopped = new AtomicInteger();
        var holder = new AtomicReference<AgentWorkRegistry.Ticket>();
        registry.register("resident-1", true);
        holder.set(registry.track("resident-1", () -> {
            stopped.incrementAndGet();
            assertFalse(holder.get().active()); assertFalse(holder.get().complete());
            assertFalse(registry.register("resident-1", true));
            assertFalse(registry.terminate("resident-1"));
        }));
        assertTrue(registry.terminate("resident-1"));
        assertFalse(holder.get().complete());
        assertFalse(registry.terminate("resident-1"));
        assertEquals(1, stopped.get());
        var incoming = new AtomicInteger();
        var rejected = registry.track("resident-1", incoming::incrementAndGet);
        assertFalse(rejected.active()); assertFalse(rejected.complete());
        registry.suspendAll(); registry.close();
        assertEquals(1, stopped.get()); assertEquals(1, incoming.get());
    }

    @Test
    void oneResidentsDeathDoesNotInvalidateAnotherResidentsWork() {
        var registry = new AgentWorkRegistry();
        registry.register("a", true); registry.register("b", true);
        var aStops = new AtomicInteger(); var bStops = new AtomicInteger();
        var a = registry.track("a", aStops::incrementAndGet);
        var b = registry.track("b", bStops::incrementAndGet);
        registry.terminate("a");
        assertFalse(a.complete()); assertTrue(b.active()); assertTrue(b.complete());
        registry.close();
        assertEquals(1, aStops.get()); assertEquals(0, bStops.get());
    }

    @Test
    void replacementStopsOnlyTheOldTicketAndStaleCompletionCannotClearTheNewOne() {
        var registry = new AgentWorkRegistry(); registry.register("a", true);
        var oldStops = new AtomicInteger(); var newStops = new AtomicInteger();
        var old = registry.track("a", oldStops::incrementAndGet);
        var current = registry.track("a", newStops::incrementAndGet);
        assertEquals(1, oldStops.get()); assertFalse(old.active()); assertFalse(old.complete());
        assertTrue(current.active());
        registry.terminate("a");
        assertFalse(current.complete()); assertEquals(1, newStops.get());
    }

    @Test
    void suspendAllowsFreshWorkButClosePermanentlyRejectsAndStopsIncomingWork() {
        var registry = new AgentWorkRegistry(); registry.register("a", true);
        var stopped = new AtomicInteger();
        var first = registry.track("a", stopped::incrementAndGet);
        registry.suspendAll(); registry.suspendAll();
        assertFalse(first.complete()); assertEquals(1, stopped.get());
        assertTrue(registry.register("a", true));
        var second = registry.track("a", stopped::incrementAndGet);
        registry.close(); registry.close(); registry.suspendAll();
        assertFalse(second.complete()); assertEquals(2, stopped.get());
        assertThrows(IllegalStateException.class, () -> registry.register("new", true));
        var rejected = registry.track("a", stopped::incrementAndGet);
        assertFalse(rejected.active()); assertFalse(rejected.complete()); assertEquals(3, stopped.get());
    }

    @Test
    void registrationIsBoundedIncludingPermanentDeadIdentities() {
        var registry = new AgentWorkRegistry();
        for (int i = 0; i < AgentWorkRegistry.MAX_RESIDENTS; i++) registry.register("resident-" + i, i % 2 == 0);
        assertFalse(registry.register("resident-1", true));
        assertThrows(IllegalStateException.class, () -> registry.register("resident-33", true));
        assertThrows(IllegalStateException.class, () -> registry.register("resident-33", false));
        for (String invalid : new String[]{null, "", " ", "a b", "line\nbreak", "x".repeat(65)})
            assertThrows(IllegalArgumentException.class, () -> registry.register(invalid, true));
        assertThrows(IllegalStateException.class, () -> registry.terminate("unknown"));
        var stopped = new AtomicInteger();
        var ticket = registry.track("resident-0", stopped::incrementAndGet);
        assertFalse(registry.register("resident-0", false));
        assertFalse(registry.register("resident-0", true));
        assertFalse(ticket.complete()); assertEquals(1, stopped.get());
    }

    @Test
    void rejectedIncomingWorkIsCleanedUpWithoutReplacingCurrentWork() {
        var registry = new AgentWorkRegistry(); registry.register("a", true);
        var currentStops = new AtomicInteger(); var incomingStops = new AtomicInteger();
        var current = registry.track("a", currentStops::incrementAndGet);
        registry.reject("a", incomingStops::incrementAndGet);
        assertTrue(current.active()); assertEquals(0, currentStops.get()); assertEquals(1, incomingStops.get());
        assertThrows(IllegalStateException.class, () -> registry.track("unknown", incomingStops::incrementAndGet));
        assertThrows(IllegalArgumentException.class, () -> registry.track(null, incomingStops::incrementAndGet));
        assertEquals(3, incomingStops.get()); assertTrue(current.active());
        assertTrue(current.complete()); registry.close();
        assertEquals(0, currentStops.get());
    }

    @Test
    void callbacksRunOutsideLockCanReenterAndOneFailureDoesNotStopTheOtherCancellations() throws Exception {
        var registry = new AgentWorkRegistry(); registry.register("a", true); registry.register("b", true);
        // Java locks are reentrant, so reentry alone would not prove the callback runs outside the lock.
        // Inspect our own monitor to assert that property without creating a thread.
        var field = AgentWorkRegistry.class.getDeclaredField("lock"); field.setAccessible(true);
        Object lock = field.get(registry);
        var first = new AtomicReference<AgentWorkRegistry.Ticket>();
        var second = new AtomicReference<AgentWorkRegistry.Ticket>();
        var replacement = new AtomicReference<AgentWorkRegistry.Ticket>();
        var completedStops = new ArrayList<String>();
        first.set(registry.track("a", () -> {
            assertFalse(Thread.holdsLock(lock));
            assertFalse(first.get().complete()); assertFalse(second.get().complete());
            assertTrue(registry.register("c", true));
            replacement.set(registry.track("c", () -> completedStops.add("c")));
            completedStops.add("a");
            throw new IllegalStateException("expected callback failure");
        }));
        second.set(registry.track("b", () -> {
            assertFalse(Thread.holdsLock(lock)); completedStops.add("b");
        }));
        registry.suspendAll();
        assertEquals(List.of("a", "b"), completedStops);
        assertTrue(replacement.get().active());
        var failures = registry.drainStopFailures();
        assertEquals(1, failures.size()); assertEquals("a", failures.getFirst().residentId());
        assertEquals("SUSPEND", failures.getFirst().operation());
        assertEquals("java.lang.IllegalStateException", failures.getFirst().exceptionType());
        registry.close();
        assertEquals(List.of("a", "b", "c"), completedStops);
    }

    @Test
    void closeInvalidatesAllBeforeCallbacksAndRejectsReentrantNewWork() {
        var registry = new AgentWorkRegistry(); registry.register("a", true); registry.register("b", true);
        var second = new AtomicReference<AgentWorkRegistry.Ticket>(); var rejectedStops = new AtomicInteger();
        registry.track("a", () -> {
            assertFalse(second.get().complete());
            var rejected = registry.track("b", rejectedStops::incrementAndGet);
            assertFalse(rejected.active());
            throw new IllegalStateException("close callback failed");
        });
        var secondStops = new AtomicInteger(); second.set(registry.track("b", secondStops::incrementAndGet));
        registry.close(); registry.close();
        assertEquals(1, rejectedStops.get()); assertEquals(1, secondStops.get());
        assertEquals(1, registry.drainStopFailures().size());
    }

    @Test
    void failureQueueAndEachDiagnosticAreBoundedAndDrainIsImmutable() {
        var registry = new AgentWorkRegistry();
        for (int i = 0; i < AgentWorkRegistry.MAX_STOP_FAILURES + 8; i++) {
            int index = i;
            registry.reject("x".repeat(1000), () -> { throw new IllegalStateException(index + "\n" + "y".repeat(1000)); });
        }
        var failures = registry.drainStopFailures();
        assertEquals(32, failures.size()); assertTrue(failures.getFirst().message().startsWith("8?"));
        for (var failure : failures) {
            assertTrue(failure.residentId().length() <= 64); assertTrue(failure.exceptionType().length() <= 128);
            assertTrue(failure.message().length() <= 256); assertFalse(failure.message().contains("\n"));
        }
        assertThrows(UnsupportedOperationException.class, () -> failures.clear());
        assertTrue(registry.drainStopFailures().isEmpty());
        registry.reject(null, () -> { throw new IllegalStateException(); });
        assertEquals("", registry.drainStopFailures().getFirst().message());
    }

    @Test
    void adaptersOnlyRequestStopForTheSuppliedHandlesAndNeverWait() {
        var registry = new AgentWorkRegistry(); registry.register("future", true); registry.register("process", true);
        var future = new FakeFuture(); var process = new FakeProcess(); var untouched = new FakeProcess();
        var task = registry.track("future", AgentWorkRegistry.stopFuture(future));
        var worker = registry.track("process", AgentWorkRegistry.stopOwnedProcess(process));
        registry.close(); registry.close();
        assertFalse(task.active()); assertFalse(worker.active());
        assertEquals(1, future.cancelCalls); assertTrue(future.interruptRequested);
        assertEquals(1, process.destroyCalls); assertEquals(0, untouched.destroyCalls);
        assertFalse(future.isDone()); assertTrue(process.isAlive());
        assertTrue(registry.drainStopFailures().isEmpty());
    }

    private static final class FakeFuture implements Future<Object> {
        int cancelCalls;
        boolean interruptRequested;
        @Override public boolean cancel(boolean interrupt) { cancelCalls++; interruptRequested = interrupt; return false; }
        @Override public boolean isCancelled() { return false; }
        @Override public boolean isDone() { return false; }
        @Override public Object get() { throw new AssertionError("Cancellation must not wait for a future"); }
        @Override public Object get(long timeout, TimeUnit unit) { throw new AssertionError("Cancellation must not wait for a future"); }
    }

    private static final class FakeProcess extends Process {
        int destroyCalls;
        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
        @Override public InputStream getInputStream() { return InputStream.nullInputStream(); }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public int waitFor() { throw new AssertionError("Cancellation must not wait for process exit"); }
        @Override public int exitValue() { throw new IllegalThreadStateException("Fake process is still running"); }
        @Override public void destroy() { throw new AssertionError("Expected the explicit forceful stop request"); }
        @Override public Process destroyForcibly() { destroyCalls++; return this; }
        @Override public boolean isAlive() { return true; }
    }
}
