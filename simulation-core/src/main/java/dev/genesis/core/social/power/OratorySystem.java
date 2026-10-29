package dev.genesis.core.social.power;

import java.util.Objects;

/**
 * One-topic, bounded appraisal of a proposal by an individual listener.
 * A speech never becomes a world fact or changes resources. Interests and evidence are supplied
 * by the listener; the speaker cannot submit them as objective truth.
 */
public final class OratorySystem {
    public static final double MAX_STYLE_EFFECT = 0.03;
    public static final double MAX_CHANGE = 0.2;

    private OratorySystem() { }

    public enum Response { SUPPORT, UNDECIDED, OBJECT, REPEATED }

    /** Monotonic speech IDs are assigned by the hosting debate, not a speaker. */
    public record Speech(long id, int speakerId, double proposalPosition, double clarity) {
        public Speech {
            if (id < 1 || speakerId < 0 || speakerId >= 100)
                throw new IllegalArgumentException("Invalid speech identity");
            unit(proposalPosition); unit(clarity);
        }
    }

    /** All positions refer to the same topic and normalized support scale. */
    public record Appraisal(double personalEvidence, double evidenceConfidence,
                            double personalInterest, double speakerTrust) {
        public Appraisal {
            unit(personalEvidence); unit(evidenceConfidence); unit(personalInterest); unit(speakerTrust);
        }
    }

    /** A single topic per state; constant-size replay protection survives discarded speech text. */
    public record ListenerState(int listenerId, long lastSpeechId, double support) {
        public ListenerState {
            if (listenerId < 0 || listenerId >= 100 || lastSpeechId < 0)
                throw new IllegalArgumentException("Invalid listener state");
            unit(support);
        }

        public static ListenerState neutral(int listenerId) {
            return new ListenerState(listenerId, 0, 0.5);
        }
    }

    public record Result(ListenerState state, Response response, double change, double styleContribution) { }

    public static Result hear(ListenerState listener, Speech speech, Appraisal appraisal) {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(speech, "speech");
        Objects.requireNonNull(appraisal, "appraisal");
        if (listener.listenerId() == speech.speakerId())
            throw new IllegalArgumentException("Speaker cannot earn self-persuasion credit");
        if (speech.id() <= listener.lastSpeechId())
            return new Result(listener, Response.REPEATED, 0, 0);
        double evidence = appraisal.evidenceConfidence()
                * (appraisal.personalEvidence() - listener.support()) * 0.5;
        double interest = (appraisal.personalInterest() - listener.support()) * 0.15;
        double testimony = (speech.proposalPosition() - listener.support()) * appraisal.speakerTrust()
                * (1 - appraisal.evidenceConfidence()) * 0.1;
        // Style can affect attention a little, but cannot reverse strong personal evidence by itself.
        double style = (speech.proposalPosition() - listener.support()) * speech.clarity()
                * appraisal.speakerTrust() * MAX_STYLE_EFFECT;
        double change = Math.max(-MAX_CHANGE, Math.min(MAX_CHANGE, evidence + interest + testimony + style));
        double support = Math.max(0, Math.min(1, listener.support() + change));
        ListenerState updated = new ListenerState(listener.listenerId(), speech.id(), support);
        Response response = support >= 0.6 ? Response.SUPPORT
                : support <= 0.4 ? Response.OBJECT : Response.UNDECIDED;
        return new Result(updated, response, support - listener.support(), style);
    }

    private static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1)
            throw new IllegalArgumentException("Speech appraisal must be finite and normalized");
    }
}
