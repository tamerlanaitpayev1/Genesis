package dev.genesis.core.agent;

import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.production.Recipe;
import dev.genesis.core.production.SmeltingCatalog;
import dev.genesis.core.production.ToolCatalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/**
 * Separately fitted local equipment/mineral model. Old feature extraction is reused, NOT
 * old weights. Preferences remain entirely learned; masks encode observed affordances.
 * No quarry scan, other mind, global inventory or social goal is available to this class.
 */
public final class CandidatePolicyV2 implements AgentPolicy {
    public static final String MAGIC = "GENESIS_LOCAL_AGENT_V2";
    public static final int SCHEMA_VERSION = 2, MAX_CANDIDATES = 128, MAX_MODEL_BYTES = AgentPolicy.MAX_MODEL_BYTES;
    public static final String SEMANTICS = "linear-local-v2-known-tools-empty-equip-observed-minerals-fair16x128-equip1-craft24-tier-work-local-delivery3";
    public static final String SENSOR_CONTRACT = CandidatePolicy.SENSOR_CONTRACT
            + "-barrel-access-v1-visible-managed-available-unavailable-legacy-unknown";
    private static final int PER_KIND = 16;
    private static final List<Kind> KINDS = List.of(Kind.WAIT, Kind.CANCEL, Kind.MOVE, Kind.HARVEST, Kind.DRINK,
            Kind.EAT, Kind.DEPOSIT, Kind.REST, Kind.WITHDRAW, Kind.CRAFT, Kind.PLACE, Kind.EQUIP);
    private static final List<String> BODY = List.of("bias", "hunger", "thirst", "fatigue", "injury", "cargo", "food", "wood");
    private static final List<String> CONTEXT = List.of("equipment_known", "pick_present", "pick_tier", "pick_remaining", "materials", "sticks", "planks");
    private static final List<String> FAMILIES = List.of("stone", "granite", "diorite", "andesite", "coal", "iron", "copper", "gold", "tin", "lead", "uranium");
    private static final List<String> EXTRAS = extras();
    public static final List<String> FEATURES = featureNames();
    private static final Map<String, Integer> INDEX = indices();
    private static final List<ToolCatalog.Tool> SORTED_TOOLS = ToolCatalog.tools().values().stream().sorted(Comparator.comparing(ToolCatalog.Tool::itemId)).toList();
    private static final List<MineralCatalog.Mineral> SORTED_MINERALS = MineralCatalog.minerals().stream()
            .sorted(Comparator.comparing(mineral -> String.join(",", mineral.blockIds()))).toList();
    private static final List<String> MINERAL_DROPS = MineralCatalog.minerals().stream().map(MineralCatalog.Mineral::dropItem).distinct().toList();
    private static final List<Recipe> ORDINARY_RECIPES = ProductionCatalog.recipes().values().stream().filter(CandidatePolicyV2::ordinary)
            .sorted(Comparator.comparing(Recipe::id)).toList();
    public static final String CATALOG_SHA256 = digest(catalogDefinition());
    private static final Comparator<Position> POSITIONS = Comparator.comparingInt(Position::x).thenComparingInt(Position::y).thenComparingInt(Position::z);
    private final double[] weights;
    private final String encoded, hash;

    private CandidatePolicyV2(double[] values) {
        if (values == null || values.length != FEATURES.size()) throw new IllegalArgumentException("Wrong v2 feature count");
        weights = values.clone();
        for (double value : weights) if (!Double.isFinite(value) || Math.abs(value) > 1_000_000)
            throw new IllegalArgumentException("Invalid v2 model weight");
        StringBuilder text = new StringBuilder(header());
        for (int i = 0; i < weights.length; i++) text.append(FEATURES.get(i)).append('=').append(Double.toHexString(weights[i])).append('\n');
        encoded = text.toString(); hash = digest(encoded);
    }

