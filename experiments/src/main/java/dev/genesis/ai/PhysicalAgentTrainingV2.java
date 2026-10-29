package dev.genesis.ai;

import dev.genesis.core.agent.AgentEquipment;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.core.production.ToolCatalog;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Explicit synthetic utility fitting, not RL, not collected native traces, and not padded v1 weights. */
public final class PhysicalAgentTrainingV2 {
    public static final int SCENARIOS_PER_SEED = 80, MAX_UPDATES = 1_000_000;
    private static final long TRAIN_SEED = 1_130_001, HOLDOUT_SEED = 1_730_001;
    private PhysicalAgentTrainingV2() { }

    public record Config(int epochs, int trainSeeds, int holdoutSeeds, int timeoutSeconds) {
        public Config {
            if (epochs < 1 || epochs > 64 || trainSeeds < 1 || trainSeeds > 32 || holdoutSeeds < 1 || holdoutSeeds > 16
                    || timeoutSeconds < 1 || timeoutSeconds > 300) throw new IllegalArgumentException("V2 training bounds exceeded");
        }
        public static Config defaults() { return new Config(24, 16, 8, 180); }
    }
    public record Row(Intent candidate, double[] features, double utility) {
        public Row {
            if (candidate == null || features == null || features.length != CandidatePolicyV2.FEATURES.size()
                    || !Double.isFinite(utility) || Math.abs(utility) > 32) throw new IllegalArgumentException("Invalid v2 row");
            features = features.clone();
            for (double value : features) if (!Double.isFinite(value) || Math.abs(value) > 1) throw new IllegalArgumentException("Unbounded v2 feature");
        }
        @Override public double[] features() { return features.clone(); }
    }
    public record Example(long seed, int scenario, Observation observation, List<Row> rows) {
        public Example {
            if (scenario < 0 || scenario >= SCENARIOS_PER_SEED || observation == null || rows == null || rows.isEmpty()
                    || rows.size() > CandidatePolicyV2.MAX_CANDIDATES) throw new IllegalArgumentException("Invalid v2 example");
            rows = List.copyOf(rows);
        }
    }
    public record Metrics(int observations, int candidates, double meanSquaredError, double agreement,
                          double macroRecall, double bestConstantKindAgreement, double utilityRegret,
                          double withoutMemoryRegret, int mineralBest, double mineralRecall, int equipBest,
                          double equipRecall, int miningCandidates, int invalidMiningCandidates,
                          int equipCandidates, int invalidEquipCandidates, int urgencyPairs, int correctUrgencyPairs,
                          Map<String, Integer> tierBestCounts, Map<String, Double> tierRecall,
                          int deliveryBest, double deliveryRecall, int deliveryPairs, int correctDeliveryPairs,
                          int noStoreObservations, int fabricatedStoreChoices, int toolRetentionCases, int correctToolRetention,
                          int deliveryUrgencyPairs, int correctDeliveryUrgencyPairs, int repeatedDeliveryCases, int correctRepeatedDelivery) {
        public Metrics { tierBestCounts = Map.copyOf(tierBestCounts); tierRecall = Map.copyOf(tierRecall); }
    }
    public record Result(CandidatePolicyV2 model, Metrics training, Metrics heldout, int sampleUpdates) { }

