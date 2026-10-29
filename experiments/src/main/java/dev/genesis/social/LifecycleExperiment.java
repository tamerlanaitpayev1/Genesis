package dev.genesis.social;

import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.FamilyFormation;
import dev.genesis.core.biology.Genotype;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.persistence.SocialStateStore;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Explicit family proposals in a real social run; gathering, delivery, consumption and aging run
 * through the ordinary engine. The controller never creates items, changes profiles or revives actors.
 */
public final class LifecycleExperiment {
    private static final int FOUNDERS = 10;
    private static final SocialState.ForagingPolicy FORAGING_POLICY = SocialState.ForagingPolicy.KNOWN_RESERVE_V1;
    private static final int SEARCH_TICKS = 120;
    private static final FamilyFormation.Consent FREE = new FamilyFormation.Consent(true, true, true, false, true);
    private static final String HELP = """
            Genesis bounded lifecycle experiment (CPU, offline).
            Usage: lifecycleExperiment [--seeds CSV] [--out DIRECTORY]
            Defaults: seeds=1,2,3,4; out=runs/lifecycle/generations.
            At most four distinct seeds; at most 600 ticks per scenario plus a save/resume comparison.
            Explicit adult family plans; real autonomous care, stock accounting and calendar progression.
            One tick per game month is an accelerated demonstration, not human physiology.
            A second biological generation is attempted only when the grown child's teaching linkage
            and functions are compatible. Failure or death is recorded, never repaired by the controller.
            No cloud, downloads, trained AI or Minecraft worlds.
            """;

    private LifecycleExperiment() { }

