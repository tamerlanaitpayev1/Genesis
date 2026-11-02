package dev.genesis.core.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Experimental native capability adapter, not a trained policy or a new reward/feature family. */
public final class CandidatePolicyV5 implements AgentPolicy {
    public static final String MAGIC = "GENESIS_LOCAL_AGENT_V5";
    public static final int SCHEMA_VERSION = 5, MAX_CANDIDATES = CandidatePolicyV4.MAX_CANDIDATES;
    public static final List<String> FEATURES = CandidatePolicyV4.FEATURES;
    public static final String SEMANTICS = "linear-local-v5-exact-v4-features320-filter-explicit-unavailable-mining-retain-order-no-refill-first-tie";
    public static final String SENSOR_CONTRACT = CandidatePolicyV4.SENSOR_CONTRACT
            + "-v5-observed-minerals-nearest8-native-guard-sawmill-unknown-no-map-or-loot";
    public static final String CATALOG_SHA256 = digest("genesis-agent-catalog-v5\nv4=" + CandidatePolicyV4.CATALOG_SHA256
            + "\nmining=" + AgentMiningAvailability.DEFINITION + "\nproperty=" + AgentMiningAvailability.PROPERTY + "\n");
    private final CandidatePolicyV4 delegate;
    private final String encoded, hash;

    private CandidatePolicyV5(double[] values) {
        delegate = CandidatePolicyV4.fromWeights(values);
        var text = new StringBuilder(header()); var weights = delegate.weights();
        for (int i = 0; i < weights.length; i++) text.append(FEATURES.get(i)).append('=').append(Double.toHexString(weights[i])).append('\n');
        encoded = text.toString(); hash = digest(encoded);
    }
    public static CandidatePolicyV5 fromWeights(double[] values) { return new CandidatePolicyV5(values); }
    public static CandidatePolicyV5 decode(String text) {
        if (text == null || text.length() > AgentPolicy.MAX_MODEL_BYTES || text.getBytes(StandardCharsets.UTF_8).length > AgentPolicy.MAX_MODEL_BYTES)
            throw new IllegalArgumentException("Missing or oversized V5 model");
        if (!text.startsWith(header())) throw new IllegalArgumentException("Incompatible V5 feature/sensor/catalog semantics");
        var rows = text.substring(header().length()).split("\n", -1);
        if (rows.length != FEATURES.size() + 1 || !rows[rows.length - 1].isEmpty()) throw new IllegalArgumentException("Wrong V5 row count");
        var values = new double[FEATURES.size()];
        for (int i = 0; i < values.length; i++) {
            interrupted(); String prefix = FEATURES.get(i) + "=";
            if (!rows[i].startsWith(prefix)) throw new IllegalArgumentException("Wrong V5 feature order");
            try { values[i] = Double.parseDouble(rows[i].substring(prefix.length())); }
            catch (NumberFormatException bad) { throw new IllegalArgumentException("Malformed V5 weight", bad); }
        }
        var model = fromWeights(values);
        if (!model.encode().equals(text)) throw new IllegalArgumentException("Noncanonical V5 encoding");
        return model;
    }
    @Override public int version() { return SCHEMA_VERSION; }
    @Override public String encode() { return encoded; }
    @Override public String sha256() { return hash; }
    @Override public String semantics() { return SEMANTICS; }
    @Override public String sensorContract() { return SENSOR_CONTRACT; }
    public double[] weights() { return delegate.weights(); }
    public double score(double[] features) { return delegate.score(features); }
    public static double[] features(Observation view, Intent action) { return CandidatePolicyV4.features(view, action); }

    /** Filtering occurs after frozen V4 quotas. Removed choices are not refilled or replaced with goals. */
    public static List<Intent> candidates(Observation view) {
        var choices = CandidatePolicyV4.candidates(view); var cells = new HashMap<Position, SeenBlock>();
        for (SeenBlock block : view.blocks()) cells.put(block.position(), block);
        return choices.stream().filter(action -> {
            interrupted();
            return action.kind() != Kind.HARVEST
                    || AgentMiningAvailability.status(cells.get(action.target())) != AgentMiningAvailability.Status.UNAVAILABLE;
        }).toList();
    }
    @Override public CandidatePolicy.Decision decide(Observation view) { return decide(view, null); }
    public CandidatePolicy.Decision decide(Observation view, SelectionDiagnostic.Capture capture) {
        var choices = candidates(view); Intent best = null; double bestScore = Double.NEGATIVE_INFINITY;
        for (Intent choice : choices) {
            interrupted(); double value = score(features(view, choice));
            if (capture != null) capture.candidate(choice, value, 0, value);
            if (best == null || value > bestScore) { best = choice; bestScore = value; }
        }
        var result = new CandidatePolicy.Decision(best, bestScore, choices.size(), hash);
        if (capture != null) capture.selected(result, null);
        return result;
    }
    private static String header() {
        return MAGIC + "\nschema=5\nsemantics=" + SEMANTICS + "\nsensor=" + SENSOR_CONTRACT
                + "\nbase-features=" + CandidatePolicyV4.SEMANTICS + "\ncatalog=" + CATALOG_SHA256
                + "\ncandidates=128\nfeatures=" + String.join(",", FEATURES) + "\n";
    }
    private static void interrupted() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("V5 policy interrupted"); }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
