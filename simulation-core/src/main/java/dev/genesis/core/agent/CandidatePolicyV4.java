package dev.genesis.core.agent;

import dev.genesis.core.production.ToolCatalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/**
 * New affordance vocabulary, not a trained model. V1/V2/V3 artifacts remain frozen.
 * Food and agriculture use only the issued local cells and this resident's cargo/tools.
 * A candidate never promises light, hydration, reachability, free stock or native success.
 */
public final class CandidatePolicyV4 implements AgentPolicy {
    public static final String MAGIC = "GENESIS_LOCAL_AGENT_V4";
    public static final int SCHEMA_VERSION = 4, MAX_CANDIDATES = 128, MAX_MODEL_BYTES = AgentPolicy.MAX_MODEL_BYTES;
    public static final String SEMANTICS = "linear-local-v4-v3prefix256-ownfood-explicit1-till-knownhoe-soilair-plant-observedpair-owned1-agriwithdraw-unknownstock-itemfair24-kindfair128-first-tie";
    public static final String SENSOR_CONTRACT = CandidatePolicyV3.SENSOR_CONTRACT + "-v4-ownfood-agriculture-observed-pairs-no-light-or-stock-assertion";
    private static final int PER_KIND = 24;
    private static final String SEEDS = "minecraft:wheat_seeds", BERRIES = "minecraft:sweet_berries", SAPLING = "minecraft:oak_sapling";
    private static final List<String> PLANTS = List.of(SEEDS, BERRIES, SAPLING);
    // This deliberately conservative subset is not the full vanilla dirt/support tag.
    private static final List<String> PLANT_SOILS = List.of("minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:podzol", "minecraft:farmland");
    private static final List<String> TILL_SOILS = List.of("minecraft:grass_block", "minecraft:dirt", "minecraft:dirt_path", "minecraft:coarse_dirt");
    private static final List<String> AGRI_WITHDRAW = List.of(SEEDS, BERRIES, SAPLING,
            "minecraft:wooden_hoe", "minecraft:stone_hoe", "minecraft:iron_hoe");
    private static final List<Kind> KINDS = List.of(Kind.WAIT, Kind.CANCEL, Kind.MOVE, Kind.HARVEST, Kind.DRINK,
            Kind.EAT, Kind.EAT_CARRIED, Kind.DEPOSIT, Kind.REST, Kind.WITHDRAW, Kind.CRAFT, Kind.PLACE, Kind.EQUIP, Kind.TILL);
    private static final List<String> GROUPS = List.of("eat_carried", "till", "plant", "agri_withdraw");
    private static final List<String> BODY = List.of("bias", "hunger", "thirst", "fatigue", "injury", "cargo", "edible", "seeds", "berries", "saplings", "hoe_present", "hoe_remaining");
    private static final List<String> EXTRA = List.of("v4.food.requested_count", "v4.food.predicted_relief", "v4.food.plantable_cost",
            "v4.farm.target_distance", "v4.farm.soil.farmland", "v4.farm.soil.tillable", "v4.farm.soil.coarse",
            "v4.farm.water_observed", "v4.farm.moisture_known", "v4.farm.moisture", "v4.farm.selected_seed",
            "v4.farm.selected_berry", "v4.farm.selected_sapling", "v4.memory.exact.cancelled", "v4.memory.exact.completed", "v4.memory.exact.hunger_gain");
    public static final List<String> EXTRA_FEATURES = extraNames();
    public static final List<String> FEATURES = featureNames();
    public static final String CATALOG_SHA256 = digest(catalogDefinition());
    private static final Comparator<Position> POSITIONS = Comparator.comparingInt(Position::x).thenComparingInt(Position::y).thenComparingInt(Position::z);
    private final double[] weights;
    private final String encoded, hash;

