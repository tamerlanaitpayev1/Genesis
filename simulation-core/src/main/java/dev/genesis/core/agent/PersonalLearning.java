package dev.genesis.core.agent;

import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.core.production.ToolCatalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/**
 * Bounded private outcome calibration. These are declared designer priors, not human
 * intelligence or open-ended learning. No worlds, background threads or other minds.
 * The caller must journal accept/apply atomically and call terminate on native death.
 */
public final class PersonalLearning {
    public static final int VERSION = 1, MAX_FEATURES = 320, MAX_UPDATES = 10_000;
    public static final double LEARNING_RATE = .02, ERROR_CLIP = 1, MAX_L1 = .15, MAX_SCORE_ADJUSTMENT = .15;
    private static final List<String> MINERALS = MineralCatalog.minerals().stream().map(MineralCatalog.Mineral::dropItem).distinct().sorted().toList();
    public static final String RULE_DEFINITION = rules();
    public static final String RULE_HASH = hash(RULE_DEFINITION);
    private static final String V1_FEATURE_HASH = featureHash(1, CandidatePolicy.SEMANTICS, CandidatePolicy.SENSOR_CONTRACT, CandidatePolicy.FEATURES);
    private static final String V2_FEATURE_HASH = featureHash(2, CandidatePolicyV2.SEMANTICS, CandidatePolicyV2.SENSOR_CONTRACT, CandidatePolicyV2.FEATURES);
    private static final String V3_FEATURE_HASH = featureHash(3, CandidatePolicyV3.SEMANTICS, CandidatePolicyV3.SENSOR_CONTRACT, CandidatePolicyV3.FEATURES);
    private static final String V4_FEATURE_HASH = featureHash(4, CandidatePolicyV4.SEMANTICS, CandidatePolicyV4.SENSOR_CONTRACT, CandidatePolicyV4.FEATURES);
    public enum Status { ACTIVE, CAPPED, DEAD }
    public enum Disposition { LEARNED, SKIPPED_CANCELLED, SKIPPED_CAP, SKIPPED_INTERVENTION }
    public enum Intervention { NONE, OPERATOR_COMMAND, LEARNING_DISABLED, CONTROLLER_CHANGE, PROFILE_CHANGE }
    public enum ApplyStatus { APPLIED, ALREADY_APPLIED, STALE, DEAD }
    private PersonalLearning() { }

    public record Contract(int modelVersion, String baseHash, String featureHash, int featureCount, String ruleHash) {
        public Contract {
            require(modelVersion >= 1 && modelVersion <= 16, "Unbounded personal base family");
            digest(baseHash); digest(featureHash); digest(ruleHash);
            require(featureCount > 0 && featureCount <= MAX_FEATURES, "Unbounded feature count");
        }
        public String controllerId() { return "local-v" + modelVersion + ":" + baseHash; }
    }

    /** No token is retained. Features are copied before the original observation is compressed. */
    public record Receipt(String ownerId, Contract contract, long expectedRevision, long sequence,
                          AgentExperience.Body observedBody, AgentExperience.Action action,
                          List<Double> features, double baseScore) {
        public Receipt {
            owner(ownerId); Objects.requireNonNull(contract); Objects.requireNonNull(observedBody); Objects.requireNonNull(action);
            require(action.resourceId() != null, "Receipt action requires canonical resource text");
            require(expectedRevision >= 0 && expectedRevision < Long.MAX_VALUE, "Invalid receipt revision");
            require(sequence > 0 && sequence < Long.MAX_VALUE, "Invalid receipt sequence");
            require(observedBody.needs().health() > 0, "Cannot select for a dead body");
            features = vector(features, contract.featureCount(), 1, false);
            require(Double.isFinite(baseScore) && Math.abs(baseScore) <= 1_000_000_000, "Invalid base prediction");
        }
        public String sha256() {
            var out = new StringBuilder("personal-receipt-v1\n").append(ownerId).append('\n');
            PersonalLearning.contract(out, contract); out.append(expectedRevision).append('|').append(sequence).append('\n');
            body(out, observedBody); PersonalLearning.action(out, action); values(out, features); out.append(Double.toHexString(baseScore));
            return hash(out.toString());
        }
    }

