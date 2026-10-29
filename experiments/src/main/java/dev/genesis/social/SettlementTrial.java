package dev.genesis.social;

import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.SettlementDynamics;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.persistence.SocialStateStore;

import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A bounded, restartable trial of one population, with actual checkpoint replay verification. */
public final class SettlementTrial {
    private static final int STOP_INTERVAL = 25;
    private static final int MAX_FRAMES = 32;
    private static final int TIMING_SAMPLES = 8192;
    private static final String HELP = """
            Genesis integrated settlement trial (CPU, offline).
            --ticks 1..1000000       Additional steps, default 20000
            --seed INTEGER          New settlement seed, default 1
            --regime NORMAL|DROUGHT  New settlement ecology, default NORMAL
            --out DIRECTORY         New output directory, default runs/trial/current
            --resume FILE           Resume a saved trial into a NEW output directory
            --checkpoint-every N    100..100000 steps, default 1000
            --pace-ms N             0..1000 milliseconds per step, default 0
            Place an empty STOP file in the output directory for a saved graceful stop.
            Stop is checked at most every 25 steps. Ctrl+C/closing the process may lose
            steps since the last snapshot; use STOP when a final save is needed.
            Existing results are never overwritten. Resume preserves seed and regime;
            do not combine --resume with --seed or --regime.
            Reports retain the initial frame and at most 31 recent checkpoints.
            events.csv streams engine events from this invocation; resumed runs do not invent earlier history.
            decision-trace.csv retains each resident's latest 32 recorded attempts and captured context.
            Runtime verifies every interval against a second engine restored from disk.
            Game rules, not a trained model, clinical simulation or Minecraft integration.
            """;

    private SettlementTrial() { }

    public static void main(String[] args) {
        int result = run(args, System.out, System.err);
        if (result != 0) System.exit(result);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        Session session = null;
        try {
            if (args.length == 1 && args[0].equals("--help")) { out.print(HELP); return 0; }
            Options options = Options.parse(args);
            SocialSimulation simulation;
            if (options.resume() != null) {
                var state = SocialStateStore.load(options.resume());
                if (!state.lifecycle().config().enabled() || !state.dynamics().config().enabled())
                    throw new IllegalArgumentException("Resume requires an integrated trial snapshot with an enabled clock and ecology");
                simulation = SocialSimulation.restore(state);
            } else {
                simulation = SocialSimulation.create(options.seed(), 10);
                simulation.configureLifecycle(new LifecycleState.Config(20, 9, 1200));
                simulation.configureDynamics(options.regime() == SettlementDynamics.Regime.NORMAL
                        ? SettlementDynamics.Config.normal(true) : SettlementDynamics.Config.drought(true));
            }
            if (simulation.state().tick() > 1_000_000_000_000L - options.ticks())
                throw new IllegalArgumentException("Requested steps exceed snapshot time bounds");
            try (Session running = new Session(options, simulation, out)) {
                session = running;
                running.run();
            }
            return 0;
        } catch (IllegalArgumentException | IllegalStateException | IOException exception) {
            if (session != null) session.recordFailure(exception);
            err.println("Genesis trial failed: " + exception.getMessage());
            err.println("If snapshot.json was written, resume it into a new output directory. Use --help for options.");
            return 2;
        }
    }

    private static final class Session implements AutoCloseable {
        final Options options;
        final Path output;
        final SocialSimulation simulation;
        final PrintStream out;
        final long startTick;
        final long firstEventId;
        final SocialEventLog eventLog;
        final long startNanos = System.nanoTime();
        final long initialGcMillis = gcMillis();
        final List<SocialObserverReport.Snapshot> frames = new ArrayList<>();
        final long[] timings = new long[TIMING_SAMPLES];
        final StringBuilder metrics = new StringBuilder("tick,month,registered,alive,children,births,deaths,food_patch,water_patch,food_held,water_held,food_generated,water_generated,food_lost,water_lost,food_consumed,water_consumed,mean_health,gifts,trades,refusals,autonomous_plans\n");
        long samples, tickNanos, replayNanos, reportNanos, checkedSteps, resumeChecks, maxObservedHeap;
        long lastPublishedTick = -1;
        String snapshotHash = "";
        String status = "RUNNING";