    private CandidatePolicyV4(double[] values) {
        if (values == null || values.length != FEATURES.size()) throw new IllegalArgumentException("Wrong V4 feature count");
        weights = values.clone(); var text = new StringBuilder(header());
        for (int i = 0; i < weights.length; i++) {
            if (!Double.isFinite(weights[i]) || Math.abs(weights[i]) > 1_000_000) throw new IllegalArgumentException("Invalid V4 model weight");
            text.append(FEATURES.get(i)).append('=').append(Double.toHexString(weights[i])).append('\n');
        }
        encoded = text.toString(); hash = digest(encoded);
    }
    public static CandidatePolicyV4 fromWeights(double[] weights) { return new CandidatePolicyV4(weights); }
    @Override public int version() { return SCHEMA_VERSION; }
    @Override public String semantics() { return SEMANTICS; }
    @Override public String sensorContract() { return SENSOR_CONTRACT; }
    @Override public String encode() { return encoded; }
    @Override public String sha256() { return hash; }
    public double[] weights() { return weights.clone(); }

    public static CandidatePolicyV4 decode(String text) {
        if (text == null || text.length() > MAX_MODEL_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_MODEL_BYTES)
            throw new IllegalArgumentException("Missing or oversized V4 model");
        String prefix = header();
        if (!text.startsWith(prefix)) throw new IllegalArgumentException("Incompatible V4 feature/sensor/catalog semantics");
        String[] rows = text.substring(prefix.length()).split("\n", -1);
        if (rows.length != FEATURES.size() + 1 || !rows[rows.length - 1].isEmpty()) throw new IllegalArgumentException("Wrong V4 model row count");
        var values = new double[FEATURES.size()];
        for (int i = 0; i < values.length; i++) {
            interrupted(); String key = FEATURES.get(i) + "=";
            if (!rows[i].startsWith(key)) throw new IllegalArgumentException("Wrong V4 feature order");
            try { values[i] = Double.parseDouble(rows[i].substring(key.length())); }
            catch (NumberFormatException bad) { throw new IllegalArgumentException("Malformed V4 weight", bad); }
        }
        var result = fromWeights(values);
        if (!result.encode().equals(text)) throw new IllegalArgumentException("Noncanonical V4 encoding");
        return result;
    }

    @Override public CandidatePolicy.Decision decide(Observation view) { return decide(view, null); }
    public CandidatePolicy.Decision decide(Observation view, SelectionDiagnostic.Capture capture) {
        List<Intent> choices = candidates(view); Intent best = null; double bestScore = Double.NEGATIVE_INFINITY;
        for (Intent choice : choices) {
            interrupted(); double value = score(features(view, choice));
            if (capture != null) capture.candidate(choice, value, 0, value);
            if (best == null || value > bestScore) { best = choice; bestScore = value; }
        }
        var result = new CandidatePolicy.Decision(best, bestScore, choices.size(), hash);
        if (capture != null) capture.selected(result, null);
        return result;
    }
    public double score(double[] values) {
        if (values == null || values.length != weights.length) throw new IllegalArgumentException("Wrong V4 feature count");
        double score = 0;
        for (int i = 0; i < weights.length; i++) {
            if ((i & 31) == 0) interrupted();
            if (!Double.isFinite(values[i]) || Math.abs(values[i]) > 1) throw new IllegalArgumentException("Invalid bounded V4 feature");
            score += weights[i] * values[i];
        }
        return score;
    }

