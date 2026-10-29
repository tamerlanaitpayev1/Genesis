package dev.genesis.social;

import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.SocialSimulation;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Path;

/** Bounded recorded attempts with context captured by the engine before the action, never inferred. */
final class DecisionTraceReport {
    static final String HEADER = "scenario,resident,sequence,tick,goal,action,reason,target_resident,target_patch,proposal,"
            + "x,z,hunger,thirst,fatigue,health,food,water,cooperation_belief,exchange_belief,known_patch_count,"
            + "partner_trust,other_food,other_water,patch_amount,patch_observed_at,context_source,independence,confidence,"
            + "dependency,perceived_threat,social_support,authority_trust,resistance,"
            + "care_evidence_present,care_dependent,care_observed_at,care_age_at_decision,care_recheck_due_at_decision,"
            + "care_last_known_x,care_last_known_z,care_observer_x,care_observer_z,care_observed_hunger,care_observed_thirst,"
            + "care_observed_food,care_observed_water,care_observed_alive,care_observed_dependent";

    private DecisionTraceReport() { }

    static void append(BufferedWriter writer, String scenario, SocialState state) throws IOException {
        for (var resident : state.residents()) {
            for (var entry : resident.decisionTrace().entries()) {
                var context = entry.context();
                var needs = context.needs();
                var autonomy = context.autonomy();
                // A retained encounter, not a lookup of the child or the caregiver's latest memory.
                var care = context.careEvidence().isEmpty() ? null : context.careEvidence().getFirst();
                SocialEventLog.writeRow(writer, scenario, resident.id(), entry.sequence(), entry.tick(), entry.goal(),
                        entry.action(), entry.reason(), entry.targetResidentId(), entry.targetPatchId(), entry.proposalId(),
                        context.position().x(), context.position().z(), needs.hunger(), needs.thirst(), needs.fatigue(), needs.health(),
                        context.inventory().food(), context.inventory().water(), context.cooperationBelief(), context.exchangeBelief(),
                        context.knownPatchCount(), context.partnerTrust(), context.otherFood(), context.otherWater(),
                        context.patchAmount(), context.patchObservedAt(), autonomy.sourceId(), autonomy.independence(),
                        autonomy.confidence(), autonomy.dependency(), autonomy.perceivedThreat(), autonomy.socialSupport(),
                        autonomy.authorityTrust(), autonomy.resistance(), care != null,
                        care == null ? "" : care.dependentId(), care == null ? "" : care.observedAt(),
                        care == null ? "" : entry.tick() - care.observedAt(),
                        care == null ? "" : entry.tick() - care.observedAt() >= SocialSimulation.CARE_RECHECK_TICKS,
                        care == null ? "" : care.position().x(), care == null ? "" : care.position().z(),
                        care == null ? "" : care.observerPosition().x(), care == null ? "" : care.observerPosition().z(),
                        care == null ? "" : care.hunger(), care == null ? "" : care.thirst(),
                        care == null ? "" : care.inventory().food(), care == null ? "" : care.inventory().water(),
                        care == null ? "" : care.alive(), care == null ? "" : care.dependent());
            }
        }
    }

    static void write(Path path, String scenario, SocialState state) throws IOException {
        StringWriter text = new StringWriter();
        try (BufferedWriter writer = new BufferedWriter(text)) {
            writer.write(HEADER); writer.newLine();
            append(writer, scenario, state);
        }
        ReportFiles.write(path, text.toString());
    }
}
