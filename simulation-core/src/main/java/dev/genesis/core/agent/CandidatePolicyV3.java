package dev.genesis.core.agent;

import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.core.production.ToolCatalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Separately fitted V3 weights. V1/V2 artifacts, extraction and candidate sets remain unchanged. */
public final class CandidatePolicyV3 implements AgentPolicy {
    public static final String MAGIC = "GENESIS_LOCAL_AGENT_V3";
    public static final int SCHEMA_VERSION = 3, MAX_CANDIDATES = 128, MAX_MODEL_BYTES = AgentPolicy.MAX_MODEL_BYTES;
    public static final String SEMANTICS = "linear-local-v3-own-spatial64-terminal-after-sat255-oldest-xyz-recent2000-density5x5-progress6-availability20-return-cargo13-fair24x128-berries-age3-before-cap-first-tie";
    public static final String SENSOR_CONTRACT = AgentSensorV3.CONTRACT + "-barrel-access-v1-" + AgentMovementV3.SEMANTICS;
    public static final List<String> EXPLORATION_FEATURES = List.of("v3.move.visited", "v3.move.visit_count", "v3.move.recency",
            "v3.move.destination_density", "v3.move.source_density", "v3.move.food_progress", "v3.move.water_progress",
            "v3.move.material_progress", "v3.move.delivery_progress", "v3.move.food_return_progress",
            "v3.wait.unvisited_moves", "v3.rest.unvisited_moves", "v3.move.safe_vegetation");
    public static final List<String> FEATURES = featureNames();
    public static final String CATALOG_SHA256 = digest(CandidatePolicyV2.catalogDefinition() + AgentMovementV3.definition());
    private static final List<Kind> KINDS = List.of(Kind.WAIT, Kind.CANCEL, Kind.MOVE, Kind.HARVEST, Kind.DRINK,
            Kind.EAT, Kind.DEPOSIT, Kind.REST, Kind.WITHDRAW, Kind.CRAFT, Kind.PLACE, Kind.EQUIP);
    private final double[] weights;
    private final String encoded, hash;

    private CandidatePolicyV3(double[] values) {
        if (values == null || values.length != FEATURES.size()) throw new IllegalArgumentException("Wrong V3 feature count");
        weights = values.clone();
        var text = new StringBuilder(header());
        for (int i = 0; i < weights.length; i++) {
            if (!Double.isFinite(weights[i]) || Math.abs(weights[i]) > 1_000_000) throw new IllegalArgumentException("Invalid V3 model weight");
            text.append(FEATURES.get(i)).append('=').append(Double.toHexString(weights[i])).append('\n');
        }
        encoded = text.toString(); hash = digest(encoded);
    }
    public static CandidatePolicyV3 fromWeights(double[] weights) { return new CandidatePolicyV3(weights); }
    @Override public int version() { return SCHEMA_VERSION; }
    @Override public String semantics() { return SEMANTICS; }
    @Override public String sensorContract() { return SENSOR_CONTRACT; }
    @Override public String encode() { return encoded; }
    @Override public String sha256() { return hash; }
    public double[] weights() { return weights.clone(); }

    public static CandidatePolicyV3 decode(String text) {
        if (text == null || text.length() > MAX_MODEL_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_MODEL_BYTES)
            throw new IllegalArgumentException("Missing or oversized V3 model");
        String prefix = header();
        if (!text.startsWith(prefix)) throw new IllegalArgumentException("Incompatible V3 feature/sensor/catalog semantics");
        String[] rows = text.substring(prefix.length()).split("\n", -1);
        if (rows.length != FEATURES.size() + 1 || !rows[rows.length - 1].isEmpty()) throw new IllegalArgumentException("Wrong V3 model row count");
        var values = new double[FEATURES.size()];
        for (int i = 0; i < values.length; i++) {
            interrupted(); String key = FEATURES.get(i) + "=";
            if (!rows[i].startsWith(key)) throw new IllegalArgumentException("Wrong V3 feature order");
            try { values[i] = Double.parseDouble(rows[i].substring(key.length())); }
            catch (NumberFormatException bad) { throw new IllegalArgumentException("Malformed V3 weight", bad); }
        }
        var result = fromWeights(values);
        if (!result.encode().equals(text)) throw new IllegalArgumentException("Noncanonical V3 encoding");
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
        if (values == null || values.length != weights.length) throw new IllegalArgumentException("Wrong V3 feature count");
        double score = 0;
        for (int i = 0; i < weights.length; i++) {
            if ((i & 31) == 0) interrupted();
            if (!Double.isFinite(values[i]) || Math.abs(values[i]) > 1) throw new IllegalArgumentException("Invalid bounded V3 feature");
            score += weights[i] * values[i];
        }
        return score;
    }

