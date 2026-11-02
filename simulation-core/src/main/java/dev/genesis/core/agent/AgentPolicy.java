package dev.genesis.core.agent;

/** Immutable, bounded local model family; serialized weights are data, never executable code. */
public interface AgentPolicy {
    int MAX_MODEL_BYTES = CandidatePolicy.MAX_MODEL_BYTES;
    int version();
    String encode();
    String sha256();
    String semantics();
    String sensorContract();
    CandidatePolicy.Decision decide(WorldAgentProtocol.Observation observation);

    static AgentPolicy decode(String text) {
        if (text == null || text.length() > MAX_MODEL_BYTES) throw new IllegalArgumentException("Missing or oversized local model");
        if (text.startsWith(CandidatePolicy.MAGIC + "\n")) return CandidatePolicy.decode(text);
        if (text.startsWith(CandidatePolicyV2.MAGIC + "\n")) return CandidatePolicyV2.decode(text);
        if (text.startsWith(CandidatePolicyV3.MAGIC + "\n")) return CandidatePolicyV3.decode(text);
        if (text.startsWith(CandidatePolicyV4.MAGIC + "\n")) return CandidatePolicyV4.decode(text);
        if (text.startsWith(CandidatePolicyV5.MAGIC + "\n")) return CandidatePolicyV5.decode(text);
        throw new IllegalArgumentException("Unknown local model family");
    }
}