        Session(Options options, SocialSimulation simulation, PrintStream out) throws IOException {
            this.options = options;
            this.output = options.output().toAbsolutePath().normalize();
            this.simulation = simulation;
            this.out = out;
            this.startTick = simulation.state().tick();
            this.firstEventId = simulation.state().nextEventId();
            Files.createDirectories(output);
            try (var existing = Files.list(output)) {
                if (existing.anyMatch(file -> !file.getFileName().toString().equals("STOP")))
                    throw new IOException("Output directory already contains results; choose a new --out directory");
            }
            // CREATE_NEW is also the ownership claim when two launchers race for an empty directory.
            Files.writeString(output.resolve("run.json"), SocialObserverReport.json(Map.of(
                    "format", "genesis-settlement-trial-v1", "seed", Long.toString(simulation.state().seed()),
                    "start_tick", startTick, "additional_ticks", options.ticks(),
                    "regime", simulation.state().dynamics().config().regime().name(),
                    "foraging_policy", simulation.state().foragingPolicy().name(),
                    "checkpoint_every", options.checkpointEvery(), "pace_ms", options.paceMs(),
                    "resume_source", options.resume() == null ? "" : options.resume().toAbsolutePath().normalize().toString()
            )) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            eventLog = new SocialEventLog(output.resolve("events.csv"));
            eventLog.begin("settlement", firstEventId);
        }

        void run() throws IOException {
            SocialState current = simulation.state();
            publish(current);
            long target = startTick + options.ticks();
            while (current.tick() < target && alive(current) > 0) {
                if (stopped()) { status = "STOPPED"; break; }
                // Replay starts from the actual bytes written to disk, never an in-memory copy.
                SocialSimulation replay = SocialSimulation.restore(SocialStateStore.load(output.resolve("snapshot.json")));
                if (!current.equals(replay.state())) throw new IllegalStateException("Checkpoint round trip changed state");
                int interval = (int) Math.min(options.checkpointEvery(), target - current.tick());
                int advanced = 0;
                for (; advanced < interval; advanced++) {
                    if (advanced % STOP_INTERVAL == 0 && stopped()) { status = "STOPPED"; break; }
                    if (advanced % STOP_INTERVAL == 0 && !simulation.hasLivingResidents()) break;
                    long before = System.nanoTime();
                    simulation.tick();
                    long elapsed = System.nanoTime() - before;
                    timings[(int) (samples++ % TIMING_SAMPLES)] = elapsed;
                    tickNanos += elapsed;
                    eventLog.append(simulation.recentEvents());
                    if (options.paceMs() > 0) {
                        try { Thread.sleep(options.paceMs()); }
                        catch (InterruptedException interrupted) {
                            // Preserve this completed step, then flush normally with interruption cleared.
                            advanced++;
                            status = "STOPPED";
                            break;
                        }
                    }
                }
                long replayStart = System.nanoTime();
                replay.advance(advanced);
                current = simulation.state();
                if (!current.equals(replay.state())) throw new IllegalStateException("Disk-resumed simulation diverged at tick " + current.tick());
                replayNanos += System.nanoTime() - replayStart;
                checkedSteps += advanced;
                resumeChecks++;
                publish(current);
                if (status.equals("STOPPED")) break;
            }
            if (!status.equals("STOPPED")) status = alive(current) == 0 ? "EXTINCT" : "COMPLETED";
            publish(current);
            out.println("Trial " + status + ": tick=" + current.tick() + " alive=" + alive(current)
                    + " registered=" + current.residents().size() + " births=" + births(current)
                    + " balance=PASS replay_steps=" + checkedSteps);
            out.println("Observer: " + output.resolve("observer.html"));
            out.println("Resume snapshot: " + output.resolve("snapshot.json"));
        }

        boolean stopped() { return Files.exists(output.resolve("STOP")) || Thread.interrupted(); }

        void publish(SocialState state) throws IOException {
            long before = System.nanoTime();
            eventLog.verifyThrough(state.nextEventId());
            SocialStateStore.save(output.resolve("snapshot.json"), state);
            snapshotHash = digest(Files.readAllBytes(output.resolve("snapshot.json")));
            if (lastPublishedTick != state.tick()) {
                if (frames.size() == MAX_FRAMES) frames.remove(1);
                frames.add(new SocialObserverReport.Snapshot("t=" + state.tick() + " · месяц " + state.lifecycle().month(), state));
                appendMetrics(state);
                lastPublishedTick = state.tick();
                ReportFiles.write(output.resolve("metrics.csv"), metrics.toString());
                DecisionTraceReport.write(output.resolve("decision-trace.csv"), "settlement", state);
                SocialObserverReport.writeNamed(output, frames);
            }
            var runtime = Runtime.getRuntime();
            maxObservedHeap = Math.max(maxObservedHeap, runtime.totalMemory() - runtime.freeMemory());
            reportNanos += System.nanoTime() - before;
            ReportFiles.write(output.resolve("summary.json"), summary(state) + "\n");
            out.println("checkpoint t=" + state.tick() + " month=" + state.lifecycle().month()
                    + " alive=" + alive(state) + "/" + state.residents().size() + " births=" + births(state));
        }

        void appendMetrics(SocialState state) {
            var dynamics = state.dynamics();
            Object[] values = {state.tick(), state.lifecycle().month(), state.residents().size(), alive(state),
                    state.residents().stream().filter(r -> r.alive() && r.biology().ageKnown() && !r.biology().isAdult()).count(),
                    births(state), state.lifecycle().deaths().size(), patchStock(state, SocialState.Resource.FOOD),
                    patchStock(state, SocialState.Resource.WATER), held(state, true), held(state, false),
                    dynamics.foodGenerated(), dynamics.waterGenerated(), dynamics.foodLost(), dynamics.waterLost(),
                    state.ledger().foodConsumed(), state.ledger().waterConsumed(),
                    state.residents().stream().filter(SocialState.Resident::alive).mapToDouble(SocialState.Resident::health).average().orElse(0),
                    state.metrics().gifts(), state.metrics().trades(), state.metrics().refusals(), dynamics.autonomousPlans()};
            metrics.append(String.join(",", Arrays.stream(values).map(Object::toString).toList())).append('\n');
        }

        String summary(SocialState state) {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("format", "genesis-settlement-trial-v1");
            data.put("status", status);
            data.put("seed", Long.toString(state.seed()));
            data.put("regime", state.dynamics().config().regime().name());
            data.put("foraging_policy", state.foragingPolicy().name());
            data.put("start_tick", startTick);
            data.put("tick", state.tick());
            data.put("month", state.lifecycle().month());
            data.put("requested_additional_steps", options.ticks());
            data.put("registered", state.residents().size());
            data.put("alive", alive(state));
            data.put("births", births(state));
            data.put("deaths", state.lifecycle().deaths().size());
            data.put("autonomous_plans", state.dynamics().autonomousPlans());
            data.put("population_capacity_reached", state.residents().size() >= SocialState.MAX_RESIDENTS);
            data.put("plan_capacity_reached", state.lifecycle().plans().size() >= LifecycleState.MAX_PLANS);
            data.put("conservation_verified", true);
            data.put("disk_replay_checked_steps", checkedSteps);
            data.put("disk_replay_checks", resumeChecks);
            data.put("snapshot_sha256", snapshotHash);
            data.put("observer_frames", frames.size());
            data.put("event_log", "events.csv");
            data.put("event_log_scope", "complete engine-emitted events during this invocation; not every movement or decision");
            data.put("event_log_start_tick_exclusive", startTick);
            data.put("event_log_first_id_inclusive", firstEventId);
            data.put("event_log_next_id_exclusive", state.nextEventId());
            data.put("event_log_rows", eventLog.rows());
            data.put("event_log_contiguous_verified", true);
            data.put("event_log_prior_history_included", false);
            data.put("decision_trace_scope", "latest recorded attempts per resident; context captured before action; no inferred success");
            data.put("decision_trace_capacity", DecisionTrace.CAPACITY);
            data.put("decision_trace_used_by_policy", false);
            data.put("wall_seconds", (System.nanoTime() - startNanos) / 1e9);
            data.put("simulation_seconds", tickNanos / 1e9);
            data.put("replay_verification_seconds", replayNanos / 1e9);
            data.put("report_seconds", reportNanos / 1e9);
            long[] sorted = Arrays.copyOf(timings, (int) Math.min(samples, TIMING_SAMPLES));
            Arrays.sort(sorted);
            data.put("timing_sample_window", "last at most 8192 simulation steps, excludes replay, reports and pacing");
            data.put("timing_samples", sorted.length);
            data.put("step_p50_ms", percentile(sorted, .50) / 1e6);
            data.put("step_p95_ms", percentile(sorted, .95) / 1e6);
            data.put("step_max_ms", percentile(sorted, 1) / 1e6);
            data.put("observed_checkpoint_heap_bytes", maxObservedHeap);
            data.put("jvm_max_heap_bytes", Runtime.getRuntime().maxMemory());
            data.put("gc_milliseconds", gcMillis() - initialGcMillis);
            data.put("neural_network", false);
            data.put("minecraft_integration", false);
            data.put("clinical_model", false);
            data.put("cloud_spend_usd", 0);
            data.put("limitations", List.of("Transparent experimental rules; not learned human behavior.",
                    "32 registered residents including deceased; 128 archived family plans.",
                    "One bounded 16x16 social world; not a Minecraft continent.",
                    "Observer retains initial and latest 31 checkpoints; decision traces have bounded tails.",
                    "events.csv contains complete engine-emitted events only after this invocation's start; resumed prior history is separate.",
                    "No disease, institutions, autonomous coercion, wars, schooling or estate inheritance in this trial.",
                    "Reported heap is sampled at checkpoints, not process RAM or a measured peak."));
            return SocialObserverReport.json(data);
        }

        void recordFailure(Exception exception) {
            try { ReportFiles.write(output.resolve("failure.json"), SocialObserverReport.json(Map.of(
                    "status", "FAILED", "message", exception.toString(), "last_published_tick", lastPublishedTick)) + "\n"); }
            catch (IOException ignored) { /* The original error remains visible on stderr. */ }
        }

        @Override public void close() throws IOException { eventLog.close(); }
    }