    public static void main(String[] args) {
        int result = run(args, System.out, System.err);
        if (result != 0) System.exit(result);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length == 1 && args[0].equals("--help")) { out.print(HELP); return 0; }
            Options options = Options.parse(args);
            Path output = options.output().toAbsolutePath().normalize();
            Files.createDirectories(output);
            Files.writeString(output.resolve("summary.json"), "{\"status\":\"running\"}\n", StandardCharsets.UTF_8);
            List<SocialObserverReport.Snapshot> frames = new ArrayList<>();
            List<Result> results = new ArrayList<>();
            StringBuilder metrics = new StringBuilder("seed,stage,tick,month,registered,alive,births,deaths,food_consumed,water_consumed,conservation_verified,resume_equivalent\n");
            StringBuilder families = new StringBuilder("seed,child,caregivers,genetic_contributors,gestational,birth_month,care_since_month,adopted\n");
            StringBuilder plans = new StringBuilder("seed,plan,route,created_month,due_month,status,child,resolved_month,resolution\n");
            for (long seed : options.seeds()) {
                Result result = evaluate(seed, output, frames, metrics);
                results.add(result);
                var state = SocialStateStore.load(output.resolve("seed-" + seed + "-final.json"));
                for (var family : state.lifecycle().families())
                    row(families, seed, family.childId(), family.caregiverIds(), family.geneticContributorIds(),
                            family.gestationalId(), family.birthMonth(), family.careSinceMonth(), family.adopted());
                for (var plan : state.lifecycle().plans())
                    row(plans, seed, plan.proposal().id(), plan.proposal().route(), plan.createdMonth(),
                            plan.dueMonth(), plan.status(), plan.childId(), plan.resolvedMonth(), plan.resolution());
                out.println("seed=" + seed + " outcome=" + result.outcome() + " births=" + result.births()
                        + " balance=PASS resume=PASS replay=PASS");
            }
            Files.writeString(output.resolve("metrics.csv"), metrics, StandardCharsets.UTF_8);
            Files.writeString(output.resolve("families.csv"), families, StandardCharsets.UTF_8);
            Files.writeString(output.resolve("plans.csv"), plans, StandardCharsets.UTF_8);
            SocialObserverReport.writeNamed(output, frames);
            String observations = String.join(",", results.stream().map(result ->
                    "{\"seed\":" + result.seed() + ",\"outcome\":\"" + result.outcome()
                            + "\",\"births\":" + result.births() + ",\"registered\":" + result.registered()
                            + ",\"alive\":" + result.alive() + ",\"ticks\":" + result.ticks() + "}").toList());
            String summary = """
                    {"status":"complete","experiment":"lifecycle-controlled-v1","initial_residents":10,
                    "ticks_per_month":1,"planned_wait_months":9,"age_limit_months":1200,
                    "controller":"explicit-family-proposals-autonomous-resource-care",
                    "foraging_policy":"%s",
                    "autonomous_partner_selection":false,"clinical_model":false,
                    "cloud_spend_usd":0,"minecraft_integration":false,"neural_network":false,
                    "conservation_verified":true,"disk_resume_equivalent":true,"duplicate_replay_unchanged":true,
                    "maximum_registered_residents":32,"results":%s,
                    "limitations":["Finite food and water, no resource renewal.",
                    "Registered resident IDs include the deceased and are never reused.",
                    "Accelerated calendar and stage transition are experimental rules.",
                    "Unsupported teaching linkage can block a second genetic generation.",
                    "Family proposals and approvals are supplied explicitly, not invented by AI."]}
                    """.formatted(FORAGING_POLICY.name(), "[" + observations + "]");
            Files.writeString(output.resolve("summary.json"), summary, StandardCharsets.UTF_8);
            out.println("Artifacts: " + output);
            return 0;
        } catch (IllegalArgumentException | IOException exception) {
            err.println("Genesis lifecycle experiment: " + exception.getMessage());
            err.println("Use --help for bounded options.");
            return 2;
        }
    }

    private static Result evaluate(long seed, Path output, List<SocialObserverReport.Snapshot> frames,
                                   StringBuilder metrics) throws IOException {
        Run run = new Run(seed, output, frames, metrics);
        run.advance(80); // Real gathering before the researcher enables calendar/family operations.
        var config = new LifecycleState.Config(1, 9, 1200);
        run.whole.configureLifecycle(config);
        run.resumed.configureLifecycle(config);
        run.capture("initial");
        int[] firstPair = awaitPair(run, -1, Set.of());
        String outcome = "NO_SUPPORTED_FIRST_PAIR";
        if (firstPair != null) {
            var first = run.submit(firstPair);
            run.advance(4);
            run.checkpoint("first-pending");
            run.advance(5);
            run.capture("first-resolution");
            var firstPlan = findPlan(run.whole.state(), first.id());
            outcome = "FIRST_PLAN_" + firstPlan.status();
            if (firstPlan.status() == LifecycleState.Status.BORN) {
                int childId = firstPlan.childId();
                run.advance(BiologicalProfile.ADULT_AGE_MONTHS);
                run.checkpoint("child-adult");
                var child = run.whole.state().residents().get(childId);
                if (!child.alive()) {
                    outcome = "CHILD_DIED";
                } else {
                    int[] secondPair = awaitPair(run, childId, Set.of(firstPair[0], firstPair[1]));
                    outcome = "NO_SUPPORTED_SECOND_PAIR";
                    if (secondPair != null) {
                        var second = run.submit(secondPair);
                        run.advance(4);
                        run.checkpoint("second-pending");
                        run.advance(5);
                        run.capture("second-resolution");
                        outcome = findPlan(run.whole.state(), second.id()).status() == LifecycleState.Status.BORN
                                ? "TWO_GENETIC_GENERATIONS" : "SECOND_PLAN_" + findPlan(run.whole.state(), second.id()).status();
                    }
                }
            }
        }
        run.advance(24);
        run.checkpoint("final");
        var state = run.whole.state();
        return new Result(seed, outcome, births(state), state.residents().size(), alive(state), state.tick());
    }

    private static int[] awaitPair(Run run, int requiredChild, Set<Integer> excluded) {
        // Input eligibility is inspected by the experimental controller, not an omniscient NPC.
        for (int waited = 0; waited <= SEARCH_TICKS; waited++) {
            var residents = run.whole.state().residents();
            for (var ova : residents) {
                if (!canContribute(ova, true)) continue;
                for (var sperm : residents) {
                    if (ova.id() == sperm.id() || !canContribute(sperm, false)) continue;
                    if (requiredChild >= 0 && ova.id() != requiredChild && sperm.id() != requiredChild) continue;
                    if (excluded.contains(ova.id()) || excluded.contains(sperm.id())) continue;
                    if (ova.inventory().food() + sperm.inventory().food() < 2
                            || ova.inventory().water() + sperm.inventory().water() < 2) continue;
                    return new int[]{ova.id(), sperm.id()};
                }
            }
            if (waited != SEARCH_TICKS) run.advance(1);
        }
        return null;
    }

    private static boolean canContribute(SocialState.Resident resident, boolean ova) {
        var profile = resident.biology();
        if (!resident.alive() || !profile.isAdult()) return false;
        return ova
                ? profile.familyFunctionIndices().ova() > 0 && profile.familyFunctionIndices().gestation() > 0
                    && profile.genotype().xLinkedMarker().chromosomes() == Genotype.Chromosomes.XX
                : profile.familyFunctionIndices().sperm() > 0
                    && profile.genotype().xLinkedMarker().chromosomes() == Genotype.Chromosomes.XY;
    }

    private static LifecycleState.Plan findPlan(SocialState state, long id) {
        return state.lifecycle().plans().stream().filter(p -> p.proposal().id() == id).findFirst().orElseThrow();
    }

    private static long births(SocialState state) {
        return state.lifecycle().plans().stream().filter(p -> p.status() == LifecycleState.Status.BORN).count();
    }

    private static long alive(SocialState state) {
        return state.residents().stream().filter(SocialState.Resident::alive).count();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private static void row(StringBuilder target, Object... fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) target.append(',');
            target.append('"').append(String.valueOf(fields[i]).replace("\"", "\"\"")).append('"');
        }
        target.append('\n');
    }

    private record Result(long seed, String outcome, long births, int registered, long alive, long ticks) { }

    private static final class Run {
        final long seed;
        final Path output;
        final List<SocialObserverReport.Snapshot> frames;
        final StringBuilder metrics;
        final SocialSimulation whole;
        SocialSimulation resumed;

        Run(long seed, Path output, List<SocialObserverReport.Snapshot> frames, StringBuilder metrics) {
            this.seed = seed; this.output = output; this.frames = frames; this.metrics = metrics;
            whole = SocialSimulation.create(seed, FOUNDERS, SocialState.Condition.ABUNDANT, true, FORAGING_POLICY);
            resumed = SocialSimulation.create(seed, FOUNDERS, SocialState.Condition.ABUNDANT, true, FORAGING_POLICY);
        }

        void advance(int ticks) {
            if (whole.state().tick() + ticks > 600) throw new IllegalArgumentException("Scenario budget exceeded");
            whole.advance(ticks); resumed.advance(ticks);
            require(whole.state().equals(resumed.state()), "Continuation diverged");
        }

        LifecycleState.Proposal submit(int[] pair) {
            long id = whole.state().lifecycle().nextPlanId();
            var proposal = new LifecycleState.Proposal(id, FamilyFormation.Route.BIOLOGICAL,
                    List.of(pair[0], pair[1]), pair[0], pair[1], pair[0], -1,
                    List.of(new LifecycleState.Agreement(pair[0], FREE), new LifecycleState.Agreement(pair[1], FREE)));
            var outcome = whole.submitFamily(proposal);
            require(outcome.equals(resumed.submitFamily(proposal)), "Family submission differs");
            require(outcome == LifecycleState.Submission.QUEUED, "Selected family proposal rejected: " + outcome);
            var before = whole.state();
            require(whole.submitFamily(proposal) == LifecycleState.Submission.DUPLICATE, "Family replay was accepted");
            require(before.equals(whole.state()), "Family replay changed state");
            return proposal;
        }

        void checkpoint(String stage) throws IOException {
            Path file = output.resolve("seed-" + seed + "-" + stage + ".json");
            SocialStateStore.save(file, resumed.state());
            resumed = SocialSimulation.restore(SocialStateStore.load(file));
            require(whole.state().equals(resumed.state()), "Checkpoint changed state");
            for (var plan : whole.state().lifecycle().plans()) {
                var before = resumed.state();
                require(resumed.submitFamily(plan.proposal()) == LifecycleState.Submission.DUPLICATE,
                        "Persisted family replay was accepted");
                require(before.equals(resumed.state()), "Persisted replay changed state");
            }
            capture(stage);
        }

        void capture(String stage) {
            var state = whole.state();
            SocialSimulation.restore(state); // Includes quantitative resource and lifecycle consistency.
            require(state.equals(resumed.state()), "Snapshot divergence");
            String label = switch (stage) {
                case "initial" -> "Начало календаря";
                case "first-pending" -> "Первый семейный план";
                case "first-resolution" -> "Итог первого плана";
                case "child-adult" -> "После периода взросления";
                case "second-pending" -> "План следующего поколения";
                case "second-resolution" -> "Итог второго плана";
                case "final" -> "Конечное состояние";
                default -> stage;
            };
            frames.add(new SocialObserverReport.Snapshot("seed " + seed + " · " + label
                    + " · месяц " + state.lifecycle().month(), state));
            row(metrics, seed, stage, state.tick(), state.lifecycle().month(), state.residents().size(),
                    alive(state), births(state), state.lifecycle().deaths().size(),
                    state.ledger().foodConsumed(), state.ledger().waterConsumed(), true, true);
        }
    }

    record Options(List<Long> seeds, Path output) {
        static Options parse(String[] args) {
            List<Long> seeds = List.of(1L, 2L, 3L, 4L);
            Path output = Path.of("runs/lifecycle/generations");
            Set<String> seen = new HashSet<>();
            for (int index = 0; index < args.length; index++) {
                String key = args[index], value;
                int equal = key.indexOf('=');
                if (equal >= 0) { value = key.substring(equal + 1); key = key.substring(0, equal); }
                else {
                    if (++index >= args.length) throw new IllegalArgumentException("Missing option value");
                    value = args[index];
                }
                if (!seen.add(key) || value.isBlank()) throw new IllegalArgumentException("Duplicate/empty option");
                switch (key) {
                    case "--out" -> output = Path.of(value);
                    case "--seeds" -> {
                        String[] parts = value.split(",", -1);
                        if (parts.length < 1 || parts.length > 4) throw new IllegalArgumentException("Expected 1..4 seeds");
                        List<Long> parsed = new ArrayList<>();
                        for (String part : parts) parsed.add(Long.parseLong(part.trim()));
                        if (new HashSet<>(parsed).size() != parsed.size()) throw new IllegalArgumentException("Repeated seed");
                        seeds = List.copyOf(parsed);
                    }
                    default -> throw new IllegalArgumentException("Unknown option: " + key);
                }
            }
            return new Options(seeds, output);
        }
    }
}
