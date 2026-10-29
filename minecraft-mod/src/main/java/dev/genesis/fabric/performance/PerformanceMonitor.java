package dev.genesis.fabric.performance;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;

/** Server-thread measurements only. Ring storage stays fixed; sorting occurs only on status requests. */
public final class PerformanceMonitor {
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private final long[] elapsed;
    private final long[] cpu;
    private int next, count;
    private long totalSamples;

    public record Started(long elapsedNanos, long cpuNanos) { }
    public record Distribution(int samples, double p50Millis, double p95Millis, double maxMillis) { }
    public record Snapshot(long totalSamples, Distribution elapsed, Distribution cpu) { }

    public PerformanceMonitor(int capacity) {
        if (capacity < 1 || capacity > 4096) throw new IllegalArgumentException("Invalid metrics capacity");
        elapsed = new long[capacity]; cpu = new long[capacity];
        Arrays.fill(cpu, -1);
    }

    public Started start() { return new Started(System.nanoTime(), currentCpu()); }
    public void end(Started started) {
        long nowCpu = currentCpu();
        record(Math.max(0, System.nanoTime() - started.elapsedNanos()),
                started.cpuNanos() < 0 || nowCpu < 0 ? -1 : Math.max(0, nowCpu - started.cpuNanos()));
    }

    /** Also permits deterministic tests and an external profiler supplying actual measurements. */
    public void record(long elapsedNanos, long cpuNanos) {
        if (elapsedNanos < 0 || cpuNanos < -1) throw new IllegalArgumentException("Invalid duration");
        elapsed[next] = elapsedNanos; cpu[next] = cpuNanos;
        next = (next + 1) % elapsed.length;
        count = Math.min(count + 1, elapsed.length);
        totalSamples++;
    }

    public Snapshot snapshot() { return new Snapshot(totalSamples, distribution(elapsed), distribution(cpu)); }
    private Distribution distribution(long[] source) {
        long[] sorted = Arrays.stream(source, 0, count).filter(value -> value >= 0).sorted().toArray();
        int n = sorted.length;
        if (n == 0) return new Distribution(0, 0, 0, 0);
        return new Distribution(n, sorted[(n - 1) / 2] / 1_000_000.0,
                sorted[(int) Math.ceil(n * .95) - 1] / 1_000_000.0, sorted[n - 1] / 1_000_000.0);
    }
    private static long currentCpu() {
        // Do not change VM-wide monitoring settings. Unsupported/disabled is reported as unavailable.
        return THREADS.isCurrentThreadCpuTimeSupported() && THREADS.isThreadCpuTimeEnabled()
                ? THREADS.getCurrentThreadCpuTime() : -1;
    }
}
