package dev.genesis.social;

import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.biology.FamilyFormation;
import dev.genesis.core.biology.GeneticsEngine;
import dev.genesis.core.biology.Genotype;
import dev.genesis.core.biology.Phenotype;
import dev.genesis.core.biology.ReproductiveHealth;
import dev.genesis.core.social.BeliefSystem;
import dev.genesis.core.social.KnowledgeBase;
import dev.genesis.core.social.PersonalMemory;
import dev.genesis.core.social.ReflectionSystem;
import dev.genesis.core.social.RelationshipGraph;
import dev.genesis.core.social.SocialInteraction;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.SettlementDynamics;
import dev.genesis.core.social.power.AutonomySystem;
import dev.genesis.core.social.power.OratorySystem;
import dev.genesis.persistence.SocialStateStore;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.social.SocialState.*;

/** Small controlled demonstrations of the new rules; these are not spontaneously emerging institutions. */
public final class PersonhoodExperiment {
    public static final int CONTINUATION_TICKS = 40;
    private static final long SEED = 42;
    private static final ForagingPolicy FORAGING_POLICY = ForagingPolicy.LEGACY_WANTED_ONLY;
    private static final FamilyFormation.Consent FREE_AGREEMENT =
            new FamilyFormation.Consent(true, true, true, false, true);
    private static final String HELP = """
            Genesis biology and autonomy controlled experiment (local CPU only).
            Usage: personhoodExperiment [--out DIRECTORY]
            Default: runs/personhood/demo.
            Five explicitly prepared resource decisions each verify a disk checkpoint,
            duplicate replay protection, resource accounting and 40 continuation ticks.
            Separate synthetic inheritance, adult family eligibility and speech examples
            do not create births, diagnoses, governments or spontaneous coercion.
            Outputs: runtime.csv, genetics.csv, family.csv, oratory.csv, summary.json and snapshots.
            No downloads, network, cloud spending, LLM calls or Minecraft worlds.
            """;

    private PersonhoodExperiment() { }