    public record Pending(Receipt receipt, AgentExperience.Body acceptedBody) {
        public Pending {
            Objects.requireNonNull(receipt); Objects.requireNonNull(acceptedBody);
            require(acceptedBody.tick() >= receipt.observedBody().tick() && acceptedBody.needs().health() > 0, "Invalid accepted body");
        }
    }

    /** Persist this immutable value inside its owner, never as an unowned global model. */
    public record State(String ownerId, Contract contract, long revision, long lastResolvedSequence,
                        int updates, Status status, List<Double> residual, Pending pending, String lastUpdateHash) {
        public State {
            owner(ownerId); Objects.requireNonNull(contract); Objects.requireNonNull(status);
            require(revision >= 0 && lastResolvedSequence >= 0 && lastResolvedSequence < Long.MAX_VALUE, "Invalid personal sequence/revision");
            require(updates >= 0 && updates <= MAX_UPDATES && updates <= revision && updates <= lastResolvedSequence, "Invalid update count");
            require(status == Status.DEAD || (status == Status.CAPPED) == (updates == MAX_UPDATES), "Cap status disagrees with count");
            residual = vector(residual, contract.featureCount(), MAX_L1, true);
            require(lastUpdateHash != null && (lastUpdateHash.isEmpty() || lastUpdateHash.matches("[0-9a-f]{64}")), "Invalid resolution hash");
            if (pending != null) {
                var receipt = pending.receipt();
                require(ownerId.equals(receipt.ownerId()) && contract.equals(receipt.contract()), "Pending sample belongs to another owner/base");
                require(receipt.sequence() > lastResolvedSequence && receipt.expectedRevision() < revision, "Pending receipt was already resolved or is from the future");
                if (status != Status.DEAD) require(receipt.expectedRevision() == revision - 1, "Pending receipt revision differs");
            }
        }
        public String sha256() {
            var out = new StringBuilder("personal-state-v1\n").append(ownerId).append('\n'); PersonalLearning.contract(out, contract);
            out.append(revision).append('|').append(lastResolvedSequence).append('|').append(updates).append('|').append(status).append('\n');
            values(out, residual); out.append(lastUpdateHash).append('\n');
            if (pending != null) { out.append(pending.receipt().sha256()).append('\n'); body(out, pending.acceptedBody()); }
            return hash(out.toString());
        }
    }

    /** Constructed only by outcome/intervention proposal methods; never a mutation. */
    public static final class Update {
        private final String ownerId, expectedStateHash, receiptHash, sha256;
        private final Contract contract;
        private final long expectedRevision, sequence;
        private final int updates;
        private final Disposition disposition;
        private final Intervention intervention;
        private final double reward;
        private final List<Double> residual;
        private Update(State state, Disposition disposition, Intervention intervention, double reward, List<Double> residual, int updates) {
            ownerId = state.ownerId(); contract = state.contract(); expectedRevision = state.revision();
            expectedStateHash = state.sha256(); sequence = state.pending().receipt().sequence();
            receiptHash = state.pending().receipt().sha256(); this.disposition = disposition;
            this.intervention = intervention;
            this.reward = reward; this.residual = vector(residual, contract.featureCount(), MAX_L1, true); this.updates = updates;
            var text = new StringBuilder("personal-update-v1\n").append(expectedStateHash).append('\n').append(receiptHash)
                    .append('\n').append(disposition).append('|').append(intervention).append('|').append(Double.toHexString(reward)).append('|').append(updates).append('\n');
            values(text, this.residual); sha256 = hash(text.toString());
        }
        public String ownerId() { return ownerId; }
        public Contract contract() { return contract; }
        public long expectedRevision() { return expectedRevision; }
        public long sequence() { return sequence; }
        public String receiptHash() { return receiptHash; }
        public String sha256() { return sha256; }
        public Disposition disposition() { return disposition; }
        public Intervention intervention() { return intervention; }
        public double reward() { return reward; }
        public List<Double> residual() { return residual; }
    }
    public record Applied(State state, ApplyStatus status) { }