    public static List<Intent> candidates(Observation view) {
        validate(view);
        var buckets = new EnumMap<Kind, List<Intent>>(Kind.class);
        for (Kind kind : KINDS) buckets.put(kind, new ArrayList<>());
        var inherited = CandidatePolicyV2.candidates(view);
        for (Intent choice : inherited)
            if (choice.kind() != Kind.MOVE && choice.kind() != Kind.HARVEST) buckets.get(choice.kind()).add(choice);
        // Filter before the inherited per-kind cap: dense unripe bushes must not crowd out a ripe target.
        // Only HARVEST enumeration uses this copy; features, diagnostics and other actions retain the full view.
        var harvestCells = view.blocks().stream().filter(block -> !block.blockId().equals("minecraft:sweet_berry_bush")
                || "3".equals(block.properties().get("age"))).toList();
        var harvestView = harvestCells.size() == view.blocks().size() ? view
                : new Observation(view.token(), view.residentId(), view.tick(), view.nextSequence(), view.position(),
                view.needs(), view.cargo(), harvestCells, view.activeTask(), view.feedback(), view.memory(),
                view.equipment(), view.localPeople(), view.localEvents(), view.spatialMemory());
        for (Intent choice : harvestView == view ? inherited : CandidatePolicyV2.candidates(harvestView))
            if (choice.kind() == Kind.HARVEST) buckets.get(Kind.HARVEST).add(choice);
        for (Position position : AgentMovementV3.destinations(view))
            buckets.get(Kind.MOVE).add(new Intent(view.token(), view.nextSequence(), Kind.MOVE, position));
        var result = new ArrayList<Intent>();
        for (int round = 0; round < 24; round++) for (Kind kind : KINDS) {
            interrupted(); if (buckets.get(kind).size() > round) result.add(buckets.get(kind).get(round));
            if (result.size() == MAX_CANDIDATES) return List.copyOf(result);
        }
        return List.copyOf(result);
    }

