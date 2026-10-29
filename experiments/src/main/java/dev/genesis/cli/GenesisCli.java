package dev.genesis.cli;

import dev.genesis.core.Simulation;
import dev.genesis.core.WorldState;
import dev.genesis.core.WorldState.AgentState;
import dev.genesis.core.WorldState.BuildingType;
import dev.genesis.core.WorldState.ResourceLedger;
import dev.genesis.persistence.StateStore;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Runs the same deterministic simulation used by adapters, without Minecraft. */
public final class GenesisCli {
    private static final String HELP = """
            Genesis Alpha 0.1 - deterministic, headless civilization simulation

            Usage: genesis [--seed LONG] [--population INT] [--ticks INT]
                           [--load PATH] [--save PATH] [--report PATH]

              --seed LONG       World seed; default 42
              --population INT  Initial resident count; default 10
              --ticks INT       Additional simulation ticks; default 4000 (zero is allowed)
              --load PATH       Resume a versioned JSON snapshot
              --save PATH       Write the final snapshot as UTF-8 JSON
              --report PATH     Write CSV metrics at the initial tick and every subsequent tick
              --help            Show this help

            --load cannot be combined with --seed or --population.
            Reusing --load's path for --save replaces it only after a successful run.
            CSV report paths must differ from snapshot paths.

            Experimental V3 synthetic training: genesis train-physical-v3 --help
            Separate V3 residual experiment: genesis train-physical-v3-residual --help
            Fixed step-world supply experiment: genesis train-physical-v3-supply --help
            Seen-world geometry diagnosis: genesis probe-physical-v3-geometry --help

            Examples:
              genesis --seed 42 --ticks 4000 --save saves/alpha.json --report reports/alpha.csv
              genesis --load saves/alpha.json --ticks 1000 --save saves/alpha.json
            """;

    private GenesisCli() { }

    public static void main(String[] args) {
        int result = run(args, System.out, System.err);
        if (result != 0) {
            System.exit(result);
        }
    }