    public static Contract contractFor(AgentPolicy base) {
        if (base instanceof CandidatePolicyV5)
            throw new IllegalArgumentException("V5 private learning is not supported; retained personal state must remain unchanged");
        List<String> names;
        if (base instanceof CandidatePolicy) names = CandidatePolicy.FEATURES;
        else if (base instanceof CandidatePolicyV2) names = CandidatePolicyV2.FEATURES;
        else if (base instanceof CandidatePolicyV3) names = CandidatePolicyV3.FEATURES;
        else if (base instanceof CandidatePolicyV4) names = CandidatePolicyV4.FEATURES;
        else throw new IllegalArgumentException("Personal adaptation supports exact verified v1/v2/v3/v4 classes only");
        return new Contract(base.version(), base.sha256(), featureHash(base.version(), base.semantics(), base.sensorContract(), names), names.size(), RULE_HASH);
    }

    /** Shape-valid incompatible data can be retained on load without authorizing inference or learning. */
    public static boolean compatible(Contract contract) {
        if (contract == null || !RULE_HASH.equals(contract.ruleHash())) return false;
        return switch (contract.modelVersion()) {
            case 1 -> contract.featureCount() == CandidatePolicy.FEATURES.size() && contract.featureHash().equals(V1_FEATURE_HASH);
            case 2 -> contract.featureCount() == CandidatePolicyV2.FEATURES.size() && contract.featureHash().equals(V2_FEATURE_HASH);
            case 3 -> contract.featureCount() == CandidatePolicyV3.FEATURES.size() && contract.featureHash().equals(V3_FEATURE_HASH);
            case 4 -> contract.featureCount() == CandidatePolicyV4.FEATURES.size() && contract.featureHash().equals(V4_FEATURE_HASH);
            default -> false;
        };
    }

    /** lastSequence is the owner's current sequence at explicit enable; old history is not trained. */
    public static State fresh(String ownerId, Contract contract, long lastSequence) {
        require(compatible(contract), "Cannot enable an incompatible personal contract");
        return new State(ownerId, contract, 0, lastSequence, 0, Status.ACTIVE,
                java.util.Collections.nCopies(contract.featureCount(), 0.0), null, "");
    }

    /** Call only after world acceptance, in the SAME durable action state. */
    public static State accept(State state, Receipt receipt, AgentExperience.State ownMemory) {
        alive(state); matches(state, receipt.ownerId(), receipt.contract());
        var episode = latestEpisode(ownMemory, state.ownerId(), receipt.sequence());
        verify(receipt, episode); supported(receipt);
        require(!"DIED".equals(episode.result()) && (episode.after() == null || episode.after().needs().health() > 0), "Death cannot accept learning work");
        if (state.pending() != null) {
            require(state.pending().receipt().equals(receipt) && state.pending().acceptedBody().equals(episode.accepted()), "Do not overwrite an unresolved own sample");
            return state;
        }
        require(receipt.expectedRevision() == state.revision() && receipt.sequence() > state.lastResolvedSequence(), "Stale accepted receipt");
        return new State(state.ownerId(), state.contract(), increment(state.revision()), state.lastResolvedSequence(), state.updates(), state.status(),
                state.residual(), new Pending(receipt, episode.accepted()), state.lastUpdateHash());
    }