    public static List<Intent> candidates(Observation view) {
        validate(view); Map<Position, SeenBlock> cells = cells(view);
        List<SeenBlock> ordered = cells.values().stream().sorted(Comparator.comparing(SeenBlock::position, POSITIONS)).toList();
        var buckets = new EnumMap<Kind, List<Intent>>(Kind.class);
        for (Kind kind : KINDS) buckets.put(kind, new ArrayList<>());
        for (Intent action : CandidatePolicyV3.candidates(view)) buckets.get(action.kind()).add(action);

        for (String item : AgentFood.items().stream().sorted().toList()) {
            interrupted();
            if (view.cargo().getOrDefault(item, 0) > 0)
                buckets.get(Kind.EAT_CARRIED).add(new Intent(view.token(), view.nextSequence(), Kind.EAT_CARRIED, null, item, 1));
        }
        if (hoe(view) != null) for (SeenBlock soil : ordered) {
            interrupted(); SeenBlock above = offset(cells, soil.position(), 1);
            if (TILL_SOILS.contains(soil.blockId()) && above != null && air(above.blockId()))
                buckets.get(Kind.TILL).add(new Intent(view.token(), view.nextSequence(), Kind.TILL, soil.position()));
        }
        var placementFamilies = new ArrayList<List<Intent>>(); placementFamilies.add(buckets.get(Kind.PLACE));
        for (String item : PLANTS) {
            var family = new ArrayList<Intent>();
            if (view.cargo().getOrDefault(item, 0) > 0) for (SeenBlock cell : ordered) {
                interrupted(); SeenBlock soil = offset(cells, cell.position(), -1);
                if (!cell.position().equals(view.position()) && air(cell.blockId()) && soil != null && supports(item, soil.blockId()))
                    family.add(new Intent(view.token(), view.nextSequence(), Kind.PLACE, cell.position(), item, 1));
            }
            placementFamilies.add(family);
        }
        buckets.put(Kind.PLACE, interleave(placementFamilies));
        var withdrawalFamilies = new ArrayList<List<Intent>>(); withdrawalFamilies.add(buckets.get(Kind.WITHDRAW));
        if (total(view.cargo()) < 64) for (String item : AGRI_WITHDRAW) {
            var family = new ArrayList<Intent>();
            for (SeenBlock cell : ordered) {
                interrupted();
                if (cell.blockId().equals("minecraft:barrel") && !AgentContainerAccess.unavailable(cell))
                    family.add(new Intent(view.token(), view.nextSequence(), Kind.WITHDRAW, cell.position(), item, 1));
            }
            withdrawalFamilies.add(family);
        }
        buckets.put(Kind.WITHDRAW, interleave(withdrawalFamilies));
        var result = new ArrayList<Intent>();
        for (int round = 0; round < PER_KIND; round++) for (Kind kind : KINDS) {
            interrupted(); if (buckets.get(kind).size() > round) result.add(buckets.get(kind).get(round));
            if (result.size() == MAX_CANDIDATES) return List.copyOf(result);
        }
        return List.copyOf(result);
    }