    public static CandidatePolicyV2 fromWeights(double[] weights) { return new CandidatePolicyV2(weights); }
    @Override public int version() { return SCHEMA_VERSION; }
    @Override public String semantics() { return SEMANTICS; }
    @Override public String sensorContract() { return SENSOR_CONTRACT; }
    @Override public String encode() { return encoded; }
    @Override public String sha256() { return hash; }
    public double[] weights() { return weights.clone(); }

    public static CandidatePolicyV2 decode(String text) {
        if (text == null || text.length() > MAX_MODEL_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_MODEL_BYTES)
            throw new IllegalArgumentException("Missing or oversized v2 model");
        String prefix = header();
        if (!text.startsWith(prefix)) throw new IllegalArgumentException("Incompatible v2 schema, algorithm, sensor or catalog contract");
        String[] rows = text.substring(prefix.length()).split("\n", -1);
        if (rows.length != FEATURES.size() + 1 || !rows[rows.length - 1].isEmpty()) throw new IllegalArgumentException("Wrong v2 model row count");
        double[] weights = new double[FEATURES.size()];
        for (int i = 0; i < weights.length; i++) {
            interrupted();
            String name = FEATURES.get(i) + "=";
            if (!rows[i].startsWith(name)) throw new IllegalArgumentException("Wrong v2 feature order");
            try { weights[i] = Double.parseDouble(rows[i].substring(name.length())); }
            catch (NumberFormatException bad) { throw new IllegalArgumentException("Malformed v2 weight", bad); }
        }
        CandidatePolicyV2 model = fromWeights(weights);
        if (!model.encode().equals(text)) throw new IllegalArgumentException("Noncanonical v2 encoding");
        return model;
    }

    @Override public CandidatePolicy.Decision decide(Observation view) { return decide(view, null); }

    public CandidatePolicy.Decision decide(Observation view, SelectionDiagnostic.Capture capture) {
        List<Intent> candidates = candidates(view);
        Intent best = null; double bestScore = Double.NEGATIVE_INFINITY;
        for (Intent candidate : candidates) {
            interrupted(); double score = score(features(view, candidate));
            if (capture != null) capture.candidate(candidate, score, 0, score);
            if (best == null || score > bestScore) { best = candidate; bestScore = score; }
        }
        var decision = new CandidatePolicy.Decision(best, bestScore, candidates.size(), hash);
        if (capture != null) capture.selected(decision, null);
        return decision;
    }

    public double score(double[] features) {
        if (features == null || features.length != weights.length) throw new IllegalArgumentException("Wrong v2 feature count");
        double score = 0;
        for (int i = 0; i < weights.length; i++) {
            if ((i & 31) == 0) interrupted();
            if (!Double.isFinite(features[i]) || Math.abs(features[i]) > 1) throw new IllegalArgumentException("Invalid bounded v2 feature");
            score += weights[i] * features[i];
        }
        return score;
    }

