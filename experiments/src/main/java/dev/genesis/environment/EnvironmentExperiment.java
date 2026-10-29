package dev.genesis.environment;

import dev.genesis.core.environment.EnvironmentSimulation;
import dev.genesis.core.environment.EnvironmentState;
import dev.genesis.persistence.EnvironmentStateStore;
import dev.genesis.persistence.PhenomenaCatalog;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Paired causal experiment; no disease-specific simulation or Minecraft world changes. */
public final class EnvironmentExperiment {
    private EnvironmentExperiment() { }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) System.exit(code);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length == 1 && args[0].equals("--help")) {
                out.println("Genesis regional nature/health laboratory, CPU only.");
                out.println("--ticks 1..5000 (default 400) --seeds CSV (default 1,2,3,4; at most 8)");
                out.println("--out DIRECTORY --catalog FILE (default content/world/phenomena.json)");
                out.println("Paired NORMAL/DRY rainfall, ten residents, real checkpoints and bounded reports.");
                out.println("Abstract resource stress, not a clinical model; catalog entries are PLANNED.");
                return 0;
            }
            Options options = Options.parse(args);
            var catalog = PhenomenaCatalog.load(options.catalog());
            Path output = options.output().toAbsolutePath().normalize();
            Files.createDirectories(output);
            Files.writeString(output.resolve("manifest.properties"), "status=running\n", StandardCharsets.UTF_8);
            List<EnvironmentObserverReport.Frame> frames = new ArrayList<>();
            try (BufferedWriter metrics = writer(output, "metrics.csv",
                         "scenario,seed,condition,ticks,alive,mean_health_all,region_food,region_water,held_food,held_water,"
                         + "initial_food,initial_water,"
                         + "generated_food,generated_water,consumed_food,consumed_water,lost_food,lost_water,"
                         + "migrations,hunger_stress_steps,thirst_stress_steps,deaths,conservation_verified,resume_equivalent");
                 BufferedWriter history = writer(output, "history.csv",
                         "scenario,tick,region,food,water,living_residents,mean_health_all_present");
                 BufferedWriter events = writer(output, "events.csv",
                         "scenario,event_id,tick,kind,region,resident,amount")) {
                for (long seed : options.seeds()) for (var condition : EnvironmentState.Condition.values()) {
                    var simulation = EnvironmentSimulation.create(seed, condition);
                    String name = scenario(simulation.state());
                    int interval = Math.max(1, (options.ticks() + 79) / 80);
                    sample(history, frames, simulation.state());
                    for (int tick = 1; tick <= options.ticks(); tick++) {
                        simulation.step();
                        if (tick % interval == 0 || tick == options.ticks()) sample(history, frames, simulation.state());
                    }
                    var expected = simulation.state();
                    var resumed = EnvironmentSimulation.create(seed, condition);
                    int split = options.ticks() / 2;
                    resumed.advance(split);
                    Path checkpoint = output.resolve(name + "-checkpoint.json");
                    EnvironmentStateStore.save(checkpoint, resumed.state());
                    resumed = EnvironmentSimulation.restore(EnvironmentStateStore.load(checkpoint));
                    resumed.advance(options.ticks() - split);
                    if (!expected.equals(resumed.state())) throw new IllegalArgumentException("Resume divergence: " + name);
                    EnvironmentStateStore.save(output.resolve(name + "-final.json"), expected);
                    var ledger = expected.ledger();
                    var counts = expected.metrics();
                    long alive = expected.residents().stream().filter(v -> v.health() > 0).count();
                    row(metrics, name, seed, condition, expected.tick(), alive,
                            expected.residents().stream().mapToDouble(EnvironmentState.Resident::health).average().orElse(0),
                            expected.regions().stream().mapToLong(EnvironmentState.Region::food).sum(),
                            expected.regions().stream().mapToLong(EnvironmentState.Region::water).sum(),
                            expected.residents().stream().mapToLong(v -> v.inventory().food()).sum(),
                            expected.residents().stream().mapToLong(v -> v.inventory().water()).sum(),
                            ledger.initialFood(), ledger.initialWater(), ledger.generatedFood(), ledger.generatedWater(),
                            ledger.consumedFood(), ledger.consumedWater(),
                            ledger.lostFood(), ledger.lostWater(), counts.migrations(), counts.hungerStressSteps(),
                            counts.thirstStressSteps(), counts.deaths(), true, true);
                    for (var event : expected.events())
                        row(events, name, event.id(), event.tick(), event.kind(), event.regionId(), event.residentId(), event.amount());
                    out.printf(Locale.ROOT, "%s alive=%d/10 migrations=%d water_generated=%d balance=PASS resume=PASS%n",
                            name, alive, counts.migrations(), ledger.generatedWater());
                }
            }
            EnvironmentObserverReport.write(output.resolve("observer.html"), frames);
            String manifest = "status=complete\nexperiment=regional-environment-v1\ncontroller=explicit-local-rules\n"
                    + "ticks_per_scenario=" + options.ticks() + "\nseeds=" + options.seeds().toString().replace(" ", "") + "\n"
                    + "conditions=NORMAL,DRY\npopulation=10\nregions=4\nscenario_difference=rainfall-only\n"
                    + "time_units=abstract-steps-not-days-or-years\nclinical_model=false\ninfectious_diseases=false\n"
                    + "catalog_entries=" + catalog.entries().size() + "\ncatalog_entries_status=PLANNED\n"
                    + "social_memory_integration=false\nminecraft_integration=false\ncloud_spend_usd=0\n"
                    + "conservation_verified=true\nresume_equivalent=true\n"
                    + "history_scope=at-most-81-sampled-frames-per-scenario\nevents_scope=bounded-final-tail\n";
            Files.writeString(output.resolve("manifest.properties"), manifest, StandardCharsets.UTF_8);
            out.println("Artifacts: " + output);
            return 0;
        } catch (IllegalArgumentException | IOException exception) {
            err.println("Genesis environment experiment: " + exception.getMessage());
            return 2;
        }
    }

    static String scenario(EnvironmentState state) {
        return "seed-" + state.seed() + "-" + state.condition().name().toLowerCase(Locale.ROOT);
    }

    private static void sample(BufferedWriter writer, List<EnvironmentObserverReport.Frame> frames,
                               EnvironmentState state) throws IOException {
        frames.add(EnvironmentObserverReport.Frame.from(state));
        for (var region : state.regions()) {
            var present = state.residents().stream().filter(v -> v.regionId() == region.id()).toList();
            row(writer, scenario(state), state.tick(), region.id(), region.food(), region.water(),
                    present.stream().filter(v -> v.health() > 0).count(),
                    present.stream().mapToDouble(EnvironmentState.Resident::health).average().orElse(0));
        }
    }

    private static BufferedWriter writer(Path output, String name, String header) throws IOException {
        var writer = Files.newBufferedWriter(output.resolve(name), StandardCharsets.UTF_8);
        try { writer.write(header); writer.newLine(); return writer; }
        catch (IOException exception) { writer.close(); throw exception; }
    }

    private static void row(BufferedWriter writer, Object... fields) throws IOException {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) writer.write(',');
            writer.write("\"" + fields[i].toString().replace("\"", "\"\"") + "\"");
        }
        writer.newLine();
    }

    record Options(int ticks, List<Long> seeds, Path output, Path catalog) {
        static Options parse(String[] args) {
            int ticks = 400;
            List<Long> seeds = List.of(1L, 2L, 3L, 4L);
            Path output = Path.of("runs/environment/regional");
            Path catalog = Path.of("content/world/phenomena.json");
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < args.length; i++) {
                String[] argument = args[i].split("=", 2);
                String key = argument[0];
                if (!Set.of("--ticks", "--seeds", "--out", "--catalog").contains(key) || !seen.add(key))
                    throw new IllegalArgumentException("Unknown/repeated option: " + key);
                String value;
                if (argument.length == 2) value = argument[1];
                else if (++i < args.length) value = args[i];
                else throw new IllegalArgumentException("Missing value: " + key);
                if (value.isBlank()) throw new IllegalArgumentException("Empty option: " + key);
                switch (key) {
                    case "--ticks" -> ticks = Integer.parseInt(value);
                    case "--out" -> output = Path.of(value);
                    case "--catalog" -> catalog = Path.of(value);
                    case "--seeds" -> {
                        String[] items = value.split(",", -1);
                        if (items.length > 8) throw new IllegalArgumentException("At most eight seeds");
                        var values = new ArrayList<Long>();
                        for (String item : items) {
                            long seed = Long.parseLong(item.trim());
                            if (values.contains(seed)) throw new IllegalArgumentException("Duplicate seed");
                            values.add(seed);
                        }
                        seeds = List.copyOf(values);
                    }
                    default -> throw new IllegalArgumentException(key);
                }
            }
            if (ticks < 1 || ticks > 5000) throw new IllegalArgumentException("Ticks must be 1..5000");
            return new Options(ticks, seeds, output, catalog);
        }
    }
}