    /** The first256 retain exactly their old meanings for every V3 action kind. */
    public static double[] features(Observation view, Intent action) {
        validate(view); Objects.requireNonNull(action); Map<Position, SeenBlock> cells = cells(view);
        if (!view.token().equals(action.token()) || view.nextSequence() != action.sequence()) throw new IllegalArgumentException("Wrong V4 observation authority");
        if (!KINDS.contains(action.kind())) throw new IllegalArgumentException("Action outside V4 vocabulary");
        if (action.target() != null && !cells.containsKey(action.target())) throw new IllegalArgumentException("Unobserved V4 target");
        double[] f = action.kind() == Kind.EAT_CARRIED || action.kind() == Kind.TILL ? new double[FEATURES.size()]
                : Arrays.copyOf(CandidatePolicyV3.features(view, action), FEATURES.size());
        int group = group(action);
        if (group < 0) return f;
        int at = CandidatePolicyV3.FEATURES.size() + group * BODY.size();
        f[at] = 1; f[at + 1] = view.needs().hunger() / 100; f[at + 2] = view.needs().thirst() / 100;
        f[at + 3] = view.needs().fatigue() / 100; f[at + 4] = 1 - view.needs().health() / 100;
        f[at + 5] = unit(total(view.cargo()) / 64.0);
        long edible = 0; for (String item : AgentFood.items()) edible += view.cargo().getOrDefault(item, 0);
        f[at + 6] = unit(edible / 16.0); f[at + 7] = unit(view.cargo().getOrDefault(SEEDS, 0) / 16.0);
        f[at + 8] = unit(view.cargo().getOrDefault(BERRIES, 0) / 16.0); f[at + 9] = unit(view.cargo().getOrDefault(SAPLING, 0) / 16.0);
        ToolCatalog.Tool hoe = hoe(view);
        if (hoe != null) { f[at + 10] = 1; f[at + 11] = view.equipment().remainingUses().get(hoe.itemId()) / (double) hoe.maxUses(); }
        int extra = CandidatePolicyV3.FEATURES.size() + GROUPS.size() * BODY.size();
        if (action.kind() == Kind.EAT_CARRIED) {
            if (!AgentFood.supported(action.resourceId())) throw new IllegalArgumentException("Unsupported carried food");
            f[extra] = unit(view.cargo().getOrDefault(action.resourceId(), 0) / 16.0);
            f[extra + 1] = Math.min(view.needs().hunger(), AgentFood.hungerReduction(action.resourceId())) / 100;
            f[extra + 2] = action.resourceId().equals(BERRIES) ? 1 : 0;
        }
        SeenBlock soil = action.kind() == Kind.TILL ? cells.get(action.target())
                : action.kind() == Kind.PLACE ? offset(cells, action.target(), -1) : null;
        if (action.kind() == Kind.TILL || action.kind() == Kind.PLACE)
            f[extra + 3] = unit(distance(view.position(), action.target()) / 6);
        if (soil != null) {
            f[extra + 4] = soil.blockId().equals("minecraft:farmland") ? 1 : 0;
            f[extra + 5] = TILL_SOILS.contains(soil.blockId()) ? 1 : 0;
            f[extra + 6] = soil.blockId().equals("minecraft:coarse_dirt") ? 1 : 0;
            for (SeenBlock cell : view.blocks()) if (cell.blockId().equals("minecraft:water")
                    && Math.abs((long) cell.position().x() - soil.position().x()) <= 4
                    && Math.abs((long) cell.position().z() - soil.position().z()) <= 4
                    && cell.position().y() >= soil.position().y() && cell.position().y() <= soil.position().y() + 1) {
                f[extra + 7] = 1; break;
            }
            String moisture = soil.properties().get("moisture");
            if (soil.blockId().equals("minecraft:farmland") && moisture != null && moisture.matches("[0-7]")) {
                f[extra + 8] = 1; f[extra + 9] = Integer.parseInt(moisture) / 7.0;
            }
        }
        f[extra + 10] = action.resourceId().equals(SEEDS) ? 1 : 0;
        f[extra + 11] = action.resourceId().equals(BERRIES) ? 1 : 0;
        f[extra + 12] = action.resourceId().equals(SAPLING) ? 1 : 0;
        for (AgentExperience.Episode episode : view.memory().episodes()) {
            interrupted(); var prior = episode.action();
            if (prior.kind() != action.kind() || !Objects.equals(prior.target(), action.target())
                    || !prior.resourceId().equals(action.resourceId()) || prior.count() != action.count() || episode.after() == null) continue;
            f[extra + 13] += episode.result().equals("CANCELLED") ? 1.0 / AgentExperience.MAX_EPISODES : 0;
            f[extra + 14] += episode.result().equals("COMPLETED") ? 1.0 / AgentExperience.MAX_EPISODES : 0;
            double gain = (episode.accepted().needs().hunger() - episode.after().needs().hunger()) / 100;
            f[extra + 15] += (gain > 0 ? gain * view.needs().hunger() / 100 : gain) / AgentExperience.MAX_EPISODES;
        }
        return f;
    }