    /** Returns a process-style exit code so callers and tests do not need a subprocess. */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length > 0 && args[0].equals("train-physical-v3-supply"))
                return dev.genesis.ai.PhysicalAgentSupplyTrainingV3.run(java.util.Arrays.copyOfRange(args, 1, args.length), out);
            if (args.length > 0 && args[0].equals("probe-physical-v3-geometry"))
                return dev.genesis.ai.PhysicalAgentGeometryProbeV3.run(java.util.Arrays.copyOfRange(args, 1, args.length), out);
            if (args.length > 0 && args[0].equals("train-physical-v3-residual"))
                return dev.genesis.ai.PhysicalAgentResidualTrainingV3.run(java.util.Arrays.copyOfRange(args, 1, args.length), out);
            if (args.length > 0 && args[0].equals("train-physical-v3"))
                return dev.genesis.ai.PhysicalAgentTrainingV3.run(java.util.Arrays.copyOfRange(args, 1, args.length), out);
            Options options = Options.parse(args);
            if (options.help()) {
                out.print(HELP);
                return 0;
            }
            Simulation simulation = options.load() == null
                    ? Simulation.create(options.seed(), options.population())
                    : Simulation.restore(StateStore.load(options.load()));
            long startedAt = simulation.state().tick();
            if (options.report() == null) {
                simulation.advance(options.ticks());
            } else {
                writeReport(options.report(), simulation, options.ticks());
            }
            WorldState state = simulation.state();
            if (options.save() != null) {
                StateStore.save(options.save(), state);
            }
            summarize(state, startedAt, out);
            if (options.save() != null) {
                out.println("Snapshot: " + options.save().toAbsolutePath().normalize());
            }
            if (options.report() != null) {
                out.println("CSV report: " + options.report().toAbsolutePath().normalize());
            }
            return 0;
        } catch (IllegalArgumentException | IOException exception) {
            err.println("Genesis: " + exception.getMessage());
            err.println("Use --help for usage.");
            return 2;
        }
    }

    private static void summarize(WorldState state, long startedAt, PrintStream out) {
        Metrics metrics = Metrics.of(state);
        out.printf(Locale.ROOT, "Genesis Alpha 0.1 | seed=%d | tick=%d (+%d)%n",
                state.seed(), state.tick(), state.tick() - startedAt);
        out.printf(Locale.ROOT, "Population: %d registered, %d alive | houses=%d | farms=%d | shelter=%d%n",
                metrics.population(), metrics.alive(), metrics.houses(), metrics.farms(), metrics.capacity());
        out.printf(Locale.ROOT, "Shared stocks: wood=%d, food=%d, water=%d%n",
                metrics.wood(), metrics.food(), metrics.water());
        out.printf(Locale.ROOT, "Mean needs (alive): hunger=%.2f, thirst=%.2f, fatigue=%.2f | health=%.2f%n",
                metrics.hunger(), metrics.thirst(), metrics.fatigue(), metrics.health());
        if (state.settlement().construction() != null) {
            var project = state.settlement().construction();
            out.printf(Locale.ROOT, "Construction: %s, labor=%d/%d, reserved wood=%d%n",
                    project.type(), project.laborDone(), project.type().laborCost(), project.woodReserved());
        }
        ResourceLedger ledger = state.ledger();
        out.printf(Locale.ROOT, "Resource ledger: wood harvested=%d, construction=%d; "
                        + "food harvested=%d, produced=%d, consumed=%d; "
                        + "water collected=%d, consumed=%d, farming=%d%n",
                ledger.woodHarvested(), ledger.woodUsedForConstruction(), ledger.foodHarvested(),
                ledger.foodProduced(), ledger.foodConsumed(), ledger.waterCollected(),
                ledger.waterConsumed(), ledger.waterUsedForFarming());
        out.println("Residents and current decisions (up to 20):");
        state.agents().stream().limit(20).forEach(agent -> out.printf(Locale.ROOT,
                "  %s [%s] @(%d,%d): %s - %s%n", agent.name(), agent.id(),
                agent.position().x(), agent.position().z(), agent.task(), agent.lastDecision()));
        out.println("Recent history (up to 8):");
        state.history().stream().skip(Math.max(0, state.history().size() - 8)).forEach(event ->
                out.printf(Locale.ROOT, "  t=%d %s: %s%n", event.tick(), event.type(), event.details()));
    }

    private static void writeReport(Path path, Simulation simulation, int ticks) throws IOException {
        Path destination = path.toAbsolutePath().normalize();
        Files.createDirectories(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".genesis-report-", ".tmp");
        try {
            try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                writer.write("tick,population,alive,houses,farms,shelter_capacity,wood,food,water,"
                        + "mean_hunger,mean_thirst,mean_fatigue,mean_health");
                writer.newLine();
                writeMetrics(writer, simulation.state());
                for (int i = 0; i < ticks; i++) {
                    simulation.tick();
                    writeMetrics(writer, simulation.state());
                }
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writeMetrics(BufferedWriter writer, WorldState state) throws IOException {
        Metrics metrics = Metrics.of(state);
        writer.write(String.format(Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d,%d,%.6f,%.6f,%.6f,%.6f",
                state.tick(), metrics.population(), metrics.alive(), metrics.houses(), metrics.farms(),
                metrics.capacity(), metrics.wood(), metrics.food(), metrics.water(), metrics.hunger(),
                metrics.thirst(), metrics.fatigue(), metrics.health()));
        writer.newLine();
    }

    private record Metrics(int population, int alive, long houses, long farms, int capacity,
                           int wood, int food, int water, double hunger, double thirst,
                           double fatigue, double health) {
        static Metrics of(WorldState state) {
            List<AgentState> alive = state.agents().stream().filter(agent -> agent.health() > 0).toList();
            var buildings = state.settlement().buildings();
            var stock = state.settlement().stock();
            return new Metrics(state.agents().size(), alive.size(),
                    buildings.stream().filter(building -> building.type() == BuildingType.HOUSE).count(),
                    buildings.stream().filter(building -> building.type() == BuildingType.FARM).count(),
                    buildings.stream().mapToInt(building -> building.type().capacity()).sum(),
                    stock.wood(), stock.food(), stock.water(),
                    alive.stream().mapToDouble(AgentState::hunger).average().orElse(0),
                    alive.stream().mapToDouble(AgentState::thirst).average().orElse(0),
                    alive.stream().mapToDouble(AgentState::fatigue).average().orElse(0),
                    alive.stream().mapToDouble(AgentState::health).average().orElse(0));
        }
    }

    private record Options(long seed, int population, int ticks, Path load, Path save, Path report, boolean help) {
        static Options parse(String[] args) {
            if (args.length == 1 && args[0].equals("--help")) {
                return new Options(42, 10, 4000, null, null, null, true);
            }
            Set<String> allowed = Set.of("--seed", "--population", "--ticks", "--load", "--save", "--report");
            Map<String, String> values = new HashMap<>();
            for (int i = 0; i < args.length; i++) {
                String option = args[i];
                String value;
                int equals = option.indexOf('=');
                if (equals >= 0) {
                    value = option.substring(equals + 1);
                    option = option.substring(0, equals);
                } else {
                    if (!allowed.contains(option)) {
                        throw new IllegalArgumentException("Unknown option: " + option);
                    }
                    if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                        throw new IllegalArgumentException("Missing value for " + option);
                    }
                    value = args[++i];
                }
                if (!allowed.contains(option)) {
                    throw new IllegalArgumentException("Unknown option: " + option);
                }
                if (value.isBlank()) {
                    throw new IllegalArgumentException("Missing value for " + option);
                }
                if (values.putIfAbsent(option, value) != null) {
                    throw new IllegalArgumentException("Repeated option: " + option);
                }
            }
            if (values.containsKey("--load")
                    && (values.containsKey("--seed") || values.containsKey("--population"))) {
                throw new IllegalArgumentException("--load cannot be combined with --seed or --population");
            }
            long seed = number(values, "--seed", 42);
            int population = integer(values, "--population", 10);
            int ticks = integer(values, "--ticks", 4000);
            if (population < 1) {
                throw new IllegalArgumentException("--population must be positive");
            }
            if (ticks < 0) {
                throw new IllegalArgumentException("--ticks must be zero or positive");
            }
            Path load = path(values, "--load");
            Path save = path(values, "--save");
            Path report = path(values, "--report");
            if (report != null && (sameFile(report, load) || sameFile(report, save))) {
                throw new IllegalArgumentException("--report must use a different file from --load and --save");
            }
            return new Options(seed, population, ticks, load, save, report, false);
        }

        private static Path path(Map<String, String> values, String option) {
            return values.containsKey(option) ? Path.of(values.get(option)).toAbsolutePath().normalize() : null;
        }

        private static boolean sameFile(Path first, Path second) {
            if (second == null) {
                return false;
            }
            if (first.equals(second)) {
                return true;
            }
            try {
                return Files.exists(first) && Files.exists(second) && Files.isSameFile(first, second);
            } catch (IOException exception) {
                throw new IllegalArgumentException("Cannot compare output paths: " + exception.getMessage(), exception);
            }
        }

        private static int integer(Map<String, String> values, String option, int defaultValue) {
            long value = number(values, option, defaultValue);
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(option + " is outside the 32-bit integer range");
            }
            return (int) value;
        }

        private static long number(Map<String, String> values, String option, long defaultValue) {
            if (!values.containsKey(option)) {
                return defaultValue;
            }
            try {
                return Long.parseLong(values.get(option));
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException(option + " requires an integer, got: " + values.get(option));
            }
        }
    }
}