    public static void main(String[] args) throws Exception {
        var options = options(args); Config defaults = Config.defaults();
        Config config = new Config(number(options, "--epochs", defaults.epochs()), number(options, "--train-seeds", defaults.trainSeeds()),
                number(options, "--holdout-seeds", defaults.holdoutSeeds()), number(options, "--timeout-seconds", defaults.timeoutSeconds()));
        if (!options.containsKey("--out")) throw new IllegalArgumentException("Supply a NEW --out directory inside project/runs");
        Path output = PhysicalAgentTraining.newOutputDirectory(Path.of(options.get("--out")));
        long deadline = System.nanoTime() + config.timeoutSeconds() * 1_000_000_000L;
        try {
            List<Example> train = curriculum(TRAIN_SEED, config.trainSeeds(), deadline), heldout = curriculum(HOLDOUT_SEED, config.holdoutSeeds(), deadline);
            Result result = train(train, heldout, config, deadline);
            dataset(output.resolve("synthetic-curriculum.csv"), train, heldout, deadline);
            write(output.resolve("model.txt"), result.model().encode());
            AgentPolicy reloaded = AgentPolicy.decode(Files.readString(output.resolve("model.txt"), StandardCharsets.UTF_8));
            if (reloaded.version() != 2 || !reloaded.sha256().equals(result.model().sha256())) throw new IllegalStateException("Saved v2 model differs");
            write(output.resolve("catalog.txt"), CandidatePolicyV2.catalogDefinition());
            write(output.resolve("metrics.json"), "{\"format\":\"genesis-physical-v2-metrics\",\"sample_updates\":" + result.sampleUpdates()
                    + ",\"training\":" + metricJson(result.training()) + ",\"heldout\":" + metricJson(result.heldout()) + "}\n");
            write(output.resolve("manifest.json"), manifest(config, result));
            write(output.resolve("README.md"), "# V2 synthetic local capability pretraining\n\nFitted from zero weights using bounded procedural local observations. "
                    + "No v1 weights, native rollout training rows, cloud service or reinforcement learning is used.\n\nThe supplied utility values need relief, ordinary craft/mining affordance gains, a small material reserve and delivery of owned mineral cargo to a visible container; it charges time, inventory use, tool wear and remembered failure. "
                    + "These are declared designer priors, not discovered human goals. Recipes, mineral minimum yields and tool tiers are supplied knowledge and are hash-bound in catalog.txt. "
                    + "Actual native drops, terrain safety, empty/foreign containers, long-term supply and surviving lives still require physical validation.\n\n"
                    + "Heldout exact agreement: " + result.heldout().agreement() + "; best constant-kind baseline: " + result.heldout().bestConstantKindAgreement()
                    + "; mineral-best recall: " + result.heldout().mineralRecall() + "; equip-best recall: " + result.heldout().equipRecall()
                    + "; low-cargo delivery recall: " + result.heldout().deliveryRecall()
                    + "; paired cargo/empty delivery cases: " + result.heldout().correctDeliveryPairs() + "/" + result.heldout().deliveryPairs()
                    + ". These are synthetic ranking metrics only. No social goal policy is included.\n\n"
                    + "Revision rationale: a retained real first-model mining trial acquired one coal but preferred repeated MOVE. Its original declared target utility also ranked MOVE above small-cargo delivery. "
                    + "This curriculum revises that explicit designer objective; it does not claim that residents independently discovered ownership or communal values. "
                    + "No trace rows enter fitting. Revised-model native outcomes must be measured separately.\n");
            System.out.println("V2 synthetic pretraining: " + output + "\nSHA-256: " + result.model().sha256());
            System.out.println("Heldout agreement=" + result.heldout().agreement() + ", constant-kind=" + result.heldout().bestConstantKindAgreement()
                    + ", mineral recall=" + result.heldout().mineralRecall() + ", equip recall=" + result.heldout().equipRecall());
        } catch (Exception failure) { write(output.resolve("failure.txt"), failure.getClass().getName() + ": " + failure.getMessage() + "\n"); throw failure; }
    }

    public static List<Example> curriculum(long firstSeed, int seedCount, long deadline) {
        if (seedCount < 1 || seedCount > 32) throw new IllegalArgumentException("V2 seed bound exceeded");
        var result = new ArrayList<Example>();
        for (int i = 0; i < seedCount; i++) {
            check(deadline); long seed = Math.addExact(firstSeed, i);
            for (var base : PhysicalAgentTraining.curriculum(seed, 1, deadline)) {
                Observation old = base.observation();
                Observation view = new Observation(old.token(), old.residentId(), old.tick(), old.nextSequence(), old.position(), old.needs(), old.cargo(), old.blocks(),
                        old.activeTask(), old.feedback(), old.memory(), AgentEquipment.observed(Map.of()), old.localPeople(), old.localEvents());
                result.add(example(seed, base.scenario(), view));
            }
            for (int scenario = 0; scenario < 24; scenario++) {
                check(deadline);
                result.add(example(seed, scenario + 24, gearScenario(seed, scenario)));
            }
            for (int scenario = 0; scenario < 32; scenario++) {
                check(deadline);
                result.add(example(seed, scenario + 48, deliveryScenario(seed, scenario)));
            }
        }
        return List.copyOf(result);
    }