    private static int group(Intent action) {
        if (action.kind() == Kind.EAT_CARRIED) return 0;
        if (action.kind() == Kind.TILL) return 1;
        if (action.kind() == Kind.PLACE && PLANTS.contains(action.resourceId())) return 2;
        if (action.kind() == Kind.WITHDRAW && AGRI_WITHDRAW.contains(action.resourceId())) return 3;
        return -1;
    }
    private static List<Intent> interleave(List<List<Intent>> families) {
        var result = new LinkedHashSet<Intent>();
        for (int round = 0; round < PER_KIND; round++) for (List<Intent> family : families) {
            interrupted(); if (family.size() > round) result.add(family.get(round));
            if (result.size() == PER_KIND) return List.copyOf(result);
        }
        return List.copyOf(result);
    }
    private static boolean supports(String item, String soil) { return item.equals(SEEDS) ? soil.equals("minecraft:farmland") : PLANT_SOILS.contains(soil); }
    private static boolean air(String id) { return Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air").contains(id); }
    private static SeenBlock offset(Map<Position, SeenBlock> cells, Position pos, int dy) {
        if (pos == null) return null; int y = pos.y() + dy;
        return y < -2048 || y > 2047 ? null : cells.get(new Position(pos.x(), y, pos.z()));
    }
    private static ToolCatalog.Tool hoe(Observation view) {
        if (!view.equipment().known()) return null;
        return view.equipment().remainingUses().keySet().stream().map(ToolCatalog::require)
                .filter(tool -> tool.kind() == ToolCatalog.Kind.HOE).findFirst().orElse(null);
    }
    private static Map<Position, SeenBlock> cells(Observation view) {
        var cells = new HashMap<Position, SeenBlock>();
        for (SeenBlock cell : view.blocks()) { interrupted(); if (cells.putIfAbsent(cell.position(), cell) != null) throw new IllegalArgumentException("Duplicate observed V4 cell"); }
        return cells;
    }
    private static void validate(Observation view) {
        Objects.requireNonNull(view); interrupted();
        AgentSpatialMemory.validate(view.spatialMemory(), view.residentId(), view.tick(), view.nextSequence() - 1);
        if (view.needs().health() <= 0 || view.spatialMemory().dead() || !view.memory().episodes().isEmpty() && view.memory().episodes().getLast().result().equals("DIED"))
            throw new IllegalArgumentException("A dead resident cannot decide");
    }
    private static long total(Map<String, Integer> cargo) { long total = 0; for (int count : cargo.values()) total += count; return total; }
    private static double distance(Position a, Position b) { double x = (double) a.x() - b.x(), y = (double) a.y() - b.y(), z = (double) a.z() - b.z(); return Math.sqrt(x * x + y * y + z * z); }
    private static double unit(double value) { return Math.max(0, Math.min(1, value)); }
    private static List<String> extraNames() {
        var names = new ArrayList<String>(); for (String group : GROUPS) for (String field : BODY) names.add("v4." + group + "." + field);
        names.addAll(EXTRA); if (names.size() != 64) throw new IllegalStateException("V4 extra feature budget changed"); return List.copyOf(names);
    }
    private static List<String> featureNames() { var names = new ArrayList<>(CandidatePolicyV3.FEATURES); names.addAll(EXTRA_FEATURES); if (names.size() != 320) throw new IllegalStateException("V4 feature budget changed"); return List.copyOf(names); }
    private static String catalogDefinition() {
        var text = new StringBuilder("genesis-agent-catalog-v4\nv3=").append(CandidatePolicyV3.CATALOG_SHA256).append('\n')
                .append("carried-food-definition=").append(AgentFood.definition()).append('\n')
                .append("carried-food-version=").append(AgentFood.VERSION).append('\n')
                .append("carried-food-work-ticks=").append(AgentFood.WORK_TICKS).append('\n');
        for (String item : AgentFood.items().stream().sorted().toList()) text.append("food|").append(item).append('|').append(AgentFood.hungerReduction(item)).append('\n');
        text.append("till=").append(String.join(",", TILL_SOILS)).append("\nplant-soils=").append(String.join(",", PLANT_SOILS))
                .append("\nplants=").append(String.join(",", PLANTS)).append("\nwithdraw=").append(String.join(",", AGRI_WITHDRAW)).append('\n');
        return text.toString();
    }
    private static String header() {
        return MAGIC + "\nschema=4\nsemantics=" + SEMANTICS + "\nsensor=" + SENSOR_CONTRACT + "\nbase-features=" + CandidatePolicyV3.SEMANTICS
                + "\ncatalog=" + CATALOG_SHA256 + "\ncandidates=128\nfeatures=" + String.join(",", FEATURES) + "\n";
    }
    private static void interrupted() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("V4 local policy interrupted"); }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
