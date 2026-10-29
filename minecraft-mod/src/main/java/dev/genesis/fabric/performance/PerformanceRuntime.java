package dev.genesis.fabric.performance;

import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import org.slf4j.LoggerFactory;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** One shared budget per server, plus isolated instances for deterministic direct controller tests. */
public final class PerformanceRuntime {
    private static final Map<MinecraftServer, PerformanceRuntime> SERVERS = new IdentityHashMap<>();
    private final PerformanceConfig config;
    private final TickBudget budget;
    private final boolean serverShared;
    private final PerformanceRuntime parent;
    private final Map<String, PerformanceMonitor> monitors;
    private final Map<String, Integer> backlogs;
    private long tick = Long.MIN_VALUE;

    public PerformanceRuntime(PerformanceConfig config) { this(config, false); }
    private PerformanceRuntime(PerformanceConfig config, boolean serverShared) {
        this.config = config; this.serverShared = serverShared; budget = config.createBudget(); parent = null;
        monitors = new LinkedHashMap<>(); backlogs = new LinkedHashMap<>();
    }
    private PerformanceRuntime(PerformanceRuntime parent, Map<TickBudget.Kind, Integer> caps) {
        this.parent = parent; config = parent.config; serverShared = parent.serverShared; budget = parent.budget.child(caps);
        monitors = parent.monitors; backlogs = parent.backlogs;
    }
    /** Cache one slice per subsystem/server; it renews on the parent's next tick and shares all telemetry. */
    public PerformanceRuntime boundedSlice(Map<TickBudget.Kind, Integer> caps) { return new PerformanceRuntime(this, caps); }
    public static PerformanceRuntime forServer(MinecraftServer server) {
        return SERVERS.computeIfAbsent(server, ignored -> new PerformanceRuntime(PerformanceConfig.load(
                FabricLoader.getInstance().getConfigDir().resolve("genesis-performance.json"),
                message -> LoggerFactory.getLogger("genesis-performance").warn(message)), true));
    }
    /** Observation must not load configuration or create a server runtime. */
    public static Optional<PerformanceRuntime> existingForServer(MinecraftServer server) {
        return Optional.ofNullable(SERVERS.get(server));
    }
    public static void clear(MinecraftServer server) { SERVERS.remove(server); }
    public PerformanceConfig config() { return config; }
    /** Direct controller/test instances have their own ticks; server instances share the host clock. */
    public boolean isServerShared() { return serverShared; }
    public TickBudget budget() { return budget; }
    public void beginTick(long tickId) {
        if (parent != null) { parent.beginTick(tickId); return; }
        if (tick != tickId) { tick = tickId; budget.reset(); }
    }
    public PerformanceMonitor monitor(String name) {
        PerformanceMonitor existing = monitors.get(name);
        if (existing != null) return existing;
        checkName(name);
        if (!monitors.containsKey(name) && monitors.size() >= 8) throw new IllegalArgumentException("At most 8 metric scopes");
        return monitors.computeIfAbsent(name, ignored -> new PerformanceMonitor(config.metricSamples()));
    }
    public void backlog(String name, int jobs) {
        if (!backlogs.containsKey(name)) checkName(name);
        if (jobs < 0) throw new IllegalArgumentException("Negative backlog");
        if (!backlogs.containsKey(name) && backlogs.size() >= 16) throw new IllegalArgumentException("At most 16 backlogs");
        backlogs.put(name, jobs);
    }
    public Map<String, Integer> backlogs() { return Map.copyOf(backlogs); }
    /** One existing monitor only; does not register scopes, reset budgets or expose mutable rings. */
    public JsonObject liveTelemetry() {
        var result = new JsonObject();
        result.addProperty("observed", true);
        result.addProperty("profile", config.profile());
        result.addProperty("windowCapacity", config.metricSamples());
        result.addProperty("scope", "Rolling live-controller calls, including paused calls; elapsed and current server-thread CPU only. Not FPS, a whole-run peak, whole-server cost or process RAM.");
        var limits = new JsonObject();
        limits.addProperty("scanCells", config.scanCellsPerTick());
        limits.addProperty("pathProbes", config.pathProbesPerTick());
        limits.addProperty("machineOperations", config.machineOperationsPerTick());
        limits.addProperty("structuralNodes", config.structuralNodesPerTick());
        result.add("sharedPerTickLimits", limits);
        PerformanceMonitor live = monitors.get("live");
        result.addProperty("liveMonitorPresent", live != null);
        if (live != null) {
            var snapshot = live.snapshot();
            result.addProperty("totalSamples", snapshot.totalSamples());
            result.add("elapsedMs", distributionJson(snapshot.elapsed()));
            result.add("cpuMs", distributionJson(snapshot.cpu()));
        }
        return result;
    }
    private static JsonObject distributionJson(PerformanceMonitor.Distribution distribution) {
        var result = new JsonObject();
        result.addProperty("samples", distribution.samples());
        result.addProperty("available", distribution.samples() > 0);
        if (distribution.samples() > 0) {
            result.addProperty("p50", distribution.p50Millis());
            result.addProperty("p95", distribution.p95Millis());
            result.addProperty("max", distribution.maxMillis());
        }
        return result;
    }
    public String status() {
        StringBuilder result = new StringBuilder("Genesis performance profile=").append(config.profile())
                .append(" | work=").append(budget.used()).append(" | deferred requests=").append(budget.denied())
                .append(" | backlog=").append(backlogs);
        monitors.forEach((name, monitor) -> {
            var snapshot = monitor.snapshot();
            var wall = snapshot.elapsed(); var cpu = snapshot.cpu();
            result.append(String.format(Locale.ROOT, " | %s elapsed ms p50=%.3f p95=%.3f max=%.3f (%d samples)",
                    name, wall.p50Millis(), wall.p95Millis(), wall.maxMillis(), wall.samples()));
            if (cpu.samples() > 0) result.append(String.format(Locale.ROOT, " CPU ms p50=%.3f p95=%.3f max=%.3f",
                    cpu.p50Millis(), cpu.p95Millis(), cpu.maxMillis()));
            else result.append(" CPU unavailable");
        });
        return result.toString();
    }
    private static void checkName(String name) {
        if (name == null || !name.matches("[a-z][a-z0-9_-]{0,31}")) throw new IllegalArgumentException("Invalid metric name");
    }
}