    public static List<Intent> candidates(Observation view) {
        Objects.requireNonNull(view, "observation"); interrupted();
        var buckets = new EnumMap<Kind, List<Intent>>(Kind.class);
        for (Kind kind : KINDS) buckets.put(kind, new ArrayList<>());
        List<Intent> legacyCandidates = CandidatePolicy.candidates(view);
        var accessibleCells = view.blocks().stream().filter(block -> !AgentContainerAccess.unavailable(block)).toList();
        if (accessibleCells.size() == view.blocks().size()) {
            for (Intent candidate : legacyCandidates) buckets.get(candidate.kind()).add(candidate);
        } else {
            // Preserve other actions from the full observation: an inaccessible barrel may
            // still physically support a MOVE/PLACE cell above it. Mask only inventory use.
            for (Intent candidate : legacyCandidates) if (!containerUse(candidate.kind())) buckets.get(candidate.kind()).add(candidate);
            var accessView = new Observation(view.token(), view.residentId(), view.tick(), view.nextSequence(),
                    view.position(), view.needs(), view.cargo(), accessibleCells, view.activeTask(), view.feedback(),
                    view.memory(), view.equipment(), view.localPeople(), view.localEvents());
            // Filter before the inherited per-kind cap, so dense unavailable barrels cannot
            // crowd accessible ones out. This copy is used for inventory candidate enumeration
            // only; scores, features, traces and all other affordances use the original view.
            for (Intent candidate : CandidatePolicy.candidates(accessView)) if (containerUse(candidate.kind()))
                buckets.get(candidate.kind()).add(candidate);
        }
        var minerals = new ArrayList<Intent>();
        ToolCatalog.Tool pick = equipped(view, ToolCatalog.Kind.PICKAXE);
        long cargo = total(view.cargo());
        if (view.equipment().known() && pick != null) {
            for (SeenBlock block : view.blocks().stream().sorted(Comparator.comparing(SeenBlock::position, POSITIONS)).toList()) {
                interrupted();
                var mineral = MineralCatalog.findByBlock(block.blockId());
                if (mineral.isPresent() && mineral.get().canMineWith(pick.itemId()) && cargo + mineral.get().dropCount() <= 64
                        && minerals.size() < PER_KIND)
                    minerals.add(new Intent(view.token(), view.nextSequence(), Kind.HARVEST, block.position()));
            }
        }
        // Dense plants and dense minerals each retain a share of the bounded HARVEST budget.
        var plants = buckets.get(Kind.HARVEST); var harvest = new ArrayList<Intent>();
        for (int i = 0; i < PER_KIND && harvest.size() < PER_KIND; i++) {
            if (i < plants.size()) harvest.add(plants.get(i));
            if (i < minerals.size() && harvest.size() < PER_KIND) harvest.add(minerals.get(i));
        }
        buckets.put(Kind.HARVEST, harvest);
        if (view.equipment().known()) for (ToolCatalog.Tool tool : SORTED_TOOLS) {
            interrupted();
            if (view.cargo().getOrDefault(tool.itemId(), 0) > 0 && equipped(view, tool.kind()) == null)
                buckets.get(Kind.EQUIP).add(new Intent(view.token(), view.nextSequence(), Kind.EQUIP, null, tool.itemId(), 1));
        }
        var result = new ArrayList<Intent>();
        for (int round = 0; round < PER_KIND; round++) for (Kind kind : KINDS) {
            interrupted();
            if (buckets.get(kind).size() > round) result.add(buckets.get(kind).get(round));
            if (result.size() == MAX_CANDIDATES) return List.copyOf(result);
        }
        return List.copyOf(result);
    }

    private static boolean containerUse(Kind kind) {
        return kind == Kind.EAT || kind == Kind.WITHDRAW || kind == Kind.DEPOSIT;
    }