    /** Pure bounded work; completion/recovery eligibility must additionally be checked by the runtime. */
    public static Update propose(State state, AgentExperience.State ownMemory) {
        interrupted(); alive(state); require(state.pending() != null, "No accepted own sample");
        var sample = state.pending(); var episode = retainedEpisode(ownMemory, state.ownerId(), sample.receipt().sequence());
        verify(sample.receipt(), episode); supported(sample.receipt());
        require(sample.acceptedBody().equals(episode.accepted()), "Accepted body changed");
        require(episode.after() != null && !"ACCEPTED".equals(episode.result()), "Action has no terminal outcome");
        require(!"DIED".equals(episode.result()) && episode.after().needs().health() > 0, "No post-death gradient; terminate this life");
        if ("CANCELLED".equals(episode.result()) || episode.action().kind() == Kind.CANCEL)
            return new Update(state, Disposition.SKIPPED_CANCELLED, Intervention.NONE, 0, state.residual(), state.updates());
        require("COMPLETED".equals(episode.result()), "Unsupported outcome");
        if (state.status() == Status.CAPPED) return new Update(state, Disposition.SKIPPED_CAP, Intervention.NONE, 0, state.residual(), state.updates());
        double reward = completedReward(episode), norm = 1;
        List<Double> features = sample.receipt().features();
        double prediction = sample.receipt().baseScore() + adjustment(state, features);
        for (int i = 0; i < features.size(); i++) { check(i); norm += features.get(i) * features.get(i); }
        double error = clip(reward - prediction, ERROR_CLIP); var next = new ArrayList<Double>(features.size()); double l1 = 0;
        for (int i = 0; i < features.size(); i++) {
            check(i); double value = state.residual().get(i) + LEARNING_RATE * error * features.get(i) / norm;
            next.add(value); l1 += Math.abs(value);
        }
        if (l1 > MAX_L1) for (int i = 0; i < next.size(); i++) { check(i); next.set(i, next.get(i) * MAX_L1 / l1); }
        return new Update(state, Disposition.LEARNED, Intervention.NONE, reward, next, state.updates() + 1);
    }

    /**
     * Metadata only: an intervention abandons learning eligibility, NOT the physical episode.
     * Persist this resolution atomically before an operator appends/replaces another action.
     * Even an incompatible saved contract can be preserved and have its pending sample skipped.
     */
    public static Update skipForIntervention(State state, AgentExperience.State ownMemory, Intervention reason) {
        notDead(state); require(state.pending() != null && reason != null && reason != Intervention.NONE, "Missing pending sample or intervention reason");
        var sample = state.pending(); var episode = retainedEpisode(ownMemory, state.ownerId(), sample.receipt().sequence());
        verify(sample.receipt(), episode);
        require(sample.acceptedBody().equals(episode.accepted()), "Accepted body changed");
        require(!"DIED".equals(episode.result()) && (episode.after() == null || episode.after().needs().health() > 0), "Do not resolve learning after death");
        return new Update(state, Disposition.SKIPPED_INTERVENTION, reason, 0, state.residual(), state.updates());
    }

    /** Apply to CURRENT state and journal atomically. Duplicate/stale/dead proposals never learn. */
    public static Applied apply(State current, Update update) {
        Objects.requireNonNull(update); matches(current, update.ownerId, update.contract);
        if (current.status() == Status.DEAD) return new Applied(current, ApplyStatus.DEAD);
        if (update.disposition != Disposition.SKIPPED_INTERVENTION) require(compatible(current.contract()), "Incompatible learning update");
        if (current.lastResolvedSequence() == update.sequence && current.lastUpdateHash().equals(update.sha256))
            return new Applied(current, ApplyStatus.ALREADY_APPLIED);
        if (current.revision() != update.expectedRevision || !current.sha256().equals(update.expectedStateHash)
                || current.pending() == null || !current.pending().receipt().sha256().equals(update.receiptHash))
            return new Applied(current, ApplyStatus.STALE);
        State next = new State(current.ownerId(), current.contract(), increment(current.revision()), update.sequence,
                update.updates, update.updates == MAX_UPDATES ? Status.CAPPED : Status.ACTIVE, update.residual, null, update.sha256);
        return new Applied(next, ApplyStatus.APPLIED);
    }

    /** Metadata-only terminal transition; retains frozen parameters/receipt for audit. Idempotent. */
    public static State terminate(State state) {
        Objects.requireNonNull(state); if (state.status() == Status.DEAD) return state;
        return new State(state.ownerId(), state.contract(), state.revision() == Long.MAX_VALUE ? Long.MAX_VALUE : state.revision() + 1,
                state.lastResolvedSequence(), state.updates(), Status.DEAD, state.residual(), state.pending(), state.lastUpdateHash());
    }

    public static double adjustment(State state, List<Double> features) {
        alive(state); require(features != null && features.size() == state.contract().featureCount(), "Wrong feature length");
        double value = 0;
        for (int i = 0; i < features.size(); i++) {
            check(i); Double feature = features.get(i); require(feature != null && Double.isFinite(feature) && Math.abs(feature) <= 1, "Invalid feature");
            value += state.residual().get(i) * feature;
        }
        return clip(value, MAX_SCORE_ADJUSTMENT);
    }

