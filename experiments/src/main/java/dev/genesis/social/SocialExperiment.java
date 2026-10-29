package dev.genesis.social;

import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.persistence.SocialStateStore;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Reproducible observations of an explicitly rule-based social laboratory, with paired ablations. */
public final class SocialExperiment {
    private static final int POPULATION = 10;
    private static final String HELP = """
            Genesis ten-stranger social laboratory (CPU only).
            Usage: socialExperiment [--ticks INT] [--seeds CSV] [--out DIRECTORY] [--foraging-policy legacy|known-reserve]
            Defaults: ticks=1000, seeds=1,2,3,4, out=runs/social/ten-strangers, foraging-policy=known-reserve.
            Ticks: 1..10000; seeds: 1..8 distinct signed 64-bit integers.
            Each seed runs ABUNDANT/SCARCE resources and memory on/off.
            At most 160000 scenario ticks; every scenario also verifies a real save/resume.
            Output includes an offline experiment.html index, initial/final observers, metrics, residents, beliefs, relationships,
            local knowledge, personal memories, biology profiles, a bounded decision trace, complete event logs,
            and actual initial, midpoint and final snapshots. Initial and midpoint files are read for replay verification.
            Existing nonempty output directories are rejected; choose a new --out for each run.
            This is a hand-coded behavioral baseline, not LLM inference or RL training.
            No network, cloud, downloads or Minecraft worlds are used.
            """;