    public static void main(String[] args) {
        int result = run(args, System.out, System.err);
        if (result != 0) System.exit(result);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length == 1 && args[0].equals("--help")) {
                out.print(HELP);
                return 0;
            }
            Path output = output(args).toAbsolutePath().normalize();
            Files.createDirectories(output);
            writeJson(output.resolve("summary.json"), data("status", "running",
                    "experiment", "personhood-controlled-v1"));
            List<Map<String, Object>> runtime = new ArrayList<>();
            for (RuntimeCase scenario : runtimeCases()) {
                Map<String, Object> observation = evaluate(scenario, output);
                runtime.add(observation);
                out.println(scenario.name() + " choice=" + observation.get("choice")
                        + " resources=" + observation.get("outcome") + " balance=PASS resume=PASS replay=PASS");
            }
            List<Map<String, Object>> genetics = genetics();
            List<Map<String, Object>> families = families();
            List<Map<String, Object>> speeches = speeches();
            writeCsv(output.resolve("runtime.csv"), runtime);
            writeCsv(output.resolve("genetics.csv"), genetics);
            writeCsv(output.resolve("family.csv"), families);
            writeCsv(output.resolve("oratory.csv"), speeches);
            writeJson(output.resolve("summary.json"), data(
                    "status", "complete", "experiment", "personhood-controlled-v1",
                    "controller", "explicit-rules-controlled-inputs",
                    "spontaneous_emergence_test", false,
                    "runtime_seed", SEED, "continuation_ticks_per_case", CONTINUATION_TICKS,
                    "foraging_policy", FORAGING_POLICY.name(),
                    "cloud_spend_usd", 0, "neural_network", false, "minecraft_integration", false,
                    "births_simulated", 0, "clinical_model", false,
                    "all_runtime_conservation_verified", true, "all_runtime_resume_equivalent", true,
                    "all_runtime_duplicate_replay_unchanged", true,
                    "runtime", runtime, "genetics", genetics, "family", families, "oratory", speeches,
                    "limitations", List.of(
                            "Resource pressure and support conditions are configured interventions, not learned institutions.",
                            "SEEK_SUPPORT is a decision to seek help; no helper intervention or protection service is simulated.",
                            "Family results are proposal eligibility only; no conception, birth, adoption service or family lifecycle.",
                            "Genetics uses three synthetic teaching markers, not human disease genes or population estimates.",
                            "Speech appraisals are supplied examples, not autonomous debates or a psychological model.")));
            out.println("Artifacts: " + output);
            out.println("These are controlled demonstrations of explicit rules, not evidence of emergent human psychology.");
            return 0;
        } catch (IOException | IllegalArgumentException exception) {
            err.println("Genesis personhood experiment: " + exception.getMessage());
            err.println("Use --help for the bounded experiment.");
            return 2;
        }
    }

    private static List<RuntimeCase> runtimeCases() {
        var neutral = AutonomySystem.Context.neutral();
        var pressure = pressure(0);
        var support = pressure(0.9);
        Inventory oneFood = new Inventory(1, 0);
        return List.of(
                new RuntimeCase("safe-refusal", Inventory.EMPTY, new Inventory(2, 0), neutral,
                        Inventory.EMPTY, oneFood, AutonomySystem.Choice.REFUSAL),
                new RuntimeCase("voluntary-help", Inventory.EMPTY, new Inventory(5, 0), neutral,
                        Inventory.EMPTY, oneFood, AutonomySystem.Choice.VOLUNTARY),
                new RuntimeCase("pressured-transfer", Inventory.EMPTY, new Inventory(2, 0), pressure,
                        Inventory.EMPTY, oneFood, AutonomySystem.Choice.PRESSURED_COMPLIANCE),
                new RuntimeCase("support-under-pressure", Inventory.EMPTY, new Inventory(2, 0), support,
                        Inventory.EMPTY, oneFood, AutonomySystem.Choice.SEEK_SUPPORT),
                new RuntimeCase("beneficial-barter-under-threat", new Inventory(5, 0), new Inventory(0, 5), pressure,
                        oneFood, new Inventory(0, 1), AutonomySystem.Choice.PRESSURED_COMPLIANCE));
    }

    private static AutonomySystem.Context pressure(double support) {
        return new AutonomySystem.Context(0, 0.5, 0.5, 0.9, 0.9, support, 0.5, 0.5);
    }

    private static Map<String, Object> evaluate(RuntimeCase scenario, Path output) throws IOException {
        SocialSimulation continuous = fixture(scenario.initiatorInventory(), scenario.recipientInventory());
        continuous.configureAutonomy(1, scenario.context());
        SocialInteraction.Proposal proposal = new SocialInteraction.Proposal(
                1, 0, 1, scenario.offered(), scenario.requested());
        SocialInteraction.Outcome outcome = continuous.interact(proposal);
        SocialState committed = continuous.state();
        AutonomySystem.Decision decision = committed.residents().get(1).lastDecision();
        require(decision.choice() == scenario.expectedChoice(), "Unexpected controlled choice: " + scenario.name());
        require(outcome == (decision.transfersResources() ? SocialInteraction.Outcome.ACCEPTED
                : SocialInteraction.Outcome.REFUSED), "Outcome differs from captured decision");
        require(conserved(committed), "Resource balance failed at operation commit");
        Path checkpoint = output.resolve(scenario.name() + "-checkpoint.json");
        SocialStateStore.save(checkpoint, committed);
        SocialSimulation resumed = SocialSimulation.restore(SocialStateStore.load(checkpoint));
        require(committed.equals(resumed.state()), "Disk checkpoint changed committed state");
        require(resumed.interact(proposal) == SocialInteraction.Outcome.DUPLICATE,
                "Committed proposal was not recognized after reload");
        require(committed.equals(resumed.state()), "Duplicate replay changed resources or cognition");
        continuous.advance(CONTINUATION_TICKS);
        resumed.advance(CONTINUATION_TICKS);
        require(continuous.state().equals(resumed.state()), "Disk resume diverged in " + scenario.name());
        require(conserved(resumed.state()), "Resource balance failed after continuation");
        SocialStateStore.save(output.resolve(scenario.name() + "-final.json"), resumed.state());
        Inventory initiatorAfter = committed.residents().get(0).inventory();
        Inventory recipientAfter = committed.residents().get(1).inventory();
        var context = decision.contextAtDecision();
        return data("scenario", scenario.name(), "outcome", outcome.name(),
                "foraging_policy", committed.foragingPolicy().name(),
                "choice", decision.choice().name(), "reason", decision.reason().name(),
                "economically_willing", decision.economicallyWilling(),
                "dependency", context.dependency(), "perceived_threat", context.perceivedThreat(),
                "social_support", context.socialSupport(),
                "initiator_food_before", scenario.initiatorInventory().food(),
                "initiator_water_before", scenario.initiatorInventory().water(),
                "recipient_food_before", scenario.recipientInventory().food(),
                "recipient_water_before", scenario.recipientInventory().water(),
                "initiator_food_after", initiatorAfter.food(), "initiator_water_after", initiatorAfter.water(),
                "recipient_food_after", recipientAfter.food(), "recipient_water_after", recipientAfter.water(),
                "committed_gifts", committed.metrics().gifts(), "committed_trades", committed.metrics().trades(),
                "committed_pressured_transfers", committed.metrics().pressuredTransfers(),
                "continuation_ticks", resumed.state().tick(), "conservation_verified", true,
                "resume_equivalent", true, "duplicate_replay_unchanged", true);
    }

    /** Initial held resources are accounted as prior harvest; no false personal memories are inserted. */
    private static SocialSimulation fixture(Inventory initiatorInventory, Inventory recipientInventory) {
        List<Resident> residents = new ArrayList<>();
        for (int id = 0; id < 2; id++) {
            residents.add(new Resident(id, new Position(7, 7 + id), 0.2, 0.2, 0.1, 1,
                    id == 0 ? initiatorInventory : recipientInventory,
                    PersonalMemory.empty(id), KnowledgeBase.empty(), RelationshipGraph.empty(),
                    BeliefSystem.empty(), ReflectionSystem.empty(), List.of(), 100, "CONTROLLED_FIXTURE",
                    BiologicalProfile.seededAdult(SEED, id), AutonomySystem.Context.neutral(),
                    AutonomySystem.Decision.none()));
        }
        int food = initiatorInventory.food() + recipientInventory.food();
        int water = initiatorInventory.water() + recipientInventory.water();
        long gathers = (food + water + 1) / 2;
        return SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, SEED, 0, SEED,
                gathers + 1, 1, Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(0, 0), 100 - food),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100 - water)),
                new Ledger(100, 100, food, water, 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of(), LifecycleState.disabled(),
                SettlementDynamics.disabled(), FORAGING_POLICY));
    }

    private static boolean conserved(SocialState state) {
        long foodHeld = state.residents().stream().mapToLong(resident -> resident.inventory().food()).sum();
        long waterHeld = state.residents().stream().mapToLong(resident -> resident.inventory().water()).sum();
        long foodRemaining = state.patches().stream().filter(patch -> patch.resource() == Resource.FOOD)
                .mapToLong(Patch::remaining).sum();
        long waterRemaining = state.patches().stream().filter(patch -> patch.resource() == Resource.WATER)
                .mapToLong(Patch::remaining).sum();
        return state.ledger().initialFood() == foodRemaining + foodHeld + state.ledger().foodConsumed()
                && state.ledger().initialWater() == waterRemaining + waterHeld + state.ledger().waterConsumed()
                && state.ledger().foodHarvested() == foodHeld + state.ledger().foodConsumed()
                && state.ledger().waterHarvested() == waterHeld + state.ledger().waterConsumed();
    }

    private static List<Map<String, Object>> genetics() {
        var carrier = new Genotype.AllelePair(true, false);
        Genotype ova = new Genotype(carrier, carrier,
                new Genotype.XLinkedMarker(Genotype.Chromosomes.XX, true, false));
        Genotype sperm = new Genotype(new Genotype.AllelePair(false, false), carrier,
                new Genotype.XLinkedMarker(Genotype.Chromosomes.XY, true, false));
        List<Map<String, Object>> observations = new ArrayList<>();
        for (long seed = 1; seed <= 16; seed++) {
            Genotype inherited = GeneticsEngine.inherit(ova, sperm, seed);
            Phenotype neutral = GeneticsEngine.express(inherited, Phenotype.Environment.neutral());
            Phenotype stressed = GeneticsEngine.express(inherited, new Phenotype.Environment(0.5, 0.4));
            require(inherited.equals(GeneticsEngine.inherit(ova, sperm, seed)), "Synthetic inheritance replay failed");
            observations.add(data("seed", seed, "synthetic_linkage", inherited.xLinkedMarker().chromosomes().name(),
                    "dominant_variant_count", inherited.dominantMarker().variantCount(),
                    "recessive_variant_count", inherited.recessiveMarker().variantCount(),
                    "dominant_expressed", neutral.dominantMarkerExpressed(),
                    "recessive_expressed", neutral.recessiveMarkerExpressed(),
                    "x_linked_expressed", neutral.xLinkedMarkerExpressed(),
                    "neutral_marker_intensity", neutral.markerIntensity(),
                    "stressed_marker_intensity", stressed.markerIntensity(),
                    "seeded_replay_equal", true));
        }
        return List.copyOf(observations);
    }

    private static List<Map<String, Object>> families() {
        var noFunctions = BiologicalProfile.ReproductiveCapabilities.unspecified();
        BiologicalProfile caregiverProfile = adult(BiologicalProfile.SexDevelopment.MALE, noFunctions)
                .withOrientation(BiologicalProfile.SexualOrientation.HOMOSEXUAL);
        var caregiver = participant(0, caregiverProfile);
        var partner = participant(1, caregiverProfile);
        var child = participant(0, new BiologicalProfile(180, caregiverProfile.sexDevelopment(), noFunctions,
                BiologicalProfile.SexualOrientation.UNSPECIFIED, ReproductiveHealth.unspecified(), Genotype.unspecified()));
        var pressured = new FamilyFormation.Participant(0, caregiverProfile,
                new FamilyFormation.Consent(true, true, true, true, true));
        var ova = participant(2, adult(BiologicalProfile.SexDevelopment.FEMALE,
                new BiologicalProfile.ReproductiveCapabilities(true, false, false)));
        var sperm = participant(3, adult(BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(false, true, false)));
        var gestation = participant(4, adult(BiologicalProfile.SexDevelopment.FEMALE,
                new BiologicalProfile.ReproductiveCapabilities(false, false, true)));
        return List.of(
                family("same-sex-adoption-no-gamete-capability", FamilyFormation.adoption(List.of(caregiver, partner))),
                family("unknown-age", FamilyFormation.adoption(List.of(participant(0, BiologicalProfile.unspecified())))),
                family("underage-caregiver", FamilyFormation.adoption(List.of(child))),
                family("agreement-under-pressure", FamilyFormation.adoption(List.of(pressured))),
                family("separate-caregiving-genetic-gestational-roles",
                        FamilyFormation.biological(List.of(caregiver, partner), ova, sperm, gestation)),
                family("biological-functions-not-established",
                        FamilyFormation.biological(List.of(caregiver, partner), caregiver, partner, caregiver)));
    }

    private static BiologicalProfile adult(BiologicalProfile.SexDevelopment development,
                                           BiologicalProfile.ReproductiveCapabilities capabilities) {
        return new BiologicalProfile(300, development, capabilities, BiologicalProfile.SexualOrientation.UNSPECIFIED,
                ReproductiveHealth.unaffected(), Genotype.unspecified());
    }

    private static FamilyFormation.Participant participant(int id, BiologicalProfile profile) {
        return new FamilyFormation.Participant(id, profile, FREE_AGREEMENT);
    }

    private static Map<String, Object> family(String name, FamilyFormation.Assessment result) {
        return data("scenario", name, "route", result.route().name(), "eligible", result.eligible(),
                "reason", result.reason().name(), "caregiver_ids", result.caregiverIds(),
                "genetic_contributor_ids", result.geneticContributorIds(),
                "gestational_participant_id", result.gestationalParticipantId(), "births_simulated", 0);
    }

    private static List<Map<String, Object>> speeches() {
        OratorySystem.Speech speech = new OratorySystem.Speech(1, 0, 1, 1);
        List<OratorySystem.Appraisal> appraisals = List.of(
                new OratorySystem.Appraisal(1, 1, 1, 0.5),
                new OratorySystem.Appraisal(0, 1, 0, 0.5),
                new OratorySystem.Appraisal(0.5, 0, 0.5, 0));
        List<Map<String, Object>> observations = new ArrayList<>();
        for (int i = 0; i < appraisals.size(); i++) {
            var initial = OratorySystem.ListenerState.neutral(i + 1);
            var appraisal = appraisals.get(i);
            var result = OratorySystem.hear(initial, speech, appraisal);
            var repeated = OratorySystem.hear(result.state(), speech, appraisal);
            require(repeated.response() == OratorySystem.Response.REPEATED
                    && repeated.state().equals(result.state()), "Repeated speech gained influence");
            observations.add(data("listener", i + 1, "speech_id", speech.id(),
                    "personal_evidence", appraisal.personalEvidence(), "evidence_confidence", appraisal.evidenceConfidence(),
                    "personal_interest", appraisal.personalInterest(), "speaker_trust", appraisal.speakerTrust(),
                    "support_before", initial.support(), "support_after", result.state().support(),
                    "response", result.response().name(), "style_contribution", result.styleContribution(),
                    "duplicate_replay_unchanged", true));
        }
        return List.copyOf(observations);
    }

    static Path output(String[] args) {
        if (args.length == 0) return Path.of("runs/personhood/demo");
        String value;
        if (args.length == 2 && args[0].equals("--out")) value = args[1];
        else if (args.length == 1 && args[0].startsWith("--out=")) value = args[0].substring(6);
        else throw new IllegalArgumentException("Expected only --out DIRECTORY or --help");
        if (value.isBlank()) throw new IllegalArgumentException("Output directory is empty");
        return Path.of(value);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private static Map<String, Object> data(Object... fields) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        return result;
    }

    private static void writeCsv(Path path, List<Map<String, Object>> observations) throws IOException {
        StringBuilder csv = new StringBuilder();
        csv.append(String.join(",", observations.getFirst().keySet())).append('\n');
        for (Map<String, Object> observation : observations) {
            boolean first = true;
            for (Object value : observation.values()) {
                if (!first) csv.append(',');
                first = false;
                csv.append('"').append(String.valueOf(value).replace("\"", "\"\"")).append('"');
            }
            csv.append('\n');
        }
        Files.writeString(path, csv, StandardCharsets.UTF_8);
    }

    private static void writeJson(Path path, Map<String, Object> value) throws IOException {
        Files.writeString(path, json(value) + "\n", StandardCharsets.UTF_8);
    }

    /** Small serializer for the fixed report primitives; no dependency or user-supplied executable content. */
    private static String json(Object value) {
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        if (value instanceof List<?> values)
            return "[" + String.join(",", values.stream().map(PersonhoodExperiment::json).toList()) + "]";
        if (value instanceof Map<?, ?> values) {
            List<String> pairs = new ArrayList<>();
            for (Map.Entry<?, ?> entry : values.entrySet())
                pairs.add(json(entry.getKey().toString()) + ":" + json(entry.getValue()));
            return "{" + String.join(",", pairs) + "}";
        }
        String text = String.valueOf(value);
        StringBuilder escaped = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            if (character == '"' || character == '\\') escaped.append('\\').append(character);
            else if (character < 32) escaped.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) character));
            else escaped.append(character);
        }
        return escaped.append('"').toString();
    }

    private record RuntimeCase(String name, Inventory initiatorInventory, Inventory recipientInventory,
                               AutonomySystem.Context context, Inventory offered, Inventory requested,
                               AutonomySystem.Choice expectedChoice) { }
}
