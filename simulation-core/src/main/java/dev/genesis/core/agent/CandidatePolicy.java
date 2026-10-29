package dev.genesis.core.agent;

import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.production.Recipe;
import dev.genesis.core.production.SmeltingCatalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/**
 * A small learned scorer of concrete local actions. This class contains affordances and
 * feature extraction, not a need-threshold controller. All preferences come from the
 * supplied weights. It has no world, filesystem, network, random or mutable resident state.
 * Recipe/harvest knowledge is an explicit starting vocabulary, not discovered knowledge.
 */
public final class CandidatePolicy implements AgentPolicy {
    public static final int SCHEMA_VERSION = 1, MAX_CANDIDATES = 128, MAX_MODEL_BYTES = 262_144;
    public static final String MAGIC = "GENESIS_LOCAL_AGENT_V1";
    /** Change this contract when masks, feature meaning, normalization or tie semantics change. */
    public static final String SEMANTICS = "linear-local-v1-ordinary-recipes-roundrobin16x128-first-tie-deficit-memory";
    /** Target runtime sensor, independent of block/resource locations; the runtime records this ID. */
    public static final String SENSOR_CONTRACT = "local-sensor-v1-near27-cardinal36-up1-range6-loaded-los";
    // This model family must not change when the world protocol later gains additional actions.
    private static final List<Kind> KINDS = List.of(Kind.WAIT, Kind.CANCEL, Kind.MOVE, Kind.HARVEST, Kind.DRINK,
            Kind.EAT, Kind.DEPOSIT, Kind.REST, Kind.WITHDRAW, Kind.CRAFT, Kind.PLACE);
    private static final int PER_KIND = 16;
    private static final List<String> BODY = List.of("bias", "hunger", "thirst", "fatigue", "injury",
            "cargo", "food", "wood");
    private static final List<String> EXTRA = List.of("distance", "target.log", "target.food", "target.leaves",
            "target.grass", "target.water", "target.barrel", "target.air", "target.bench",
            "resource.food", "resource.log", "resource.planks", "resource.bench", "resource.other",
            "recipe.input_cost", "recipe.output_count", "memory.exact.attempts", "memory.exact.cancelled",
            "memory.exact.completed", "memory.exact.hunger_gain", "memory.exact.thirst_gain",
            "memory.exact.fatigue_gain", "memory.exact.health_gain", "memory.exact.cargo_gain",
            "memory.kind.cancelled", "memory.kind.need_gain", "memory.move.visited");
    public static final List<String> FEATURES = featureNames();
    private static final List<String> WITHDRAW_ITEMS = List.of("minecraft:sweet_berries", "minecraft:bread",
            "minecraft:oak_log", "minecraft:oak_planks");
    private static final List<String> PLACE_ITEMS = List.of("minecraft:oak_log", "minecraft:oak_planks", "minecraft:crafting_table");
    private static final Comparator<Position> POSITIONS = Comparator.comparingInt(Position::x)
            .thenComparingInt(Position::y).thenComparingInt(Position::z);
    private final double[] weights;
    private final String encoded, hash;

    private CandidatePolicy(double[] values) {
        if (values == null || values.length != FEATURES.size()) throw new IllegalArgumentException("Wrong feature count");
        weights = values.clone();
        for (double value : weights)
            if (!Double.isFinite(value) || Math.abs(value) > 1_000_000) throw new IllegalArgumentException("Invalid model weight");
        StringBuilder out = new StringBuilder(MAGIC).append('\n').append("schema=").append(SCHEMA_VERSION).append('\n')
                .append("semantics=").append(SEMANTICS).append('\n').append("sensor=").append(SENSOR_CONTRACT).append('\n')
                .append("candidates=").append(MAX_CANDIDATES).append('\n').append("features=").append(String.join(",", FEATURES)).append('\n');
        for (int i = 0; i < weights.length; i++) out.append(FEATURES.get(i)).append('=').append(Double.toHexString(weights[i])).append('\n');
        encoded = out.toString();
        hash = digest(encoded);
    }