    /** Inference overload avoids boxing every candidate; only the selected receipt is boxed/copied. */
    public static double adjustment(State state, double[] features) {
        alive(state); require(features != null && features.length == state.contract().featureCount(), "Wrong feature length");
        double value = 0;
        for (int i = 0; i < features.length; i++) {
            check(i); double feature = features[i]; require(Double.isFinite(feature) && Math.abs(feature) <= 1, "Invalid feature");
            value += state.residual().get(i) * feature;
        }
        return clip(value, MAX_SCORE_ADJUSTMENT);
    }

    /** Actual own body deltas plus versioned operation priors. Never evaluates cancelled/dead episodes. */
    public static double completedReward(AgentExperience.Episode episode) {
        Objects.requireNonNull(episode);
        require("COMPLETED".equals(episode.result()) && episode.action().kind() != Kind.CANCEL
                && episode.after() != null && episode.after().needs().health() > 0, "Reward requires living completed non-cancellation outcome");
        var before = episode.accepted(); var after = episode.after(); var action = episode.action();
        double reward = 4 * (square(before.needs().hunger() / 100) - square(after.needs().hunger() / 100))
                + 5 * (square(before.needs().thirst() / 100) - square(after.needs().thirst() / 100))
                + 3 * (square(before.needs().fatigue() / 100) - square(after.needs().fatigue() / 100))
                + 8 * (after.needs().health() - before.needs().health()) / 100;
        reward -= action.kind() == Kind.WAIT ? .03 : .12;
        reward -= .0005 * Math.min(2000, after.tick() - before.tick());
        double gained = changed(before.cargo(), after.cargo()), removed = changed(after.cargo(), before.cargo());
        boolean mineralGain = mineralChange(before.cargo(), after.cargo()) > 0, mineralRemoved = mineralChange(after.cargo(), before.cargo()) > 0;
        switch (action.kind()) {
            case HARVEST -> {
                if (mineralGain) reward += .44;
                else if (gain(before.cargo(), after.cargo(), "minecraft:sweet_berries") + gain(before.cargo(), after.cargo(), "minecraft:wheat") > 0) reward += .56;
                else if (gain(before.cargo(), after.cargo(), "minecraft:oak_log") > 0) reward += .29;
                else if (gained > 0) reward += .04;
            }
            case DEPOSIT -> {
                if (removed > 0) reward += .12 + Math.min(.40, .65 * Math.min(1, removed / 64)
                        + (mineralRemoved ? .22 : 0) + .50 * Math.min(1, gain(after.cargo(), before.cargo(), "minecraft:sweet_berries") / 12));
                if (removedUsableTool(before, after)) reward -= .60;
            }
            // A full-batch transfer loop cannot be profitable from these material priors alone.
            case WITHDRAW -> reward -= .50;
            // Changing cells is not a useful outcome by itself. Actual own need/health
            // changes above still count; movement retains its action, time and wear costs.
            case MOVE -> { }
            case CRAFT -> {
                if (!before.cargo().equals(after.cargo())) reward += .28 - .18 * Math.min(1, removed / 16);
                if (gainedUsableTool(before, after)) reward += .60;
            }
            case EQUIP -> {
                if (before.equipment().known() && after.equipment().known()
                        && !before.equipment().remainingUses().containsKey(action.resourceId())
                        && after.equipment().remainingUses().getOrDefault(action.resourceId(), 0) > 0
                        && gain(after.cargo(), before.cargo(), action.resourceId()) > 0) reward += .45;
            }
            case PLACE -> { if (gain(after.cargo(), before.cargo(), action.resourceId()) > 0) reward += .16; }
            default -> { }
        }
        if (before.equipment().known() && after.equipment().known()) {
            double wear = 0;
            for (var tool : before.equipment().remainingUses().entrySet()) {
                interrupted(); wear += Math.max(0, tool.getValue() - after.equipment().remainingUses().getOrDefault(tool.getKey(), 0)) / (double) ToolCatalog.maxUses(tool.getKey());
            }
            reward -= .25 * Math.min(1, wear);
        }
        return clip(reward, 8);
    }

