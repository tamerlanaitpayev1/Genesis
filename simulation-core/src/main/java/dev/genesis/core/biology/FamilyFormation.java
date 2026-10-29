package dev.genesis.core.biology;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Eligibility checks for an explicit family proposal, not automatic conception,
 * a birth process, a legal adoption decision, or a partnership assignment.
 * Caregiving and genetic contribution are deliberately separate.
 */
public final class FamilyFormation {
    public static final int MAX_CAREGIVERS = 8;

    private FamilyFormation() { }

    public static Assessment adoption(List<Participant> caregivers) {
        List<Participant> checked = caregivers(caregivers);
        Reason reason = freeAdultAgreement(checked);
        return new Assessment(Route.ADOPTION, reason, ids(checked), List.of(), -1);
    }

    public static Assessment biological(List<Participant> caregivers, Participant ovaContributor,
                                        Participant spermContributor, Participant gestationalParticipant) {
        List<Participant> checked = caregivers(caregivers);
        Objects.requireNonNull(ovaContributor, "ovaContributor");
        Objects.requireNonNull(spermContributor, "spermContributor");
        Objects.requireNonNull(gestationalParticipant, "gestationalParticipant");
        if (ovaContributor.id() == spermContributor.id())
            throw new IllegalArgumentException("Two distinct genetic contributors are required");
        Map<Integer, Participant> identities = new HashMap<>();
        for (Participant participant : checked) identity(identities, participant);
        identity(identities, ovaContributor);
        identity(identities, spermContributor);
        identity(identities, gestationalParticipant);
        Reason reason = freeAdultAgreement(checked);
        if (reason == Reason.ELIGIBLE)
            reason = freeAdultAgreement(List.of(ovaContributor, spermContributor, gestationalParticipant));
        if (reason == Reason.ELIGIBLE && (ovaContributor.profile().familyFunctionIndices().ova() <= 0
                || spermContributor.profile().familyFunctionIndices().sperm() <= 0
                || gestationalParticipant.profile().familyFunctionIndices().gestation() <= 0))
            reason = Reason.FUNCTION_NOT_ESTABLISHED;
        return new Assessment(Route.BIOLOGICAL, reason, ids(checked),
                List.of(ovaContributor.id(), spermContributor.id()), gestationalParticipant.id());
    }

    private static void identity(Map<Integer, Participant> known, Participant participant) {
        Participant previous = known.putIfAbsent(participant.id(), participant);
        if (previous != null && !previous.equals(participant))
            throw new IllegalArgumentException("Conflicting facts or consent for the same participant");
    }

    private static List<Participant> caregivers(List<Participant> participants) {
        List<Participant> result = List.copyOf(participants);
        if (result.isEmpty() || result.size() > MAX_CAREGIVERS)
            throw new IllegalArgumentException("Caregiver list outside bounded size");
        Set<Integer> ids = new HashSet<>();
        for (Participant participant : result)
            if (!ids.add(participant.id()))
                throw new IllegalArgumentException("Duplicate caregiver identity");
        return result;
    }

    private static List<Integer> ids(List<Participant> participants) {
        return participants.stream().map(Participant::id).toList();
    }

    private static Reason freeAdultAgreement(List<Participant> participants) {
        for (Participant participant : participants) {
            if (!participant.profile().ageKnown()) return Reason.AGE_UNKNOWN;
            if (!participant.profile().isAdult()) return Reason.NOT_ADULT;
            if (!participant.consent().freelyGiven()) return Reason.NO_FREE_AGREEMENT;
        }
        return Reason.ELIGIBLE;
    }

    public enum Route { ADOPTION, BIOLOGICAL }

    public enum Reason { ELIGIBLE, AGE_UNKNOWN, NOT_ADULT, NO_FREE_AGREEMENT, FUNCTION_NOT_ESTABLISHED }

    /** Consent applies to this proposal and must be checked again if it is withdrawn or circumstances change. */
    public record Consent(boolean agreed, boolean informed, boolean canWithdraw,
                          boolean underPressure, boolean safeRefusal) {
        public boolean freelyGiven() {
            return agreed && informed && canWithdraw && !underPressure && safeRefusal;
        }

        public static Consent absent() { return new Consent(false, false, false, false, false); }
    }

    public record Participant(int id, BiologicalProfile profile, Consent consent) {
        public Participant {
            if (id < 0) throw new IllegalArgumentException("Negative participant ID");
            Objects.requireNonNull(profile, "profile");
            Objects.requireNonNull(consent, "consent");
        }
    }

    public record Assessment(Route route, Reason reason, List<Integer> caregiverIds,
                             List<Integer> geneticContributorIds, int gestationalParticipantId) {
        public Assessment {
            Objects.requireNonNull(route, "route");
            Objects.requireNonNull(reason, "reason");
            caregiverIds = List.copyOf(caregiverIds);
            geneticContributorIds = List.copyOf(geneticContributorIds);
            if (caregiverIds.isEmpty() || caregiverIds.size() > MAX_CAREGIVERS)
                throw new IllegalArgumentException("Invalid caregiver count");
            if (caregiverIds.stream().anyMatch(id -> id < 0)
                    || new HashSet<>(caregiverIds).size() != caregiverIds.size())
                throw new IllegalArgumentException("Invalid caregiver identities");
            if (route == Route.ADOPTION && (!geneticContributorIds.isEmpty() || gestationalParticipantId != -1))
                throw new IllegalArgumentException("Adoption does not assign biological contributors");
            if (route == Route.BIOLOGICAL && (geneticContributorIds.size() != 2
                    || new HashSet<>(geneticContributorIds).size() != 2
                    || geneticContributorIds.stream().anyMatch(id -> id < 0) || gestationalParticipantId < 0))
                throw new IllegalArgumentException("Invalid biological contributor identities");
        }

        public boolean eligible() { return reason == Reason.ELIGIBLE; }
    }
}