    public static CandidatePolicy fromWeights(double[] weights) { return new CandidatePolicy(weights); }
    @Override public int version() { return SCHEMA_VERSION; }
    @Override public String semantics() { return SEMANTICS; }
    @Override public String sensorContract() { return SENSOR_CONTRACT; }
    public String encode() { return encoded; }
    public String sha256() { return hash; }
    public double[] weights() { return weights.clone(); }

    /** Strict canonical text; Java serialization and executable model formats are never used. */
    public static CandidatePolicy decode(String input) {
        if (input == null || input.length() > MAX_MODEL_BYTES || input.getBytes(StandardCharsets.UTF_8).length > MAX_MODEL_BYTES)
            throw new IllegalArgumentException("Missing or oversized local model");
        String[] lines = input.split("\n", -1);
        if (lines.length != FEATURES.size() + 7 || !lines[0].equals(MAGIC)
                || !lines[1].equals("schema=" + SCHEMA_VERSION) || !lines[2].equals("semantics=" + SEMANTICS)
                || !lines[3].equals("sensor=" + SENSOR_CONTRACT) || !lines[4].equals("candidates=" + MAX_CANDIDATES)
                || !lines[5].equals("features=" + String.join(",", FEATURES)) || !lines[lines.length - 1].isEmpty())
            throw new IllegalArgumentException("Incompatible local model schema");
        double[] weights = new double[FEATURES.size()];
        for (int i = 0; i < weights.length; i++) {
            checkInterrupted();
            String prefix = FEATURES.get(i) + "=";
            if (!lines[i + 6].startsWith(prefix)) throw new IllegalArgumentException("Wrong local model feature order");
            try { weights[i] = Double.parseDouble(lines[i + 6].substring(prefix.length())); }
            catch (NumberFormatException bad) { throw new IllegalArgumentException("Malformed local model weight", bad); }
        }
        CandidatePolicy model = fromWeights(weights);
        if (!model.encode().equals(input)) throw new IllegalArgumentException("Noncanonical local model encoding");
        return model;
    }

    public record Decision(Intent intent, double score, int candidateCount, String modelHash) { }

    /** Strict first-on-tie order; WAIT with zero weights is a learned-score tie, not a fallback. */
    public Decision decide(Observation view) { return decide(view, null); }