    public static double[] features(Observation view, Intent action) {
        Objects.requireNonNull(view); Objects.requireNonNull(action); interrupted();
        if (!view.token().equals(action.token()) || view.nextSequence() != action.sequence()) throw new IllegalArgumentException("Wrong v2 observation authority");
        int kind = KINDS.indexOf(action.kind());
        if (kind < 0) throw new IllegalArgumentException("Action outside v2 vocabulary");
        double[] f = new double[FEATURES.size()];
        int old = CandidatePolicy.FEATURES.size();
        if (action.kind() != Kind.EQUIP) System.arraycopy(CandidatePolicy.features(view, action), 0, f, 0, old);
        else {
            f[old] = 1; f[old + 1] = view.needs().hunger() / 100; f[old + 2] = view.needs().thirst() / 100;
            f[old + 3] = view.needs().fatigue() / 100; f[old + 4] = 1 - view.needs().health() / 100;
            f[old + 5] = unit(total(view.cargo()) / 64.0);
            f[old + 6] = unit((count(view.cargo(), "minecraft:sweet_berries") + count(view.cargo(), "minecraft:bread")) / 16.0);
            f[old + 7] = unit((count(view.cargo(), "minecraft:oak_log") + count(view.cargo(), "minecraft:oak_planks")) / 16.0);
        }
        ToolCatalog.Tool pick = equipped(view, ToolCatalog.Kind.PICKAXE);
        int context = old + BODY.size() + kind * CONTEXT.size();
        f[context] = yes(view.equipment().known()); f[context + 1] = yes(pick != null);
        if (pick != null) { f[context + 2] = pick.rank() / 2.0; f[context + 3] = view.equipment().remainingUses().get(pick.itemId()) / (double) pick.maxUses(); }
        long materials = 0;
        for (String item : MINERAL_DROPS) materials += count(view.cargo(), item);
        f[context + 4] = unit(materials / 64.0); f[context + 5] = unit(count(view.cargo(), "minecraft:stick") / 16.0);
        f[context + 6] = unit(count(view.cargo(), "minecraft:oak_planks") / 16.0);
        if (action.kind() == Kind.DEPOSIT) {
            // Observed own contents and experience only. These features neither select an action
            // nor claim that the visible barrel is accessible/owned/non-full.
            put(f, "delivery.mineral_present", yes(materials > 0));
            boolean usableCarriedTool = false;
            if (view.equipment().known()) for (ToolCatalog.Tool tool : SORTED_TOOLS) {
                interrupted();
                if (count(view.cargo(), tool.itemId()) > 0 && equipped(view, tool.kind()) == null) usableCarriedTool = true;
            }
            put(f, "delivery.ready_tool_cost", yes(usableCarriedTool));
            put(f, "delivery.completed", f[INDEX.get("memory.exact.completed")]);
        }
        SeenBlock target = null;
        for (SeenBlock cell : view.blocks()) if (cell.position().equals(action.target())) { target = cell; break; }
        if (action.target() != null && target == null) throw new IllegalArgumentException("Unobserved v2 target");
        var mineral = target == null ? null : MineralCatalog.findByBlock(target.blockId()).orElse(null);
        ToolCatalog.Tool selected = ToolCatalog.find(action.resourceId()).orElse(null);
        if (selected != null && (action.kind() == Kind.EQUIP || action.kind() == Kind.CRAFT)) {
            put(f, "selected.pickaxe", yes(selected.kind() == ToolCatalog.Kind.PICKAXE));
            put(f, "selected.axe", yes(selected.kind() == ToolCatalog.Kind.AXE)); put(f, "selected.hoe", yes(selected.kind() == ToolCatalog.Kind.HOE));
            put(f, "selected.tier", selected.rank() / 2.0);
            boolean empty = view.equipment().known() && equipped(view, selected.kind()) == null;
            put(f, "selected.empty_slot", yes(empty)); put(f, "selected.carried", unit(count(view.cargo(), selected.itemId()) / 4.0));
            int unlocks = 0;
            if (empty && selected.kind() == ToolCatalog.Kind.PICKAXE) for (SeenBlock cell : view.blocks()) {
                interrupted(); var candidate = MineralCatalog.findByBlock(cell.blockId());
                if (candidate.isPresent() && candidate.get().canMineWith(selected.itemId())) unlocks++;
            }
            put(f, "selected.observed_mine_unlock", unit(unlocks / 16.0));
        }
        if (action.kind() == Kind.HARVEST && mineral != null) {
            put(f, "mineral.target", 1); put(f, "mineral.required_tier", mineral.minimumPickaxeTier() / 2.0);
            put(f, "mineral.work", unit(workTicks(mineral, pick) / 400.0)); put(f, "mineral.minimum_yield", unit(mineral.dropCount() / 64.0));
            put(f, "mineral.own_drop", unit(count(view.cargo(), mineral.dropItem()) / 16.0));
            put(f, "mineral.wear_risk", pick == null ? 0 : 1.0 / view.equipment().remainingUses().get(pick.itemId()));
            if (FAMILIES.contains(mineral.id())) put(f, "mineral.family." + mineral.id(), 1);
            put(f, "capability.work", unit(workTicks(mineral, pick) / 400.0));
        }
        if (action.kind() == Kind.EQUIP) put(f, "capability.work", 1.0 / 400);
        if (action.kind() == Kind.CRAFT && selected != null) put(f, "capability.work", 24.0 / 400);
        put(f, "capability.craft_unlock", craftUnlock(view, action, mineral));
        ToolCatalog.Kind relevant = selected != null ? selected.kind() : mineral != null ? ToolCatalog.Kind.PICKAXE
                : target != null && target.blockId().equals("minecraft:oak_log") ? ToolCatalog.Kind.AXE : null;
        ToolCatalog.Tool existing = relevant == null ? null : equipped(view, relevant);
        if (existing != null) {
            put(f, "relevant_tool.present", 1); put(f, "relevant_tool.tier", existing.rank() / 2.0);
            put(f, "relevant_tool.remaining", view.equipment().remainingUses().get(existing.itemId()) / (double) existing.maxUses());
        }
        if (action.kind() == Kind.EQUIP) for (AgentExperience.Episode episode : view.memory().episodes()) {
            interrupted();
            if (episode.action().kind() != Kind.EQUIP || !episode.action().resourceId().equals(action.resourceId())) continue;
            add(f, "equip.memory.attempts", 1.0 / AgentExperience.MAX_EPISODES);
            if (episode.after() == null) continue;
            add(f, "equip.memory.cancelled", yes(episode.result().equals("CANCELLED")) / AgentExperience.MAX_EPISODES);
            add(f, "equip.memory.completed", yes(episode.result().equals("COMPLETED")) / AgentExperience.MAX_EPISODES);
            if (episode.accepted().equipment().known() && episode.after().equipment().known()) {
                double gain = (episode.after().equipment().remainingUses().size() - episode.accepted().equipment().remainingUses().size()) / 3.0;
                add(f, "equip.memory.tool_gain", gain / AgentExperience.MAX_EPISODES);
            }
        }
        return f;
    }