    /** Paired declared utility cases, not captured Minecraft transitions or learned human values. */
    private static Observation deliveryScenario(long seed, int scenario) {
        int geometry = scenario < 16 ? scenario % 8 : scenario == 25 ? 24 : scenario == 27 ? 26 : scenario;
        var random = new Random(seed * 83 + geometry * 17L);
        int x = random.nextInt(400) - 200, z = random.nextInt(400) - 200;
        var home = new Position(x, 64, z); var blocks = new ArrayList<SeenBlock>();
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            blocks.add(new SeenBlock(new Position(x + dx, 63, z + dz), "minecraft:dirt"));
            blocks.add(new SeenBlock(new Position(x + dx, 64, z + dz), "minecraft:air"));
            blocks.add(new SeenBlock(new Position(x + dx, 65, z + dz), "minecraft:air"));
        }
        int distance = 2 + random.nextInt(3);
        var barrel = new Position(x + distance, 64, z);
        if (scenario < 16 || scenario >= 20) blocks.add(new SeenBlock(barrel, "minecraft:barrel"));
        blocks.add(new SeenBlock(new Position(x - 2, 63, z), "minecraft:water"));
        if (scenario == 24 || scenario == 25) blocks.add(new SeenBlock(new Position(x, 64, z + 2), "minecraft:crafting_table"));
        String material = List.of("minecraft:coal", "minecraft:cobblestone", "minecraft:raw_iron", "minecraft:raw_copper",
                "minecraft:raw_gold", "genesis:raw_tin", "genesis:raw_lead", "genesis:raw_uranium").get(random.nextInt(8));
        Map<String, Integer> cargo = scenario < 8 ? Map.of(material, scenario + 1)
                : scenario < 16 ? Map.of()
                : scenario < 20 ? Map.of(material, 1 + random.nextInt(8))
                : switch (scenario) {
                    case 20, 21 -> Map.of("minecraft:wooden_pickaxe", 1);
                    case 22, 23 -> Map.of(material, 1, "minecraft:wooden_pickaxe", 1);
                    case 24, 25 -> Map.of("minecraft:cobblestone", 3, "minecraft:stick", 2);
                    default -> Map.of("minecraft:coal", 1);
                };
        boolean emptyTools = scenario == 20 || scenario == 22 || scenario == 24 || scenario == 25;
        var equipment = AgentEquipment.observed(emptyTools ? Map.of() : Map.of("minecraft:wooden_pickaxe", scenario == 31 ? 58 : 15 + random.nextInt(45)));
        double need = 2 + random.nextDouble() * 10;
        var needs = scenario == 25 || scenario == 27 ? new Needs(94, 94, 20, 100) : new Needs(need, need, need, 100);
        String owner = "delivery-resident"; var memory = AgentExperience.empty(owner);
        int past = scenario == 28 ? 1 : scenario == 29 || scenario == 30 ? AgentExperience.MAX_EPISODES : 0;
        for (int i = 0; i < past; i++) {
            long sequence = i + 1, tick = i * 3;
            var prior = new Observation("delivery-past-" + sequence, owner, tick, sequence, home, needs, cargo, blocks, "IDLE",
                    new Feedback("AGENT", sequence - 1, "NONE", "synthetic"), memory, equipment);
            var intent = new Intent(prior.token(), sequence, Kind.DEPOSIT, barrel);
            memory = AgentExperience.begin(memory, prior, intent, "synthetic-delivery-outcome", new AgentExperience.Body(tick + 1, home, needs, cargo, equipment));
            boolean failed = scenario != 29;
            memory = AgentExperience.finish(memory, sequence, new AgentExperience.Body(tick + 2, home, needs, failed ? cargo : Map.of(), equipment), failed ? "CANCELLED" : "COMPLETED");
        }
        if (scenario == 31) {
            // Shape of a two-step own history: carried tool -> equipped tool -> one paid coal.
            // Still a hypothetical example; no recorded native coordinates or scores are used.
            var fresh = AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 59));
            var beforeEquip = new Observation("delivery-equip-past", owner, 1, 1, home, needs, Map.of("minecraft:wooden_pickaxe", 1), blocks, "IDLE",
                    new Feedback("AGENT", 0, "NONE", "synthetic"), memory, AgentEquipment.observed(Map.of()));
            memory = AgentExperience.begin(memory, beforeEquip, new Intent(beforeEquip.token(), 1, Kind.EQUIP, null, "minecraft:wooden_pickaxe", 1),
                    "synthetic-delivery-outcome", new AgentExperience.Body(2, home, needs, beforeEquip.cargo(), beforeEquip.equipment()));
            memory = AgentExperience.finish(memory, 1, new AgentExperience.Body(3, home, needs, Map.of(), fresh), "COMPLETED");
            var coal = new Position(x, 64, z - 2); var priorBlocks = new ArrayList<>(blocks);
            priorBlocks.add(new SeenBlock(coal, "minecraft:coal_ore"));
            var beforeMine = new Observation("delivery-mine-past", owner, 4, 2, home, needs, Map.of(), priorBlocks, "IDLE",
                    new Feedback("AGENT", 1, "COMPLETED", "synthetic"), memory, fresh);
            memory = AgentExperience.begin(memory, beforeMine, new Intent(beforeMine.token(), 2, Kind.HARVEST, coal),
                    "synthetic-delivery-outcome", new AgentExperience.Body(5, home, needs, Map.of(), fresh));
            memory = AgentExperience.finish(memory, 2, new AgentExperience.Body(105, home, needs, cargo, equipment), "COMPLETED");
        }
        return new Observation("delivery-current", owner, 120, memory.episodes().isEmpty() ? 1 : memory.episodes().getLast().sequence() + 1,
                home, needs, cargo, blocks, "IDLE", new Feedback("AGENT", memory.episodes().isEmpty() ? 0 : memory.episodes().getLast().sequence(), "NONE", "synthetic"), memory, equipment);
    }

    private static Example example(long seed, int scenario, Observation view) {
        var rows = new ArrayList<Row>();
        for (Intent action : CandidatePolicyV2.candidates(view)) {
            double[] features = CandidatePolicyV2.features(view, action);
            rows.add(new Row(action, features, syntheticUtility(view, action, features)));
        }
        return new Example(seed, scenario, view, rows);
    }

    /** The final six pairs change tier, wear, knowledge, occupied slots, urgency or own failed experience. */
    private static Observation gearScenario(long seed, int scenario) {
        int scene = scenario >= 12 ? scenario - scenario % 2 : scenario;
        Random random = new Random(seed * 41 + scene);
        int x = random.nextInt(81) - 40, z = random.nextInt(81) - 40;
        Position home = new Position(x, 64, z);
        var blocks = new ArrayList<SeenBlock>();
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            blocks.add(new SeenBlock(new Position(x + dx, 63, z + dz), "minecraft:dirt"));
            blocks.add(new SeenBlock(new Position(x + dx, 64, z + dz), "minecraft:air"));
            blocks.add(new SeenBlock(new Position(x + dx, 65, z + dz), "minecraft:air"));
        }
        blocks.add(new SeenBlock(new Position(x - 3, 64, z), "minecraft:crafting_table"));
        blocks.add(new SeenBlock(new Position(x + 4, 64, z), "minecraft:barrel"));
        blocks.add(new SeenBlock(new Position(x, 63, z + 4), "minecraft:water"));
        // Catalog facts are visible fixture cells, never an x-ray query of a real world.
        List<MineralCatalog.Mineral> catalog = new ArrayList<>(MineralCatalog.minerals());
        // Include isolated higher-tier deposits, so the heldout tier metrics do not merely
        // reward repeatedly choosing the cheapest visible stone in every example.
        if (scene == 4 || scene == 12) catalog.removeIf(mineral -> mineral.minimumPickaxeTier() != 1);
        if (scene == 5 || scene == 14) catalog.removeIf(mineral -> mineral.minimumPickaxeTier() != 2);
        if (scene == 11) catalog.removeIf(mineral -> mineral.minimumPickaxeTier() == 0);
        Collections.shuffle(catalog, random);
        for (int i = 0; i < catalog.size(); i++) {
            int dx = -4 + i % 9, dz = i < 9 ? -3 : 3;
            blocks.add(new SeenBlock(new Position(x + dx, 64, z + dz), catalog.get(i).blockIds().iterator().next()));
        }
        Map<String, Integer> cargo = switch (scenario) {
            case 0 -> Map.of("minecraft:oak_planks", 3 + random.nextInt(5), "minecraft:stick", 2);
            case 1 -> Map.of(List.of("minecraft:wooden_pickaxe", "minecraft:stone_pickaxe", "minecraft:iron_pickaxe").get(random.nextInt(3)), 1);
            case 6, 16, 17, 22, 23 -> Map.of("minecraft:wooden_pickaxe", 1);
            case 7, 18, 19 -> Map.of("minecraft:stone_pickaxe", 1);
            case 8 -> Map.of("minecraft:cobblestone", 3 + random.nextInt(4), "minecraft:stick", 2);
            case 9, 20, 21 -> Map.of("minecraft:iron_ingot", 3, "minecraft:stick", 2);
            case 10 -> Map.of("minecraft:oak_planks", 6, "minecraft:stick", 2);
            case 11 -> Map.of("minecraft:cobblestone", 8 + random.nextInt(9), "minecraft:coal", 4 + random.nextInt(9), "minecraft:raw_iron", 4 + random.nextInt(9));
            default -> Map.of();
        };
        Map<String, Integer> tools = switch (scenario) {
            case 2, 7, 10 -> Map.of("minecraft:wooden_pickaxe", 12 + random.nextInt(48));
            case 12, 19 -> Map.of("minecraft:wooden_pickaxe", 59);
            case 3 -> Map.of("minecraft:wooden_pickaxe", 1);
            case 4 -> Map.of("minecraft:stone_pickaxe", 20 + random.nextInt(112));
            case 13 -> Map.of("minecraft:stone_pickaxe", 131);
            case 5, 11 -> Map.of("minecraft:iron_pickaxe", 40 + random.nextInt(211));
            case 14 -> Map.of("minecraft:iron_pickaxe", 250);
            case 15 -> Map.of("minecraft:iron_pickaxe", 1);
            default -> Map.of();
        };
        AgentEquipment.Snapshot equipment = scenario == 6 || scenario == 17 ? AgentEquipment.unknown() : AgentEquipment.observed(tools);
        double calmNeed = scenario >= 12 ? 5 : 2 + random.nextDouble() * 10;
        Needs needs = scenario == 21 ? new Needs(94, 94, 20, 100) : new Needs(calmNeed, calmNeed, calmNeed, 100);
        var memory = AgentExperience.empty("capability-resident");
        if (scenario == 23) for (int i = 0; i < AgentExperience.MAX_EPISODES; i++) {
            long sequence = i + 1, tick = i * 3;
            var prior = new Observation("past-" + sequence, "capability-resident", tick, sequence, home, needs, cargo, blocks, "IDLE",
                    new Feedback("AGENT", sequence - 1, "NONE", "synthetic"), memory, equipment);
            var equip = new Intent(prior.token(), sequence, Kind.EQUIP, null, "minecraft:wooden_pickaxe", 1);
            memory = AgentExperience.begin(memory, prior, equip, "synthetic-capability-outcome", new AgentExperience.Body(tick + 1, home, needs, cargo, equipment));
            memory = AgentExperience.finish(memory, sequence, new AgentExperience.Body(tick + 2, home, needs, cargo, equipment), "CANCELLED");
        }
        return new Observation("capability-current", "capability-resident", 100, memory.episodes().isEmpty() ? 1 : 9, home, needs, cargo, blocks, "IDLE",
                new Feedback("AGENT", memory.episodes().isEmpty() ? 0 : 8, memory.episodes().isEmpty() ? "NONE" : "CANCELLED", "synthetic"), memory, equipment);
    }

    public static double syntheticUtility(Observation view, Intent action, double[] f) {
        double result;
        boolean mineral = feature(f, "mineral.target") > 0;
        if (action.kind() == Kind.EQUIP) {
            result = -0.12 + 0.45 * feature(f, "selected.empty_slot") + 0.8 * feature(f, "selected.observed_mine_unlock")
                    + 0.15 * feature(f, "selected.tier") - 0.10 * feature(f, "capability.work")
                    - 7 * feature(f, "equip.memory.cancelled") - 0.3 * feature(f, "equip.memory.attempts");
        } else if (mineral) {
            result = 0.56 - 0.12 - 0.12 * feature(f, "distance") - 0.25 * feature(f, "mineral.work")
                    - 0.25 * feature(f, "mineral.wear_risk") - 0.50 * feature(f, "mineral.own_drop")
                    + 1.4 * feature(f, "capability.craft_unlock") - 7 * feature(f, "memory.exact.cancelled")
                    - 0.3 * feature(f, "memory.exact.attempts");
        } else {
            result = PhysicalAgentTraining.syntheticUtility(view, action);
            if (action.kind() == Kind.DEPOSIT) {
                // Explicit material-delivery prior, smaller than ordinary useful mining/tool work.
                // An available unequipped own tool has a capability opportunity cost. Previously
                // successful deliveries do not become intrinsically bad simply through repetition.
                result += 0.22 * feature(f, "delivery.mineral_present") - 0.60 * feature(f, "delivery.ready_tool_cost")
                        + 0.30 * feature(f, "delivery.completed");
            }
            if (action.kind() == Kind.CRAFT) {
                result += 1.4 * feature(f, "capability.craft_unlock");
                if (ToolCatalog.find(action.resourceId()).isPresent()) result += 0.60 * feature(f, "selected.empty_slot")
                        + 0.8 * feature(f, "selected.observed_mine_unlock") - 1.8 * feature(f, "selected.carried")
                        - 0.55 * (1 - feature(f, "selected.empty_slot")) - 0.10 * feature(f, "capability.work");
            }
        }
        return result;
    }

    public static Result train(List<Example> training, List<Example> heldout, Config config, long deadline) {
        if (training == null || heldout == null || training.isEmpty() || heldout.isEmpty()
                || training.size() > 32 * SCENARIOS_PER_SEED || heldout.size() > 16 * SCENARIOS_PER_SEED)
            throw new IllegalArgumentException("Both bounded v2 splits are required");
        var rows = new ArrayList<Row>(); var trainSeeds = new java.util.HashSet<Long>();
        for (Example example : training) {
            check(deadline); trainSeeds.add(example.seed());
            if ((long) (rows.size() + example.rows().size()) * config.epochs() > MAX_UPDATES) throw new IllegalArgumentException("V2 sample-update budget exceeded");
            rows.addAll(example.rows());
        }
        for (Example example : heldout) if (trainSeeds.contains(example.seed())) throw new IllegalArgumentException("V2 split seeds overlap");
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()]; // New model, initialized from zero, never padded old weights.
        Random random = new Random(2_902_731); int updates = 0;
        for (int epoch = 0; epoch < config.epochs(); epoch++) {
            check(deadline); Collections.shuffle(rows, random); double rate = 0.18 / (1 + epoch * 0.035);
            for (Row row : rows) {
                if ((updates++ & 127) == 0) check(deadline);
                double prediction = 0, norm = 1;
                for (int i = 0; i < weights.length; i++) { prediction += weights[i] * row.features[i]; norm += row.features[i] * row.features[i]; }
                double error = Math.max(-8, Math.min(8, prediction - row.utility()));
                for (int i = 0; i < weights.length; i++) weights[i] -= rate * (error * row.features[i] / norm + 0.00001 * weights[i]);
            }
        }
        CandidatePolicyV2 model = CandidatePolicyV2.fromWeights(weights);
        return new Result(model, evaluate(model, training, deadline), evaluate(model, heldout, deadline), updates);
    }

    public static Metrics evaluate(CandidatePolicyV2 model, List<Example> examples, long deadline) {
        int count = 0, matched = 0, mineralBest = 0, mineralCorrect = 0, equipBest = 0, equipCorrect = 0;
        int miningCandidates = 0, invalidMining = 0, equipCandidates = 0, invalidEquip = 0, urgencyPairs = 0, urgencyCorrect = 0;
        int deliveryBest = 0, deliveryCorrect = 0, deliveryPairs = 0, deliveryPairsCorrect = 0;
        int noStore = 0, fabricatedStore = 0, toolRetention = 0, toolRetentionCorrect = 0;
        int deliveryUrgency = 0, deliveryUrgencyCorrect = 0, repeatedDelivery = 0, repeatedDeliveryCorrect = 0;
        double squared = 0, regret = 0, ablatedRegret = 0;
        int[] kindCount = new int[Kind.values().length], kindCorrect = new int[Kind.values().length], constantCorrect = new int[Kind.values().length];
        int[] tierCount = new int[3], tierCorrect = new int[3];
        var calmChoices = new HashMap<Long, Kind>();
        var deliveryChoices = new HashMap<String, Kind>();
        for (Example example : examples) {
            check(deadline); int best = 0, chosen = 0, ablated = 0; double top = Double.NEGATIVE_INFINITY, topAblated = Double.NEGATIVE_INFINITY;
            Observation noHistory = withoutEpisodeMemory(example.observation());
            for (int rowIndex = 0; rowIndex < example.rows().size(); rowIndex++) {
                Row row = example.rows().get(rowIndex); count++;
                if (row.utility() > example.rows().get(best).utility()) best = rowIndex;
                double score = model.score(row.features); squared += square(score - row.utility());
                if (score > top) { top = score; chosen = rowIndex; }
                // Recompute from erased episode input, not a feature-name heuristic: derived
                // features such as delivery.completed must lose their historical information too.
                double[] noMemory = CandidatePolicyV2.features(noHistory, row.candidate());
                double ablatedScore = model.score(noMemory); if (ablatedScore > topAblated) { topAblated = ablatedScore; ablated = rowIndex; }
                if (feature(row.features, "mineral.target") > 0) {
                    miningCandidates++;
                    var tool = example.observation().equipment().known() ? ToolCatalog.bestAvailable(ToolCatalog.Kind.PICKAXE, example.observation().equipment().remainingUses()).orElse(null) : null;
                    var target = example.observation().blocks().stream().filter(cell -> cell.position().equals(row.candidate().target())).findFirst().orElseThrow();
                    if (tool == null || !MineralCatalog.findByBlock(target.blockId()).orElseThrow().canMineWith(tool.itemId())) invalidMining++;
                }
                if (row.candidate().kind() == Kind.EQUIP) {
                    equipCandidates++; var tool = ToolCatalog.require(row.candidate().resourceId());
                    if (!example.observation().equipment().known() || example.observation().cargo().getOrDefault(tool.itemId(), 0) < 1
                            || ToolCatalog.bestAvailable(tool.kind(), example.observation().equipment().remainingUses()).isPresent()) invalidEquip++;
                }
            }
            Row actual = example.rows().get(best); boolean correct = chosen == best;
            kindCount[actual.candidate().kind().ordinal()]++; if (correct) { matched++; kindCorrect[actual.candidate().kind().ordinal()]++; }
            if (feature(actual.features, "mineral.target") > 0) {
                mineralBest++; if (correct) mineralCorrect++;
                int tier = (int) Math.round(feature(actual.features, "mineral.required_tier") * 2);
                tierCount[tier]++; if (correct) tierCorrect[tier]++;
            }
            if (actual.candidate().kind() == Kind.EQUIP) { equipBest++; if (correct) equipCorrect++; }
            regret += actual.utility() - example.rows().get(chosen).utility(); ablatedRegret += actual.utility() - example.rows().get(ablated).utility();
            for (Kind constant : Kind.values()) {
                int fixed = 0; for (int i = 0; i < example.rows().size(); i++) if (example.rows().get(i).candidate().kind() == constant) { fixed = i; break; }
                if (fixed == best) constantCorrect[constant.ordinal()]++;
            }
            Kind selected = example.rows().get(chosen).candidate().kind();
            int scenario = example.scenario(); String pairKey = example.seed() + ":";
            if (scenario >= 48 && actual.candidate().kind() == Kind.DEPOSIT) {
                deliveryBest++; if (correct) deliveryCorrect++;
            }
            if (scenario >= 48 && scenario < 56) deliveryChoices.put(pairKey + (scenario - 48), selected);
            if (scenario >= 56 && scenario < 64) {
                deliveryPairs++;
                if (deliveryChoices.get(pairKey + (scenario - 56)) == Kind.DEPOSIT && selected != Kind.DEPOSIT) deliveryPairsCorrect++;
            }
            if (scenario >= 64 && scenario < 68) { noStore++; if (selected == Kind.DEPOSIT) fabricatedStore++; }
            if (scenario == 68 || scenario == 70 || scenario == 72) {
                toolRetention++; if (selected == (scenario == 72 ? Kind.CRAFT : Kind.EQUIP)) toolRetentionCorrect++;
            }
            if (scenario == 72 || scenario == 74) deliveryChoices.put(pairKey + scenario, selected);
            if (scenario == 73 || scenario == 75) {
                deliveryUrgency++;
                Kind calm = deliveryChoices.get(pairKey + (scenario - 1));
                if (calm == (scenario == 73 ? Kind.CRAFT : Kind.DEPOSIT) && (selected == Kind.DRINK || selected == Kind.EAT)) deliveryUrgencyCorrect++;
            }
            if (scenario == 77) { repeatedDelivery++; if (selected == Kind.DEPOSIT) repeatedDeliveryCorrect++; }
            if (example.scenario() == 44) calmChoices.put(example.seed(), selected);
            if (example.scenario() == 45 && calmChoices.containsKey(example.seed())) {
                urgencyPairs++; if (calmChoices.get(example.seed()) == Kind.CRAFT && (selected == Kind.DRINK || selected == Kind.EAT)) urgencyCorrect++;
            }
        }
        int supported = 0, constantBest = 0; double recall = 0;
        for (int i = 0; i < kindCount.length; i++) { if (kindCount[i] > 0) { supported++; recall += (double) kindCorrect[i] / kindCount[i]; } constantBest = Math.max(constantBest, constantCorrect[i]); }
        return new Metrics(examples.size(), count, squared / Math.max(1, count), (double) matched / examples.size(), recall / Math.max(1, supported),
                (double) constantBest / examples.size(), regret / examples.size(), ablatedRegret / examples.size(), mineralBest,
                mineralBest == 0 ? 0 : (double) mineralCorrect / mineralBest, equipBest, equipBest == 0 ? 0 : (double) equipCorrect / equipBest,
                miningCandidates, invalidMining, equipCandidates, invalidEquip, urgencyPairs, urgencyCorrect,
                Map.of("wood", tierCount[0], "stone", tierCount[1], "iron", tierCount[2]),
                Map.of("wood", tierCount[0] == 0 ? 0 : (double) tierCorrect[0] / tierCount[0],
                        "stone", tierCount[1] == 0 ? 0 : (double) tierCorrect[1] / tierCount[1],
                        "iron", tierCount[2] == 0 ? 0 : (double) tierCorrect[2] / tierCount[2]),
                deliveryBest, deliveryBest == 0 ? 0 : (double) deliveryCorrect / deliveryBest, deliveryPairs, deliveryPairsCorrect,
                noStore, fabricatedStore, toolRetention, toolRetentionCorrect, deliveryUrgency, deliveryUrgencyCorrect,
                repeatedDelivery, repeatedDeliveryCorrect);
    }

    static Observation withoutEpisodeMemory(Observation view) {
        return new Observation(view.token(), view.residentId(), view.tick(), view.nextSequence(), view.position(),
                view.needs(), view.cargo(), view.blocks(), view.activeTask(), view.feedback(),
                AgentExperience.empty(view.residentId()), view.equipment(), view.localPeople(), view.localEvents());
    }

    private static void dataset(Path path, List<Example> training, List<Example> heldout, long deadline) throws Exception {
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            writer.write("source,split,seed,scenario,kind,resource,synthetic_utility," + String.join(",", CandidatePolicyV2.FEATURES)); writer.newLine();
            for (var split : List.of(Map.entry("train", training), Map.entry("heldout", heldout))) for (Example example : split.getValue()) {
                check(deadline);
                for (Row row : example.rows()) {
                    writer.write("synthetic-v2," + split.getKey() + "," + example.seed() + "," + example.scenario() + "," + row.candidate().kind() + "," + row.candidate().resourceId() + "," + row.utility());
                    for (double value : row.features) writer.write("," + value); writer.newLine();
                }
            }
        }
    }
    private static String metricJson(Metrics m) {
        return "{\"observations\":" + m.observations() + ",\"candidates\":" + m.candidates() + ",\"mse\":" + m.meanSquaredError()
                + ",\"exact_agreement\":" + m.agreement() + ",\"macro_recall\":" + m.macroRecall() + ",\"best_constant_kind\":" + m.bestConstantKindAgreement()
                + ",\"utility_regret\":" + m.utilityRegret() + ",\"memory_ablated_regret\":" + m.withoutMemoryRegret()
                + ",\"mineral_best_count\":" + m.mineralBest() + ",\"mineral_recall\":" + m.mineralRecall() + ",\"equip_best_count\":" + m.equipBest()
                + ",\"equip_recall\":" + m.equipRecall() + ",\"mining_candidates\":" + m.miningCandidates() + ",\"invalid_mining_candidates\":" + m.invalidMiningCandidates()
                + ",\"equip_candidates\":" + m.equipCandidates() + ",\"invalid_equip_candidates\":" + m.invalidEquipCandidates()
                + ",\"urgency_pairs\":" + m.urgencyPairs() + ",\"correct_urgency_pairs\":" + m.correctUrgencyPairs()
                + ",\"tier_best_counts\":" + tierJson(m.tierBestCounts()) + ",\"tier_recall\":" + tierJson(m.tierRecall())
                + ",\"delivery_best_count\":" + m.deliveryBest() + ",\"delivery_recall\":" + m.deliveryRecall()
                + ",\"delivery_pairs\":" + m.deliveryPairs() + ",\"correct_delivery_pairs\":" + m.correctDeliveryPairs()
                + ",\"no_store_observations\":" + m.noStoreObservations() + ",\"fabricated_store_choices\":" + m.fabricatedStoreChoices()
                + ",\"tool_retention_cases\":" + m.toolRetentionCases() + ",\"correct_tool_retention\":" + m.correctToolRetention()
                + ",\"delivery_urgency_pairs\":" + m.deliveryUrgencyPairs() + ",\"correct_delivery_urgency_pairs\":" + m.correctDeliveryUrgencyPairs()
                + ",\"repeated_delivery_cases\":" + m.repeatedDeliveryCases() + ",\"correct_repeated_delivery\":" + m.correctRepeatedDelivery() + "}";
    }
    private static String tierJson(Map<String, ? extends Number> values) { return "{\"wood\":" + values.get("wood") + ",\"stone\":" + values.get("stone") + ",\"iron\":" + values.get("iron") + "}"; }
    private static String manifest(Config config, Result result) {
        return "{\"format\":\"genesis-physical-pretraining-v2\",\"model_schema\":\"" + CandidatePolicyV2.MAGIC
                + "\",\"algorithm_semantics\":\"" + CandidatePolicyV2.SEMANTICS + "\",\"sensor_contract\":\"" + CandidatePolicyV2.SENSOR_CONTRACT
                + "\",\"catalog_sha256\":\"" + CandidatePolicyV2.CATALOG_SHA256 + "\",\"model_sha256\":\"" + result.model().sha256()
                + "\",\"source\":\"synthetic observations and utility priors; not RL or real Minecraft traces\",\"initial_weights\":\"all zero, no v1 weights\","
                + "\"objective\":\"need relief, ordinary craft/mining affordance gains, material reserve, owned mineral delivery; time, wear, tool opportunity and failed-work costs\","
                + "\"delivery_prior\":\"+0.22 for nonempty owned mineral cargo at DEPOSIT; -0.60 for storing a carried tool with known empty equipment slot; +0.30 per normalized previous successful same-target delivery cancels the existing attempts charge only for those successes\","
                + "\"revision_evidence\":\"first native v2 fixture acquired one coal but did not deliver; its designer objective also ranked MOVE above small-cargo delivery; no native rows used for fitting\","
                + "\"memory_ablation\":\"recompute every candidate feature from identical current observation with empty own episode memory; includes derived delivery and equipment history features\","
                + "\"train_seed_start\":" + TRAIN_SEED + ",\"train_seed_count\":" + config.trainSeeds() + ",\"heldout_seed_start\":" + HOLDOUT_SEED
                + ",\"heldout_seed_count\":" + config.holdoutSeeds() + ",\"scenarios_per_seed\":" + SCENARIOS_PER_SEED + ",\"epochs\":" + config.epochs()
                + ",\"timeout_seconds\":" + config.timeoutSeconds() + ",\"feature_count\":" + CandidatePolicyV2.FEATURES.size() + ",\"sample_updates\":" + result.sampleUpdates()
                + ",\"max_sample_updates\":" + MAX_UPDATES + ",\"social_goal_policy\":false,\"runtime_fallback\":false,"
                + "\"limitations\":[\"synthetic stocked-barrel prior\",\"visible fixture geometry is not native reachability evidence\",\"catalog yields are minimum priors; native exact drops remain authoritative\","
                + "\"no equipment replacement, machine smelting, social goals or long-horizon survival established\"]}\n";
    }
    private static Map<String, String> options(String[] args) {
        if (args.length % 2 != 0) throw new IllegalArgumentException("Each v2 option requires a value");
        var result = new HashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) if (!List.of("--out", "--epochs", "--train-seeds", "--holdout-seeds", "--timeout-seconds").contains(args[i])
                || result.putIfAbsent(args[i], args[i + 1]) != null) throw new IllegalArgumentException("Unknown/repeated v2 option");
        return result;
    }
    private static int number(Map<String, String> values, String key, int fallback) { return values.containsKey(key) ? Integer.parseInt(values.get(key)) : fallback; }
    private static double feature(double[] values, String name) { return values[CandidatePolicyV2.FEATURES.indexOf(name)]; }
    private static double square(double value) { return value * value; }
    private static void write(Path path, String text) throws Exception { Files.writeString(path, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
    private static void check(long deadline) { if (Thread.currentThread().isInterrupted()) throw new CancellationException("V2 training interrupted"); if (System.nanoTime() - deadline >= 0) throw new IllegalStateException("V2 training deadline exceeded"); }
}