    public static double[] features(Observation view, Intent action) {
        validate(view); Objects.requireNonNull(action);
        // The first243 retain exactly V2's feature meanings even for newly admissible grass MOVE.
        double[] result = Arrays.copyOf(CandidatePolicyV2.features(view, action), FEATURES.size());
        int offset = CandidatePolicyV2.FEATURES.size();
        if (action.kind() == Kind.WAIT || action.kind() == Kind.REST) {
            long unvisited = AgentMovementV3.destinations(view).stream().filter(p -> visited(view, p) == null).count();
            result[offset + (action.kind() == Kind.WAIT ? 10 : 11)] = unit(unvisited / 20.0);
        }
        if (action.kind() != Kind.MOVE) return result;
        AgentSpatialMemory.Cell previous = visited(view, action.target());
        result[offset] = previous == null ? 0 : 1;
        result[offset + 1] = previous == null ? 0 : unit(previous.visitCount() / 8.0);
        result[offset + 2] = previous == null ? 0 : 1 / (1 + (view.tick() - previous.lastSeenTick()) / 2000.0);
        result[offset + 3] = density(view, action.target()); result[offset + 4] = density(view, view.position());
        List<Position> food = new ArrayList<>(), water = new ArrayList<>(), material = new ArrayList<>(), barrels = new ArrayList<>();
        String pick = view.equipment().remainingUses().keySet().stream().filter(id -> ToolCatalog.require(id).kind() == ToolCatalog.Kind.PICKAXE).findFirst().orElse("");
        for (SeenBlock block : view.blocks()) {
            interrupted(); String id = block.blockId();
            if (id.equals("minecraft:sweet_berry_bush") && "3".equals(block.properties().get("age"))
                    || id.equals("minecraft:wheat") && "7".equals(block.properties().get("age"))) food.add(block.position());
            if (id.equals("minecraft:water")) water.add(block.position());
            if (id.equals("minecraft:oak_log") || !pick.isEmpty() && MineralCatalog.findByBlock(id).map(m -> m.canMineWith(pick)).orElse(false)) material.add(block.position());
            if (id.equals("minecraft:barrel") && !AgentContainerAccess.unavailable(block)) barrels.add(block.position());
            if (block.position().equals(action.target())) result[offset + 12] = AgentMovementV3.SAFE_VEGETATION.contains(id) ? 1 : 0;
        }
        result[offset + 5] = progress(view.position(), action.target(), food);
        result[offset + 6] = progress(view.position(), action.target(), water);
        result[offset + 7] = progress(view.position(), action.target(), material);
        double toBarrel = progress(view.position(), action.target(), barrels);
        result[offset + 8] = view.cargo().isEmpty() ? 0 : toBarrel;
        result[offset + 9] = toBarrel * view.needs().hunger() / 100;
        return result;
    }

    private static void validate(Observation view) {
        Objects.requireNonNull(view); interrupted();
        AgentSpatialMemory.validate(view.spatialMemory(), view.residentId(), view.tick(), view.nextSequence() - 1);
        if (view.spatialMemory().dead()) throw new IllegalArgumentException("A terminated spatial memory cannot decide");
    }
    private static AgentSpatialMemory.Cell visited(Observation view, Position target) {
        for (var cell : view.spatialMemory().cells()) if (cell.position().equals(target)) return cell; return null;
    }
    private static double density(Observation view, Position centre) {
        int count = 0;
        for (var cell : view.spatialMemory().cells()) if (cell.position().y() == centre.y()
                && Math.abs((long) cell.position().x() - centre.x()) <= 2 && Math.abs((long) cell.position().z() - centre.z()) <= 2) count++;
        return unit(count / 25.0);
    }
    private static double progress(Position from, Position to, List<Position> goals) {
        if (goals.isEmpty()) return 0;
        double a = Double.POSITIVE_INFINITY, b = Double.POSITIVE_INFINITY;
        for (Position goal : goals) { a = Math.min(a, distance(from, goal)); b = Math.min(b, distance(to, goal)); }
        return Math.max(-1, Math.min(1, (a - b) / 6));
    }
    private static double distance(Position a, Position b) {
        double x = (double) a.x() - b.x(), y = (double) a.y() - b.y(), z = (double) a.z() - b.z(); return Math.sqrt(x * x + y * y + z * z);
    }
    private static double unit(double value) { return Math.max(0, Math.min(1, value)); }
    private static List<String> featureNames() {
        var result = new ArrayList<>(CandidatePolicyV2.FEATURES); result.addAll(EXPLORATION_FEATURES);
        if (result.size() != 256) throw new IllegalStateException("V3 feature budget changed"); return List.copyOf(result);
    }
    private static String header() {
        return MAGIC + "\nschema=3\nsemantics=" + SEMANTICS + "\nsensor=" + SENSOR_CONTRACT + "\nbase-features=" + CandidatePolicyV2.SEMANTICS
                + "\ncatalog=" + CATALOG_SHA256 + "\ncandidates=128\nfeatures=" + String.join(",", FEATURES) + "\n";
    }
    private static void interrupted() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("V3 local policy interrupted"); }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