    /** Capability delta only from own materials and an already observed ordinary workbench. */
    private static double craftUnlock(Observation view, Intent action, MineralCatalog.Mineral mineral) {
        if (action.kind() != Kind.CRAFT && !(action.kind() == Kind.HARVEST && mineral != null)) return 0;
        var after = new HashMap<>(view.cargo());
        if (action.kind() == Kind.CRAFT) {
            Recipe recipe = ProductionCatalog.find(action.resourceId()).filter(CandidatePolicyV2::ordinary).orElse(null);
            if (recipe == null || !recipe.canCraft(view.cargo(), true)) return 0;
            recipe.inputs().forEach((item, count) -> change(after, item, -count));
            recipe.outputs().forEach((item, count) -> change(after, item, count));
        } else change(after, mineral.dropItem(), mineral.dropCount());
        boolean bench = view.blocks().stream().anyMatch(block -> block.blockId().equals("minecraft:crafting_table"));
        int unlocked = 0;
        for (Recipe recipe : ORDINARY_RECIPES) {
            interrupted();
            if (!recipe.canCraft(view.cargo(), bench) && recipe.canCraft(after, bench)) unlocked++;
        }
        return unit(unlocked / 16.0);
    }

    public static String catalogDefinition() {
        StringBuilder result = new StringBuilder("genesis-agent-catalog-v2\n");
        for (ToolCatalog.Tool tool : SORTED_TOOLS)
            result.append("tool|").append(tool.itemId()).append('|').append(tool.kind()).append('|').append(tool.rank()).append('|').append(tool.maxUses()).append('\n');
        for (MineralCatalog.Mineral mineral : SORTED_MINERALS)
            result.append("mineral|").append(mineral.id()).append('|').append(String.join(",", mineral.blockIds())).append('|').append(mineral.dropItem())
                    .append('|').append(mineral.dropCount()).append('|').append(mineral.minimumPickaxeTier()).append('|').append(mineral.workTicks()).append('\n');
        for (Recipe recipe : ORDINARY_RECIPES)
            result.append("recipe|").append(recipe.id()).append('|').append(recipe.requiresWorkbench()).append('|')
                    .append(new TreeMap<>(recipe.inputs())).append('|').append(new TreeMap<>(recipe.outputs())).append('\n');
        return result.toString();
    }