    private SocialExperiment() { }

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
            try (var existing = Files.list(output)) {
                if (existing.findAny().isPresent())
                    throw new IOException("Output directory already contains files; choose a new --out directory");
            }
            // Exclusive claim also prevents two launchers racing for the same empty directory.
            Files.writeString(output.resolve("manifest.properties"), "status=running\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW);
            List<SocialState> finalStates = new ArrayList<>();
            List<SocialState> initialStates = new ArrayList<>();
            try (Reports reports = new Reports(output)) {
                for (long seed : options.seeds()) {
                    for (SocialState.Condition condition : SocialState.Condition.values()) {
                        for (boolean memory : List.of(true, false)) {
                            String scenario = scenario(seed, condition, memory);
                            Evaluation evaluation = evaluate(seed, condition, memory, options.foragingPolicy(), options.ticks(),
                                    output.resolve(scenario + "-initial.json"), output.resolve(scenario + "-checkpoint.json"), reports.eventLog);
                            SocialState state = evaluation.finalState();
                            SocialStateStore.save(output.resolve(scenario + "-final.json"), state);
                            reports.write(scenario, state);
                            finalStates.add(state);
                            initialStates.add(evaluation.initialState());
                            out.printf(Locale.ROOT, "%s policy=%s alive=%d/%d trades=%d gifts=%d refusals=%d "
                                            + "conservation=PASS resume=PASS%n", scenario, state.foragingPolicy(), alive(state), POPULATION,
                                    state.metrics().trades(), state.metrics().gifts(), state.metrics().refusals());
                        }
                    }
                }
            }
            SocialObserverReport.write(output, finalStates);
            ReportFiles.write(output.resolve("initial-observer.html"), SocialObserverReport.render(initialStates));
            ReportFiles.write(output.resolve("experiment.html"), SocialExperimentIndex.render(initialStates, finalStates));
            Files.writeString(output.resolve("manifest.properties"), manifest(options), StandardCharsets.UTF_8);
            out.println("Artifacts: " + output);
            out.println("Start here: " + output.resolve("experiment.html"));
            out.println("Different outcomes are observations, not proof of human psychology or learned social institutions.");
            return 0;
        } catch (IllegalArgumentException | IllegalStateException | IOException exception) {
            err.println("Genesis social experiment: " + exception.getMessage());
            err.println("Use --help for bounded options.");
            return 2;
        }
    }

    private record Evaluation(SocialState initialState, SocialState finalState) { }

    private static Evaluation evaluate(long seed, SocialState.Condition condition, boolean memory,
                                      SocialState.ForagingPolicy foragingPolicy, int ticks, Path initialFile,
                                      Path checkpoint, SocialEventLog eventLog) throws IOException {
        SocialSimulation continuous = SocialSimulation.create(seed, POPULATION, condition, memory, foragingPolicy);
        SocialState initial = continuous.state();
        // Capture the actual pre-step state, not a later reconstruction of what the factory might have produced.
        SocialStateStore.save(initialFile, initial);
        SocialState diskInitial = SocialStateStore.load(initialFile);
        if (!initial.equals(diskInitial)) throw new IllegalArgumentException("Initial snapshot changed during disk round trip");
        eventLog.begin(scenario(seed, condition, memory), 1);
        eventLog.append(continuous.recentEvents());
        for (int step = 0; step < ticks; step++) {
            continuous.tick();
            eventLog.append(continuous.recentEvents());
        }
        SocialState expected = continuous.state();
        eventLog.verifyThrough(expected.nextEventId());
        SocialSimulation.restore(expected); // Revalidates resource accounting and references.
        int split = ticks / 2;
        SocialSimulation resumed = SocialSimulation.restore(diskInitial);
        resumed.advance(split);
        SocialStateStore.save(checkpoint, resumed.state());
        resumed = SocialSimulation.restore(SocialStateStore.load(checkpoint));
        resumed.advance(ticks - split);
        if (!expected.equals(resumed.state())) {
            throw new IllegalArgumentException("Save/resume divergence for " + scenario(seed, condition, memory));
        }
        return new Evaluation(initial, expected);
    }

    private static String scenario(long seed, SocialState.Condition condition, boolean memory) {
        return "seed-" + seed + "-" + condition.name().toLowerCase(Locale.ROOT) + "-memory-" + (memory ? "on" : "off");
    }

    private static long alive(SocialState state) {
        return state.residents().stream().filter(resident -> resident.health() > 0).count();
    }

    private static String manifest(Options options) {
        return "status=complete\n"
                + "experiment=ten-strangers-social-laboratory-v4\n"
                + "controller=hand-coded-local-decision-rules\n"
                + "learning=bounded-evidence-memory-updates-only\n"
                + "neural_network=false\nllm=false\nreinforcement_learning=false\n"
                + "minecraft_integration=false\ncloud_spend_usd=0\n"
                + "population=" + POPULATION + "\n"
                + "foraging_policy=" + options.foragingPolicy() + "\n"
                + "ticks_per_scenario=" + options.ticks() + "\n"
                + "seeds=" + options.seeds().stream().map(String::valueOf).collect(Collectors.joining(",")) + "\n"
                + "conditions=ABUNDANT,SCARCE\nmemory_modes=on,off\n"
                + "comparison=paired-seed-and-resource-condition\n"
                + "memory_ablation=disables-persistent-social-experience-not-immediate-senses-or-local-resource-map\n"
                + "resource_model=finite-local-food-and-water-patches-no-renewal\n"
                + "social_initialization=strangers-neutral-beliefs-no-assigned-friends-enemies-leaders\n"
                + "event_report=complete-meaningful-events-from-start-contiguous-ids-verified\n"
                + "event_scope=engine-emitted-events-not-every-movement-or-decision\n"
                + "metrics_scope=cumulative-counters-plus-final-state\n"
                + "reports=experiment.html,initial-observer.html,observer.html,metrics.csv,residents.csv,profiles.csv,decisions.csv,decision-trace.csv,opinions.csv,relationships.csv,knowledge.csv,known-patches.csv,memories.csv,events.csv\n"
                + "observer_scope=separate-actual-initial-and-final-snapshots-plus-recorded-decision-tail-no-live-stream\n"
                + "initial_snapshot=actual-state-written-and-read-before-first-step\n"
                + "replay_path=initial-file-to-midpoint-file-to-final-exact-state-comparison\n"
                + "index_event_preview=last-" + SocialExperimentIndex.MAX_PREVIEW_EVENTS + "-engine-events-per-scenario-observer-only\n"
                + "scenario_roles=abundant-on-baseline,scarce-on-resource-stress,abundant-off-memory-control,scarce-off-stress-memory-control\n"
                + "biology=synthetic-adult-profiles-no-aging-births-or-clinical-model\n"
                + "autonomy=neutral-by-default-pressure-requires-explicit-intervention\n"
                + "decision_report=last-incoming-proposal-only-context-captured-at-decision\n"
                + "decision_trace=recorded-attempts-with-pre-action-context-not-inferred-success\n"
                + "decision_trace_entries_per_resident_cap=" + DecisionTrace.CAPACITY + "\n"
                + "decision_trace_used_by_policy=false\n"
                + "observer_network=false\n"
                + "checkpoint_schema=" + SocialStateStore.SCHEMA_VERSION + "\n"
                + "checkpoint_bytes_cap=" + SocialStateStore.MAX_BYTES + "\n"
                + "conservation_verified=true\nresume_equivalent=true\n"
                + "interpretation=outcomes-are-not-proof-of-human-psychology-consciousness-or-emergent-institutions\n";
    }

    private static String csv(Object value) {
        String text = String.valueOf(value);
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private static void row(BufferedWriter writer, Object... fields) throws IOException {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) writer.write(',');
            writer.write(csv(fields[i]));
        }
        writer.newLine();
    }

    private static final class Reports implements AutoCloseable {
        private final List<BufferedWriter> opened = new ArrayList<>();
        private final BufferedWriter metrics, residents, profiles, decisions, decisionTrace, opinions, relationships, knowledge, knownPatches, memories;
        private final SocialEventLog eventLog;

        Reports(Path output) throws IOException {
            try {
                metrics = open(output, "metrics.csv", "scenario,seed,condition,memory,foraging_policy,ticks,population,alive,mean_health_all,"
                        + "mean_hunger_all,mean_thirst_all,mean_fatigue_all,inventory_food,inventory_water,"
                        + "patch_food,patch_water,initial_food,initial_water,food_harvested,water_harvested,food_consumed,water_consumed,"
                        + "moves,gathers,consumptions,requests,offers,trades,gifts,refusals,invalid_actions,pressured_transfers,"
                        + "remembered_events,knowledge_claims,relationship_entries,conservation_verified,resume_equivalent");
                residents = open(output, "residents.csv", "scenario,resident,x,z,health,hunger,thirst,fatigue,"
                        + "food,water,last_action,memory_entries,knowledge_claims,known_patches");
                profiles = open(output, "profiles.csv", "scenario,resident,age_months,adult,sex_development,sexual_orientation,"
                        + "produces_ova,produces_sperm,can_gestate,ova_index,sperm_index,gestation_index,genotype_specified");
                decisions = open(output, "decisions.csv", "scenario,resident,proposal_id,counterpart,tick,choice,reason,economically_willing,"
                        + "context_source,independence,confidence,dependency,perceived_threat,social_support,authority_trust,resistance");
                decisionTrace = open(output, "decision-trace.csv", DecisionTraceReport.HEADER);
                opinions = open(output, "opinions.csv", "scenario,resident,topic,positive_evidence,negative_evidence,probability,confidence,updated_at");
                relationships = open(output, "relationships.csv", "scenario,resident,other,trust,gratitude,updated_at");
                knowledge = open(output, "knowledge.csv", "scenario,resident,event_id,event_tick,kind,actor,target,"
                        + "provenance,source,learned_at,confidence");
                knownPatches = open(output, "known-patches.csv", "scenario,resident,patch,resource,x,z,last_observed_amount,observed_at");
                memories = open(output, "memories.csv", "scenario,resident,sequence,event_id,event_tick,kind,actor,target,"
                        + "food,water,provenance,source,observed_at");
                eventLog = new SocialEventLog(output.resolve("events.csv"));
            } catch (IOException failure) {
                for (BufferedWriter writer : opened) {
                    try { writer.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                }
                throw failure;
            }
        }

        private BufferedWriter open(Path output, String filename, String header) throws IOException {
            BufferedWriter writer = Files.newBufferedWriter(output.resolve(filename), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            opened.add(writer);
            writer.write(header); writer.newLine();
            return writer;
        }

        void write(String scenario, SocialState state) throws IOException {
            var ledger = state.ledger();
            var counts = state.metrics();
            row(metrics, scenario, state.seed(), state.condition(), state.memoryEnabled(), state.foragingPolicy(), state.tick(),
                    state.residents().size(), alive(state),
                    state.residents().stream().mapToDouble(SocialState.Resident::health).average().orElse(0),
                    state.residents().stream().mapToDouble(SocialState.Resident::hunger).average().orElse(0),
                    state.residents().stream().mapToDouble(SocialState.Resident::thirst).average().orElse(0),
                    state.residents().stream().mapToDouble(SocialState.Resident::fatigue).average().orElse(0),
                    state.residents().stream().mapToLong(v -> v.inventory().food()).sum(),
                    state.residents().stream().mapToLong(v -> v.inventory().water()).sum(),
                    state.patches().stream().filter(v -> v.resource() == SocialState.Resource.FOOD).mapToLong(SocialState.Patch::remaining).sum(),
                    state.patches().stream().filter(v -> v.resource() == SocialState.Resource.WATER).mapToLong(SocialState.Patch::remaining).sum(),
                    ledger.initialFood(), ledger.initialWater(), ledger.foodHarvested(), ledger.waterHarvested(),
                    ledger.foodConsumed(), ledger.waterConsumed(),
                    counts.moves(), counts.gathers(), counts.consumptions(), counts.requests(), counts.offers(),
                    counts.trades(), counts.gifts(), counts.refusals(), counts.invalidActions(), counts.pressuredTransfers(),
                    state.residents().stream().mapToLong(v -> v.memory().entries().size()).sum(),
                    state.residents().stream().mapToLong(v -> v.knowledge().claims().size()).sum(),
                    state.residents().stream().mapToLong(v -> v.relationships().relationships().size()).sum(),
                    true, true);
            for (var resident : state.residents()) {
                row(residents, scenario, resident.id(), resident.position().x(), resident.position().z(),
                        resident.health(), resident.hunger(), resident.thirst(), resident.fatigue(),
                        resident.inventory().food(), resident.inventory().water(), resident.lastAction(),
                        resident.memory().entries().size(), resident.knowledge().claims().size(), resident.knownPatches().size());
                var profile = resident.biology();
                var functions = profile.familyFunctionIndices();
                row(profiles, scenario, resident.id(), profile.ageMonths(), profile.isAdult(), profile.sexDevelopment(),
                        profile.sexualOrientation(), profile.reproductiveCapabilities().producesOva(),
                        profile.reproductiveCapabilities().producesSperm(), profile.reproductiveCapabilities().canGestate(),
                        functions.ova(), functions.sperm(), functions.gestation(), profile.genotype().specified());
                var decision = resident.lastDecision();
                var context = decision.contextAtDecision();
                row(decisions, scenario, resident.id(), decision.proposalId(), decision.counterpartId(), decision.tick(),
                        decision.choice(), decision.reason(), decision.economicallyWilling(), context.sourceId(),
                        context.independence(), context.confidence(), context.dependency(), context.perceivedThreat(),
                        context.socialSupport(), context.authorityTrust(), context.resistance());
                for (var entry : resident.beliefs().beliefs().entrySet()) {
                    var estimate = entry.getValue();
                    row(opinions, scenario, resident.id(), entry.getKey(), estimate.positiveEvidence(),
                            estimate.negativeEvidence(), estimate.probability(), estimate.confidence(), estimate.updatedAt());
                }
                for (var entry : resident.relationships().relationships().entrySet()) {
                    var relation = entry.getValue();
                    row(relationships, scenario, resident.id(), entry.getKey(), relation.trust(),
                            relation.gratitude(), relation.updatedAt());
                }
                for (var claim : resident.knowledge().claims()) {
                    var event = claim.event();
                    row(knowledge, scenario, resident.id(), claim.eventId(), event.tick(), event.kind(), event.actor(),
                            event.target(), claim.provenance(), claim.source(), claim.learnedAt(), claim.confidence());
                }
                for (var patch : resident.knownPatches()) {
                    row(knownPatches, scenario, resident.id(), patch.patchId(), patch.resource(),
                            patch.position().x(), patch.position().z(), patch.lastAmount(), patch.observedAt());
                }
                for (var entry : resident.memory().entries()) {
                    var event = entry.event();
                    row(memories, scenario, resident.id(), entry.sequence(), event.id(), event.tick(), event.kind(),
                            event.actor(), event.target(), event.food(), event.water(), entry.provenance(),
                            entry.source(), entry.observedAt());
                }
            }
            DecisionTraceReport.append(decisionTrace, scenario, state);
        }

        @Override public void close() throws IOException {
            IOException failure = null;
            try { eventLog.close(); } catch (IOException exception) { failure = exception; }
            for (BufferedWriter writer : opened) {
                try { writer.close(); } catch (IOException exception) {
                    if (failure == null) failure = exception; else failure.addSuppressed(exception);
                }
            }
            if (failure != null) throw failure;
        }
    }

    record Options(int ticks, List<Long> seeds, Path output, SocialState.ForagingPolicy foragingPolicy) {
        static Options parse(String[] args) {
            int ticks = 1000;
            List<Long> seeds = List.of(1L, 2L, 3L, 4L);
            Path output = Path.of("runs", "social", "ten-strangers");
            SocialState.ForagingPolicy policy = SocialState.ForagingPolicy.KNOWN_RESERVE_V1;
            Set<String> seen = new HashSet<>();
            for (int index = 0; index < args.length; index++) {
                String[] split = args[index].split("=", 2);
                String key = split[0];
                if (!Set.of("--ticks", "--seeds", "--out", "--foraging-policy").contains(key) || !seen.add(key)) {
                    throw new IllegalArgumentException("Unknown or repeated option " + key);
                }
                String value;
                if (split.length == 2) value = split[1];
                else if (++index < args.length) value = args[index];
                else throw new IllegalArgumentException("Missing value for " + key);
                if (value.isBlank()) throw new IllegalArgumentException("Empty value for " + key);
                switch (key) {
                    case "--ticks" -> ticks = Integer.parseInt(value);
                    case "--out" -> output = Path.of(value);
                    case "--foraging-policy" -> policy = switch (value) {
                        case "legacy" -> SocialState.ForagingPolicy.LEGACY_WANTED_ONLY;
                        case "known-reserve" -> SocialState.ForagingPolicy.KNOWN_RESERVE_V1;
                        default -> throw new IllegalArgumentException("Foraging policy must be legacy or known-reserve");
                    };
                    case "--seeds" -> {
                        String[] values = value.split(",", -1);
                        if (values.length > 8) throw new IllegalArgumentException("At most 8 seeds");
                        List<Long> parsed = new ArrayList<>();
                        for (String item : values) {
                            long seed = Long.parseLong(item.trim());
                            if (parsed.contains(seed)) throw new IllegalArgumentException("Seeds must be distinct");
                            parsed.add(seed);
                        }
                        seeds = List.copyOf(parsed);
                    }
                    default -> throw new IllegalArgumentException("Unknown option " + key);
                }
            }
            if (ticks < 1 || ticks > 10000 || (long) ticks * seeds.size() * 4 > 160000) {
                throw new IllegalArgumentException("Ticks must be 1..10000; all scenarios together <= 160000 ticks");
            }
            return new Options(ticks, seeds, output, policy);
        }
    }
}