    private static boolean removedUsableTool(AgentExperience.Body before, AgentExperience.Body after) {
        if (!before.equipment().known()) return false;
        for (var tool : ToolCatalog.tools().values()) {
            interrupted();
            if (gain(after.cargo(), before.cargo(), tool.itemId()) > 0 && ToolCatalog.bestAvailable(tool.kind(), before.equipment().remainingUses()).isEmpty()) return true;
        }
        return false;
    }
    private static boolean gainedUsableTool(AgentExperience.Body before, AgentExperience.Body after) {
        if (!before.equipment().known()) return false;
        for (var tool : ToolCatalog.tools().values()) {
            interrupted();
            if (gain(before.cargo(), after.cargo(), tool.itemId()) > 0 && ToolCatalog.bestAvailable(tool.kind(), before.equipment().remainingUses()).isEmpty()) return true;
        }
        return false;
    }
    private static double changed(Map<String, Integer> before, Map<String, Integer> after) {
        double result = 0; for (String item : after.keySet()) { interrupted(); result += gain(before, after, item); } return result;
    }
    private static double mineralChange(Map<String, Integer> before, Map<String, Integer> after) {
        double result = 0; for (String item : MINERALS) { interrupted(); result += gain(before, after, item); } return result;
    }
    private static double gain(Map<String, Integer> before, Map<String, Integer> after, String item) { return Math.max(0, (long) after.getOrDefault(item, 0) - before.getOrDefault(item, 0)); }
    private static AgentExperience.Episode latestEpisode(AgentExperience.State memory, String ownerId, long sequence) {
        require(memory != null && memory.ownerId().equals(ownerId), "Episode belongs to another owner");
        require(!memory.episodes().isEmpty() && memory.episodes().getLast().sequence() == sequence, "Exact latest own episode missing; do not fabricate a replacement");
        return memory.episodes().getLast();
    }
    private static AgentExperience.Episode retainedEpisode(AgentExperience.State memory, String ownerId, long sequence) {
        require(memory != null && memory.ownerId().equals(ownerId), "Episode belongs to another owner");
        require(!memory.episodes().isEmpty(), "Own experience is empty");
        var last = memory.episodes().getLast();
        require(!"DIED".equals(last.result()) && (last.after() == null || last.after().needs().health() > 0), "Latest own history ends in death");
        for (var episode : memory.episodes()) if (episode.sequence() == sequence) return episode;
        throw new IllegalArgumentException("Exact accepted own episode was evicted; do not fabricate its outcome");
    }
    private static void verify(Receipt receipt, AgentExperience.Episode episode) {
        require(receipt.contract().controllerId().equals(episode.controllerId()) && receipt.action().equals(episode.action())
                && receipt.observedBody().equals(episode.before().body()), "Accepted episode differs from selected own receipt");
    }
    private static void matches(State state, String ownerId, Contract contract) {
        require(state != null && state.ownerId().equals(ownerId) && state.contract().equals(contract), "Owner/base/feature/rule contract mismatch");
    }
    private static void supported(Receipt receipt) {
        boolean supported = switch (receipt.action().kind()) {
            case WAIT, CANCEL, MOVE, HARVEST, DRINK, EAT, DEPOSIT, REST, WITHDRAW, CRAFT, PLACE -> true;
            case EQUIP -> receipt.contract().modelVersion() >= 2 && receipt.contract().modelVersion() <= 4;
            case TILL, EAT_CARRIED -> receipt.contract().modelVersion() == 4;
            default -> false;
        };
        require(supported, "Action outside frozen model vocabulary");
    }
    private static void notDead(State state) { require(state != null && state.status() != Status.DEAD, "Life is permanently terminal"); }
    private static void alive(State state) { notDead(state); require(compatible(state.contract()), "Incompatible personal contract; preserve it without learning"); }
    private static List<Double> vector(List<Double> source, int length, double bound, boolean l1Bound) {
        require(source != null && source.size() == length && length <= MAX_FEATURES, "Invalid vector length");
        List<Double> copy;
        try { copy = List.copyOf(source); } catch (NullPointerException invalid) { throw new IllegalArgumentException("Null vector element", invalid); }
        require(copy.size() == length, "Vector grew while copied"); double l1 = 0;
        for (double value : copy) { require(Double.isFinite(value) && Math.abs(value) <= bound + (l1Bound ? 1e-12 : 0), "Invalid bounded vector value"); l1 += Math.abs(value); }
        require(!l1Bound || l1 <= MAX_L1 + 1e-12, "Residual exceeds total influence cap"); return copy;
    }
    private static long increment(long value) { require(value < Long.MAX_VALUE, "Personal revision exhausted"); return value + 1; }
    private static double square(double value) { return value * value; }
    private static double clip(double value, double cap) { return Math.max(-cap, Math.min(cap, value)); }
    private static void owner(String id) { require(id != null && id.length() <= MAX_RESIDENT_ID_LENGTH && id.matches("[A-Za-z0-9_.:-]+"), "Invalid private owner id"); }
    private static void digest(String value) { require(value != null && value.matches("[0-9a-f]{64}"), "Invalid canonical hash"); }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalArgumentException(message); }
    private static void check(int index) { if ((index & 31) == 0) interrupted(); }
    private static void interrupted() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("Personal work interrupted"); }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String featureHash(int version, String semantics, String sensor, List<String> names) {
        return hash("personal-features-v1\n" + version + '\n' + semantics + '\n' + sensor + '\n' + String.join(",", names));
    }
    private static void contract(StringBuilder out, Contract c) { out.append(c.modelVersion()).append('|').append(c.baseHash()).append('|').append(c.featureHash()).append('|').append(c.featureCount()).append('|').append(c.ruleHash()).append('\n'); }
    private static void values(StringBuilder out, List<Double> values) { for (double value : values) out.append(Double.toHexString(value)).append('|'); out.append('\n'); }
    private static void position(StringBuilder out, Position p) { if (p == null) out.append("none"); else out.append(p.x()).append(',').append(p.y()).append(',').append(p.z()); }
    private static void action(StringBuilder out, AgentExperience.Action action) { out.append(action.kind()).append('|'); position(out, action.target()); out.append('|').append(action.resourceId()).append('|').append(action.count()).append('\n'); }
    private static void body(StringBuilder out, AgentExperience.Body body) {
        out.append(body.tick()).append('|'); position(out, body.position()); out.append('\n');
        values(out, List.of(body.needs().hunger(), body.needs().thirst(), body.needs().fatigue(), body.needs().health()));
        new TreeMap<>(body.cargo()).forEach((item, amount) -> out.append(item).append('=').append(amount).append('|')); out.append('\n').append(body.equipment().known()).append('|');
        new TreeMap<>(body.equipment().remainingUses()).forEach((item, uses) -> out.append(item).append('=').append(uses).append('|')); out.append('\n');
    }
    private static String rules() {
        var out = new StringBuilder("personal-completed-own-v1\nstep=.02,error_clip=1,l1=.15,score_cap=.15,updates=10000\n")
                .append("needs_squared=4,5,3;health_delta=8;wait_cost=.03;other_cost=.12;time=.0005*min(2000,ticks);wear=.25*min(1,fraction)\n")
                .append("harvest=mineral:.44,food:.56,log:.29,other:.04;deposit=.12+min(.40,.65*amount/64+.22*mineral+.50*berries/12)-.60*usable_tool\n")
                .append("withdraw=-.50;move=0_position_bonus;craft=.28-.18*inputs/16+.60*usable_tool;equip=.45_if_actual;place=.16_if_paid;reward_clip=8\n")
                .append("fractions_cap_at_one;cancelled_outcome_or_cancel_intent=skip;death=terminal_no_gradient;no_world_state_or_other_owners\n");
        MINERALS.forEach(item -> out.append("mineral|").append(item).append('\n'));
        ToolCatalog.tools().values().stream().sorted(java.util.Comparator.comparing(ToolCatalog.Tool::itemId)).forEach(tool ->
                out.append("tool|").append(tool.itemId()).append('|').append(tool.kind()).append('|').append(tool.maxUses()).append('\n'));
        return out.toString();
    }
}
