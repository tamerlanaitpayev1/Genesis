package dev.genesis.ai;

import dev.genesis.core.agent.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Frozen collector/serialization contract only. No learner or world is instantiated here. */
final class P3PreflightSupport {
    static final String RNG_DOMAIN = "genesis-p3-preflight-selection-v1";
    static final String PRIOR_SHA = "60822a46b001bb936efaaa6f9c569c0ad01f7a79cb7d2f4dce2c00170ae9a451";
    static final int HORIZON = 2400, SWITCH_TICK = 600, EPISODES = 27, MAX_DECISIONS = 6480;
    static final List<Long> SEEDS = List.of(7L, 23L, 71L);
    enum Collector { GREEDY_ZERO, UNIFORM, UNIFORM_UNTIL_600_THEN_GREEDY }
    record Episode(long seed, int rotation, Collector collector) {
        Episode { if (!SEEDS.contains(seed) || rotation < 0 || rotation > 2 || collector == null) throw new IllegalArgumentException("Only frozen development episodes"); }
        String id() { return seed + "-r" + rotation + "-" + collector.name().toLowerCase(Locale.ROOT); }
    }
    static List<Episode> plan() {
        var result = new ArrayList<Episode>();
        for (long seed : SEEDS) for (int rotation = 0; rotation < 3; rotation++) for (Collector collector : Collector.values()) result.add(new Episode(seed, rotation, collector));
        return List.copyOf(result);
    }
    static void verifyCompletedPlan(List<Episode> actual) {
        if (!plan().equals(actual) || actual.size() != EPISODES || new HashSet<>(actual).size() != EPISODES)
            throw new IllegalArgumentException("All and only the fixed27 ordered episodes must complete");
    }
    static boolean uniform(Collector collector, long decisionTick) {
        if (collector == null || decisionTick < 0 || decisionTick >= HORIZON) throw new IllegalArgumentException("Invalid decision clock");
        return collector == Collector.UNIFORM || collector == Collector.UNIFORM_UNTIL_600_THEN_GREEDY && decisionTick < SWITCH_TICK;
    }
    static int select(Collector collector, long tick, int count, int greedy, SelectionRng rng) {
        if (count < 1 || count > 128 || greedy < 0 || greedy >= count) throw new IllegalArgumentException("Invalid candidate set");
        return uniform(collector, tick) ? rng.nextIndex(count) : greedy;
    }
    record RngState(long state48, long rawDraws) { }
    static final class SelectionRng {
        private static final long MULT = 0x5deece66dL, MASK = (1L << 48) - 1;
        private long state, draws;
        SelectionRng(long seed, int rotation) { this((selectionSeed(seed, rotation) ^ MULT) & MASK, 0L); }
        private SelectionRng(long state48, long draws) {
            if (state48 < 0 || state48 > MASK || draws < 0 || draws > 100_000) throw new IllegalArgumentException("Invalid bounded RNG checkpoint");
            state = state48; this.draws = draws;
        }
        static SelectionRng restore(RngState value) { return new SelectionRng(value.state48(), value.rawDraws()); }
        RngState snapshot() { return new RngState(state, draws); }
        private int next31() { if (++draws > 100_000) throw new IllegalStateException("Selection RNG draw cap"); state = (state * MULT + 11) & MASK; return (int) (state >>> 17); }
        int nextIndex(int bound) {
            if (bound < 1 || bound > 128) throw new IllegalArgumentException("Selection bound1..128 required");
            int bits = next31(), value;
            if ((bound & -bound) == bound) return (int) ((bound * (long) bits) >> 31);
            while (bits - (value = bits % bound) + (bound - 1) < 0) bits = next31();
            return value;
        }
    }
    static long selectionSeed(long seed, int rotation) {
        if (!SEEDS.contains(seed) || rotation < 0 || rotation > 2) throw new IllegalArgumentException("No fresh seed access");
        return ByteBuffer.wrap(digest((RNG_DOMAIN + "|" + seed + "|" + rotation).getBytes(StandardCharsets.UTF_8))).getLong();
    }
    record Choices(List<Intent> actions, List<double[]> features, List<Double> scores, int greedy, Map<String,Integer> masked) { }
    static Choices choices(Observation view, CandidatePolicyV4 prior) {
        var actions = new ArrayList<Intent>(); var features = new ArrayList<double[]>(); var scores = new ArrayList<Double>();
        var masked = new TreeMap<String,Integer>(); int greedy = 0; double best = Double.NEGATIVE_INFINITY;
        for (Intent action : CandidatePolicyV4.candidates(view)) {
            if (!SyntheticBerryRenewalWorldV1.supportedIntent(action)) { masked.merge(action.kind().name(), 1, Integer::sum); continue; }
            double[] values = CandidatePolicyV4.features(view, action); double score = prior.score(values);
            if (actions.isEmpty() || score > best) { greedy = actions.size(); best = score; }
            actions.add(action); features.add(values); scores.add(score);
        }
        if (actions.isEmpty() || actions.size() > 128) throw new IllegalStateException("Empty/unbounded supported candidate list");
        return new Choices(List.copyOf(actions), List.copyOf(features), List.copyOf(scores), greedy, Map.copyOf(masked));
    }
    static AgentExperience.Action action(Intent intent) { return new AgentExperience.Action(intent.kind(), intent.target(), intent.resourceId(), intent.count()); }
    static double suffixGapBound(double[] plant, double[] best) {
        if (plant.length != 320 || best.length != 320) throw new IllegalArgumentException("Expected320 raw features");
        double max = 0; for (int i = 256; i < 320; i++) max = Math.max(max, Math.abs(plant[i] - best[i]));
        return ElapsedSuffixLearnerV1.MAX_RESIDUAL_L1 * max;
    }
    /** Ordered lists remain ordered; nested object maps and record components have sorted keys. */
    static String json(Object value) { return PhysicalAgentTrainingV3.json(PhysicalAgentSupplyTrainingV4.canonical(value)); }
    static String hash(Object value) { return hex(digest(json(value).getBytes(StandardCharsets.UTF_8))); }
    static String hashBytes(byte[] bytes) { return hex(digest(bytes)); }
    private static String hex(byte[] bytes) { return HexFormat.of().formatHex(bytes); }
    private static byte[] digest(byte[] value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