    private static String header() { return MAGIC + "\nschema=" + SCHEMA_VERSION + "\nsemantics=" + SEMANTICS + "\nsensor=" + SENSOR_CONTRACT
            + "\nbase=" + CandidatePolicy.SEMANTICS + "\ncatalog=" + CATALOG_SHA256 + "\ncandidates=" + MAX_CANDIDATES + "\nfeatures=" + String.join(",", FEATURES) + "\n"; }
    private static List<String> featureNames() {
        var names = new ArrayList<>(CandidatePolicy.FEATURES);
        for (String value : BODY) names.add("equip." + value);
        for (Kind kind : KINDS) for (String value : CONTEXT) names.add("v2." + kind.name().toLowerCase(Locale.ROOT) + "." + value);
        names.addAll(EXTRAS);
        if (names.size() > 256) throw new IllegalStateException("V2 feature budget exceeded");
        return List.copyOf(names);
    }
    private static List<String> extras() {
        var names = new ArrayList<>(List.of("selected.pickaxe", "selected.axe", "selected.hoe", "selected.tier", "selected.empty_slot", "selected.observed_mine_unlock", "selected.carried",
                "mineral.target", "mineral.required_tier", "mineral.work", "mineral.minimum_yield", "mineral.wear_risk", "mineral.own_drop"));
        for (String family : FAMILIES) names.add("mineral.family." + family);
        names.addAll(List.of("capability.craft_unlock", "capability.work", "equip.memory.attempts", "equip.memory.cancelled", "equip.memory.completed", "equip.memory.tool_gain",
                "relevant_tool.present", "relevant_tool.tier", "relevant_tool.remaining",
                "delivery.mineral_present", "delivery.ready_tool_cost", "delivery.completed"));
        return List.copyOf(names);
    }
    private static Map<String, Integer> indices() { var result = new LinkedHashMap<String, Integer>(); for (int i = 0; i < FEATURES.size(); i++) result.put(FEATURES.get(i), i); return Map.copyOf(result); }
    private static ToolCatalog.Tool equipped(Observation view, ToolCatalog.Kind kind) {
        if (!view.equipment().known()) return null;
        // Snapshot validation guarantees at most one positive-durability tool per kind.
        for (var entry : view.equipment().remainingUses().entrySet()) {
            ToolCatalog.Tool tool = ToolCatalog.require(entry.getKey());
            if (tool.kind() == kind) return tool;
        }
        return null;
    }
    private static boolean ordinary(Recipe recipe) { return !recipe.id().equals(ProductionCatalog.SAWN_PLANKS) && SmeltingCatalog.find(recipe.id()).isEmpty(); }
    private static int workTicks(MineralCatalog.Mineral mineral, ToolCatalog.Tool pick) { int tier = pick == null ? 0 : pick.rank(), base = mineral.workTicks(); return tier == 2 ? (base + 1) / 2 : tier == 1 ? (base * 2 + 2) / 3 : base; }
    private static void change(Map<String, Integer> values, String item, int delta) { long next = (long) values.getOrDefault(item, 0) + delta; if (next <= 0) values.remove(item); else values.put(item, (int) Math.min(Integer.MAX_VALUE, next)); }
    private static long count(Map<String, Integer> values, String item) { return values.getOrDefault(item, 0); }
    private static long total(Map<String, Integer> values) { long sum = 0; for (int value : values.values()) sum += value; return sum; }
    private static void put(double[] values, String key, double value) { values[INDEX.get(key)] = value; }
    private static void add(double[] values, String key, double value) { values[INDEX.get(key)] += value; }
    private static double yes(boolean condition) { return condition ? 1 : 0; }
    private static double unit(double value) { return Math.max(0, Math.min(1, value)); }
    private static void interrupted() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("V2 local policy interrupted"); }
    private static String digest(String text) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); } }
}