    public Decision decide(Observation view, SelectionDiagnostic.Capture capture) {
        checkInterrupted();
        List<Intent> choices = candidates(view);
        Intent best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Intent choice : choices) {
            checkInterrupted();
            double score = score(features(view, choice));
            if (capture != null) capture.candidate(choice, score, 0, score);
            if (best == null || score > bestScore) { best = choice; bestScore = score; }
        }
        var decision = new Decision(best, bestScore, choices.size(), hash);
        if (capture != null) capture.selected(decision, null);
        return decision;
    }

    public double score(double[] features) {
        if (features == null || features.length != weights.length) throw new IllegalArgumentException("Wrong feature count");
        double score = 0;
        for (int i = 0; i < weights.length; i++) {
            if ((i & 31) == 0) checkInterrupted();
            if (!Double.isFinite(features[i]) || Math.abs(features[i]) > 1) throw new IllegalArgumentException("Invalid bounded feature");
            score += weights[i] * features[i];
        }
        return score;
    }

    /**
     * Masks encode known physical affordances only. Container ownership/stock, a complete
     * path and structural support are NOT promised by a candidate; the executor checks them.
     * The current vocabulary is oak, berries, wheat/grass/leaves, water, ordinary recipes and
     * three placeable blocks. It is deliberately not a claim of access to every world mechanism.
     */
    public static List<Intent> candidates(Observation view) {
        Objects.requireNonNull(view, "observation"); checkInterrupted();
        if (view.needs().health() <= 0 || !view.memory().episodes().isEmpty()
                && view.memory().episodes().getLast().result().equals("DIED"))
            throw new IllegalArgumentException("A dead resident cannot decide");
        var buckets = new EnumMap<Kind, List<Intent>>(Kind.class);
        for (Kind kind : KINDS) buckets.put(kind, new ArrayList<>());
        add(buckets, view, Kind.WAIT, null, "", 0);
        add(buckets, view, Kind.REST, null, "", 0);
        if (!view.activeTask().isEmpty() && !view.activeTask().equals("IDLE")) add(buckets, view, Kind.CANCEL, null, "", 0);
        var cells = new HashMap<Position, SeenBlock>();
        for (SeenBlock cell : view.blocks()) {
            checkInterrupted();
            if (cells.putIfAbsent(cell.position(), cell) != null) throw new IllegalArgumentException("Duplicate observed cell");
        }
        List<SeenBlock> blocks = cells.values().stream().sorted(Comparator.comparing(SeenBlock::position, POSITIONS)).toList();
        long total = cargoTotal(view.cargo());
        for (SeenBlock block : blocks) {
            checkInterrupted();
            Position p = block.position();
            String id = block.blockId();
            if (harvestable(block) && total < 64) add(buckets, view, Kind.HARVEST, p, "", 0);
            if (id.equals("minecraft:water")) add(buckets, view, Kind.DRINK, p, "", 0);
            if (id.equals("minecraft:barrel")) {
                add(buckets, view, Kind.EAT, p, "", 0);
                if (total > 0) add(buckets, view, Kind.DEPOSIT, p, "", 0);
                if (total < 64) for (String item : WITHDRAW_ITEMS) add(buckets, view, Kind.WITHDRAW, p, item, 1);
            }
            if (air(id) && !p.equals(view.position())) {
                SeenBlock floor = offset(cells, p, -1), head = offset(cells, p, 1);
                if (floor != null && solid(floor.blockId()) && head != null && air(head.blockId()))
                    add(buckets, view, Kind.MOVE, p, "", 0);
                if (floor != null && solid(floor.blockId())) for (String item : PLACE_ITEMS)
                    if (view.cargo().getOrDefault(item, 0) > 0) add(buckets, view, Kind.PLACE, p, item, 1);
            }
        }
        // Catalog order is sorted explicitly, so map implementation changes do not change ties.
        for (Recipe recipe : ProductionCatalog.recipes().values().stream().sorted(Comparator.comparing(Recipe::id)).toList()) {
            checkInterrupted();
            // The physical AGENT executor has no powered-sawmill/furnace command yet.
            // Inventory feasibility alone does not grant those machine affordances.
            if (ProductionCatalog.SAWN_PLANKS.equals(recipe.id()) || SmeltingCatalog.find(recipe.id()).isPresent()) continue;
            if (!recipe.canCraft(view.cargo(), true)) continue;
            long after = total - cargoTotal(recipe.inputs()) + cargoTotal(recipe.outputs());
            if (after > 64) continue;
            if (!recipe.requiresWorkbench()) add(buckets, view, Kind.CRAFT, null, recipe.id(), 1);
            else for (SeenBlock block : blocks) if (block.blockId().equals("minecraft:crafting_table"))
                add(buckets, view, Kind.CRAFT, block.position(), recipe.id(), 1);
        }
        var result = new ArrayList<Intent>();
        for (int round = 0; round < PER_KIND; round++) for (Kind kind : KINDS) {
            checkInterrupted();
            List<Intent> bucket = buckets.get(kind);
            if (bucket.size() > round) result.add(bucket.get(round));
            if (result.size() == MAX_CANDIDATES) return List.copyOf(result);
        }
        return List.copyOf(result);
    }

    public static double[] features(Observation view, Intent action) {
        Objects.requireNonNull(view, "observation"); Objects.requireNonNull(action, "intent"); checkInterrupted();
        if (!view.token().equals(action.token()) || view.nextSequence() != action.sequence())
            throw new IllegalArgumentException("Candidate belongs to another observation");
        SeenBlock target = null;
        for (SeenBlock block : view.blocks()) if (block.position().equals(action.target())) { target = block; break; }
        if (action.target() != null && target == null) throw new IllegalArgumentException("Unobserved candidate target");
        double[] f = new double[FEATURES.size()];
        int kindIndex = KINDS.indexOf(action.kind());
        if (kindIndex < 0) throw new IllegalArgumentException("Action is outside the v1 model vocabulary");
        int base = kindIndex * BODY.size();
        f[base] = 1; f[base + 1] = view.needs().hunger() / 100; f[base + 2] = view.needs().thirst() / 100;
        f[base + 3] = view.needs().fatigue() / 100; f[base + 4] = 1 - view.needs().health() / 100;
        f[base + 5] = unit(cargoTotal(view.cargo()) / 64.0);
        f[base + 6] = unit(foodCount(view.cargo()) / 16.0);
        f[base + 7] = unit((count(view.cargo(), "minecraft:oak_log") + count(view.cargo(), "minecraft:oak_planks")) / 16.0);
        int at = KINDS.size() * BODY.size();
        if (action.target() != null) f[at] = unit(distance(view.position(), action.target()) / 6);
        String block = target == null ? "" : target.blockId();
        f[at + 1] = flag(block.equals("minecraft:oak_log"));
        f[at + 2] = flag(block.equals("minecraft:sweet_berry_bush") || block.equals("minecraft:wheat"));
        f[at + 3] = flag(block.equals("minecraft:oak_leaves"));
        f[at + 4] = flag(block.equals("minecraft:short_grass") || block.equals("minecraft:tall_grass"));
        f[at + 5] = flag(block.equals("minecraft:water")); f[at + 6] = flag(block.equals("minecraft:barrel"));
        f[at + 7] = flag(air(block)); f[at + 8] = flag(block.equals("minecraft:crafting_table"));
        String item = action.resourceId();
        f[at + 9] = flag(food(item)); f[at + 10] = flag(item.equals("minecraft:oak_log"));
        f[at + 11] = flag(item.equals("minecraft:oak_planks")); f[at + 12] = flag(item.equals("minecraft:crafting_table"));
        f[at + 13] = flag(!item.isEmpty() && !food(item) && f[at + 10] + f[at + 11] + f[at + 12] == 0);
        if (action.kind() == Kind.CRAFT) ProductionCatalog.find(item).ifPresent(recipe -> {
            f[at + 14] = unit(cargoTotal(recipe.inputs()) / 16.0);
            f[at + 15] = unit(cargoTotal(recipe.outputs()) / 16.0);
        });
        for (AgentExperience.Episode episode : view.memory().episodes()) {
            checkInterrupted();
            boolean sameKind = episode.action().kind() == action.kind();
            boolean same = sameKind && Objects.equals(episode.action().target(), action.target())
                    && episode.action().resourceId().equals(action.resourceId()) && episode.action().count() == action.count();
            if (same) f[at + 16] += 1.0 / AgentExperience.MAX_EPISODES;
            if (episode.after() == null) continue;
            Needs before = episode.accepted().needs(), after = episode.after().needs();
            double h = (before.hunger() - after.hunger()) / 100, t = (before.thirst() - after.thirst()) / 100;
            double fatigue = (before.fatigue() - after.fatigue()) / 100, health = (after.health() - before.health()) / 100;
            // Remembered relief is evidence about a means, not a standing reward for repeating it.
            // Only its beneficial part is gated: remembered damage/worsening remains observable
            // even when currently satiated or healthy. This is continuous feature extraction,
            // never a threshold that forces or suppresses a candidate.
            h = currentDeficitGain(h, view.needs().hunger() / 100);
            t = currentDeficitGain(t, view.needs().thirst() / 100);
            fatigue = currentDeficitGain(fatigue, view.needs().fatigue() / 100);
            health = currentDeficitGain(health, 1 - view.needs().health() / 100);
            if (same) {
                f[at + 17] += flag(episode.result().equals("CANCELLED")) / AgentExperience.MAX_EPISODES;
                f[at + 18] += flag(episode.result().equals("COMPLETED")) / AgentExperience.MAX_EPISODES;
                f[at + 19] += h / AgentExperience.MAX_EPISODES; f[at + 20] += t / AgentExperience.MAX_EPISODES;
                f[at + 21] += fatigue / AgentExperience.MAX_EPISODES; f[at + 22] += health / AgentExperience.MAX_EPISODES;
                f[at + 23] += signed((cargoTotal(episode.after().cargo()) - cargoTotal(episode.accepted().cargo())) / 64.0)
                        / AgentExperience.MAX_EPISODES;
            }
            if (sameKind) {
                f[at + 24] += flag(episode.result().equals("CANCELLED")) / AgentExperience.MAX_EPISODES;
                f[at + 25] += signed((h + t + fatigue + health) / 4) / AgentExperience.MAX_EPISODES;
            }
            if (action.kind() == Kind.MOVE && action.target() != null && episode.result().equals("COMPLETED")
                    && episode.after().position().equals(action.target())) f[at + 26] += 1.0 / AgentExperience.MAX_EPISODES;
        }
        return f;
    }

    private static List<String> featureNames() {
        var names = new ArrayList<String>();
        for (Kind kind : KINDS) for (String value : BODY) names.add(kind.name().toLowerCase(Locale.ROOT) + "." + value);
        names.addAll(EXTRA);
        return List.copyOf(names);
    }

    private static void add(Map<Kind, List<Intent>> buckets, Observation view, Kind kind, Position pos, String item, int count) {
        List<Intent> bucket = buckets.get(kind);
        if (bucket.size() < PER_KIND) bucket.add(new Intent(view.token(), view.nextSequence(), kind, pos, item, count));
    }

    private static SeenBlock offset(Map<Position, SeenBlock> cells, Position p, int dy) {
        int y = p.y() + dy;
        return y < -2048 || y > 2047 ? null : cells.get(new Position(p.x(), y, p.z()));
    }

    private static boolean harvestable(SeenBlock block) {
        return switch (block.blockId()) {
            case "minecraft:oak_log", "minecraft:oak_leaves", "minecraft:short_grass", "minecraft:tall_grass" -> true;
            case "minecraft:sweet_berry_bush" -> block.properties().getOrDefault("age", "0").matches("[23]");
            case "minecraft:wheat" -> block.properties().getOrDefault("age", "0").equals("7");
            default -> false;
        };
    }

    private static boolean air(String id) { return id.equals("minecraft:air") || id.equals("minecraft:cave_air") || id.equals("minecraft:void_air"); }
    private static boolean solid(String id) {
        // Conservative known support vocabulary; unknown mod blocks require a later observed collision affordance.
        return List.of("minecraft:grass_block", "minecraft:dirt", "minecraft:stone", "minecraft:cobblestone",
                "minecraft:oak_log", "minecraft:oak_planks", "minecraft:barrel", "minecraft:crafting_table").contains(id);
    }
    private static double distance(Position a, Position b) {
        double dx = (double) a.x() - b.x(), dy = (double) a.y() - b.y(), dz = (double) a.z() - b.z();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
    private static long count(Map<String, Integer> cargo, String id) { return cargo.getOrDefault(id, 0); }
    private static long cargoTotal(Map<String, Integer> cargo) { long total = 0; for (int count : cargo.values()) total += count; return total; }
    private static long foodCount(Map<String, Integer> cargo) { long total = 0; for (var entry : cargo.entrySet()) if (food(entry.getKey())) total += entry.getValue(); return total; }
    private static boolean food(String id) { return id.equals("minecraft:sweet_berries") || id.equals("minecraft:bread") || id.equals("minecraft:wheat"); }
    private static double flag(boolean value) { return value ? 1 : 0; }
    private static double unit(double value) { return Math.max(0, Math.min(1, value)); }
    private static double signed(double value) { return Math.max(-1, Math.min(1, value)); }
    private static double currentDeficitGain(double change, double deficit) { return change > 0 ? change * deficit : change; }
    private static void checkInterrupted() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("Local agent inference interrupted"); }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