    private static long alive(SocialState state) { return state.residents().stream().filter(SocialState.Resident::alive).count(); }
    private static long births(SocialState state) { return state.lifecycle().plans().stream().filter(p -> p.status() == LifecycleState.Status.BORN).count(); }
    private static long held(SocialState state, boolean food) { return state.residents().stream().mapToLong(r -> food ? r.inventory().food() : r.inventory().water()).sum(); }
    private static long patchStock(SocialState state, SocialState.Resource resource) { return state.patches().stream().filter(p -> p.resource() == resource).mapToLong(SocialState.Patch::remaining).sum(); }
    private static long percentile(long[] sorted, double quantile) { return sorted.length == 0 ? 0 : sorted[(int) Math.ceil(quantile * sorted.length) - 1]; }
    private static long gcMillis() { return ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum(); }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    record Options(int ticks, long seed, SettlementDynamics.Regime regime, Path output, Path resume,
                   int checkpointEvery, int paceMs) {
        static Options parse(String[] args) {
            Map<String, String> values = new HashMap<>();
            Set<String> allowed = Set.of("ticks", "seed", "regime", "out", "resume", "checkpoint-every", "pace-ms");
            for (int i = 0; i < args.length; i++) {
                String argument = args[i];
                if (!argument.startsWith("--")) throw new IllegalArgumentException("Expected --option: " + argument);
                int equals = argument.indexOf('=');
                String name = argument.substring(2, equals < 0 ? argument.length() : equals);
                if (!allowed.contains(name)) throw new IllegalArgumentException("Unknown option: " + name);
                String value = equals >= 0 ? argument.substring(equals + 1) : ++i < args.length ? args[i] : "";
                if (value.isBlank() || value.startsWith("--") || values.putIfAbsent(name, value) != null)
                    throw new IllegalArgumentException("Missing or repeated option: " + name);
            }
            if (values.containsKey("resume") && (values.containsKey("seed") || values.containsKey("regime")))
                throw new IllegalArgumentException("Resume preserves seed and regime; remove those options");
            int ticks = bounded(values, "ticks", 20000, 1, 1000000);
            long seed = Long.parseLong(values.getOrDefault("seed", "1"));
            var regime = SettlementDynamics.Regime.valueOf(values.getOrDefault("regime", "NORMAL").toUpperCase(Locale.ROOT));
            if (regime == SettlementDynamics.Regime.DISABLED) throw new IllegalArgumentException("Trial ecology must be enabled");
            return new Options(ticks, seed, regime, Path.of(values.getOrDefault("out", "runs/trial/current")),
                    values.containsKey("resume") ? Path.of(values.get("resume")) : null,
                    bounded(values, "checkpoint-every", 1000, 100, 100000), bounded(values, "pace-ms", 0, 0, 1000));
        }

        private static int bounded(Map<String, String> values, String key, int fallback, int min, int max) {
            int value = Integer.parseInt(values.getOrDefault(key, Integer.toString(fallback)));
            if (value < min || value > max) throw new IllegalArgumentException(key + " must be " + min + ".." + max);
            return value;
        }
    }
}
