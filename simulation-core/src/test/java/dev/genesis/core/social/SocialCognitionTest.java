package dev.genesis.core.social;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SocialCognitionTest {
    private static PersonalMemory.Event event(long id, PersonalMemory.Kind kind, int actor, int target) {
        return new PersonalMemory.Event(id, id, kind, actor, target, 1, 0, List.of());
    }

    private static ReflectionSystem.Result reflect(PersonalMemory memory, long tick) {
        return ReflectionSystem.empty().reflect(memory, KnowledgeBase.empty(), RelationshipGraph.empty(),
                BeliefSystem.empty(), tick);
    }

    @Test
    void strangersStartNeutralWithNoInformationOrAssignedDisposition() {
        assertTrue(PersonalMemory.empty(0).entries().isEmpty());
        assertTrue(KnowledgeBase.empty().find(1).isEmpty());
        assertEquals(0, RelationshipGraph.empty().get(1).trust());
        assertEquals(0.5, BeliefSystem.empty().value(BeliefSystem.Topic.COOPERATION));
        assertEquals(0, BeliefSystem.empty().estimate(BeliefSystem.Topic.COOPERATION).confidence());
    }

    @Test
    void unknownUnwitnessedEventCannotEnterPersonalKnowledgeAsFact() {
        var gift = event(1, PersonalMemory.Kind.GIFT, 1, 2);
        assertThrows(IllegalArgumentException.class, () -> PersonalMemory.empty(0).observe(gift));
        assertTrue(reflect(PersonalMemory.empty(0), 1).knowledge().find(1).isEmpty());
        var witness = new PersonalMemory.Event(1, 1, PersonalMemory.Kind.GIFT, 1, 2, 1, 0, List.of(0));
        var result = reflect(PersonalMemory.empty(0).observe(witness), 1);
        assertTrue(result.knowledge().find(1).orElseThrow().verified());
        // Watching an exchange isn't proof that the viewer personally benefited.
        assertEquals(0.5, result.beliefs().value(BeliefSystem.Topic.COOPERATION));
    }

    @Test
    void rumorLoopsCannotTurnHearsayIntoFactOrChangeTrust() {
        var gift = event(1, PersonalMemory.Kind.GIFT, 1, 2);
        var memory = PersonalMemory.empty(0).hear(gift, 1, 2).hear(gift, 2, 3);
        var result = reflect(memory, 3);
        assertEquals(1, memory.entries().size());
        var claim = result.knowledge().find(1).orElseThrow();
        assertFalse(claim.verified());
        assertEquals(1, claim.source());
        assertEquals(0.25, claim.confidence());
        assertEquals(0, result.relationships().get(1).trust());
        assertEquals(0.5, result.beliefs().value(BeliefSystem.Topic.COOPERATION));
    }

    @Test
    void firsthandVerificationUpgradesHearsayOnce() {
        var gift = event(1, PersonalMemory.Kind.GIFT, 1, 0);
        var memory = PersonalMemory.empty(0).hear(gift, 2, 1).observe(gift);
        var result = reflect(memory, 1);
        assertTrue(result.knowledge().find(1).orElseThrow().verified());
        assertEquals(0.08, result.relationships().get(1).trust());
        var repeated = result.state().reflect(memory, result.knowledge(), result.relationships(), result.beliefs(), 1);
        assertEquals(result, repeated);
    }

    @Test
    void memoryEvictionAndRestartedReflectionCannotReplayAnOldGift() {
        var original = event(1, PersonalMemory.Kind.GIFT, 1, 0);
        var memory = PersonalMemory.empty(0).observe(original);
        var first = reflect(memory, 1);
        for (int id = 2; id <= 90; id++) {
            memory = memory.observe(event(id, PersonalMemory.Kind.GATHER, 0, -1));
        }
        assertEquals(PersonalMemory.CAPACITY, memory.entries().size());
        var restored = new PersonalMemory(memory.ownerId(), memory.nextSequence(),
                memory.lastDirectEventId(), memory.entries());
        assertEquals(restored, restored.observe(original));
        var result = first.state().reflect(restored, first.knowledge(), first.relationships(), first.beliefs(), 90);
        double decayed = 0.08 * StrictMath.exp(-89 / RelationshipGraph.DECAY_TICKS);
        assertEquals(decayed, result.relationships().get(1).trust(), 1e-15);
        assertEquals(64, result.knowledge().claims().size());
    }

    @Test
    void rumorsAfterEvidenceEvictionStillCannotEarnSocialCredit() {
        var memory = PersonalMemory.empty(0);
        for (int id = 1; id <= 70; id++) memory = memory.observe(event(id, PersonalMemory.Kind.GATHER, 0, -1));
        var before = reflect(memory, 70);
        var rumor = event(1, PersonalMemory.Kind.GIFT, 1, 0);
        memory = memory.hear(rumor, 2, 71);
        var after = before.state().reflect(memory, before.knowledge(), before.relationships(), before.beliefs(), 71);
        assertFalse(after.knowledge().find(1).orElseThrow().verified());
        assertEquals(0, after.relationships().get(1).trust());
    }

    @Test
    void contraryEvidenceRevisesBeliefWithoutErasingPreviousExperience() {
        var memory = PersonalMemory.empty(0)
                .observe(event(1, PersonalMemory.Kind.GIFT, 1, 0))
                .observe(event(2, PersonalMemory.Kind.GIFT, 1, 0));
        var before = reflect(memory, 2);
        memory = memory.observe(event(3, PersonalMemory.Kind.PROMISE_BROKEN, 1, 0));
        var after = before.state().reflect(memory, before.knowledge(), before.relationships(), before.beliefs(), 3);
        assertTrue(after.beliefs().value(BeliefSystem.Topic.COOPERATION)
                < before.beliefs().value(BeliefSystem.Topic.COOPERATION));
        var evidence = after.beliefs().estimate(BeliefSystem.Topic.COOPERATION);
        assertTrue(evidence.positiveEvidence() > 0.9);
        assertEquals(0.25, evidence.negativeEvidence());
        assertEquals(3, memory.entries().size());
    }

    @Test
    void refusalAloneDoesNotProveDeceptionOrCreateAnEnemy() {
        var result = reflect(PersonalMemory.empty(0)
                .observe(event(1, PersonalMemory.Kind.REFUSAL, 1, 0)), 1);
        assertEquals(0, result.relationships().get(1).trust());
        assertEquals(0.5, result.beliefs().value(BeliefSystem.Topic.COOPERATION));
    }

    @Test
    void cooperationDoesNotGiveTheDonorAutomaticCreditFromThemselves() {
        var result = reflect(PersonalMemory.empty(0).observe(event(1, PersonalMemory.Kind.GIFT, 0, 1)), 1);
        assertEquals(0.5, result.beliefs().value(BeliefSystem.Topic.COOPERATION));
        assertEquals(0, result.relationships().get(1).trust());
    }

    @Test
    void evidenceAndRelationsAreBoundedAndFadeWithoutFreshEvidence() {
        var beliefs = BeliefSystem.empty();
        var relations = RelationshipGraph.empty();
        for (int i = 0; i < 1000; i++) {
            beliefs = beliefs.observe(BeliefSystem.Topic.COOPERATION, 1, 1);
            relations = relations.apply(1, 0.1, 0.2, 1);
        }
        assertEquals(32, beliefs.estimate(BeliefSystem.Topic.COOPERATION).positiveEvidence());
        assertEquals(1, relations.get(1).trust());
        assertTrue(beliefs.at(8193).value(BeliefSystem.Topic.COOPERATION) < beliefs.value(BeliefSystem.Topic.COOPERATION));
        assertEquals(StrictMath.exp(-1), relations.at(8193).get(1).trust());
    }

    @Test
    void motivationUsesNeedAndExperienceWithoutAssigningSocialRoles() {
        var well = new MotivationSystem.Needs(0.1, 0.1, 0.1, 1);
        assertEquals(MotivationSystem.Goal.EXPLORE, MotivationSystem.decide(well, 3, 3, BeliefSystem.empty()));
        assertEquals(MotivationSystem.Goal.BUILD_RESERVE, MotivationSystem.decide(well, 0, 3, BeliefSystem.empty()));
        assertEquals(MotivationSystem.Goal.SATISFY_THIRST,
                MotivationSystem.decide(new MotivationSystem.Needs(0.1, 0.9, 0.1, 1), 3, 3, BeliefSystem.empty()));
        var experienced = BeliefSystem.empty().observe(BeliefSystem.Topic.EXCHANGE_BENEFIT, 1, 0);
        assertEquals(MotivationSystem.Goal.CONSIDER_EXCHANGE, MotivationSystem.decide(well, 3, 3, experienced));
    }

    @Test
    void snapshotsDefensivelyCopyAndRejectInvalidRestores() {
        var witnesses = new ArrayList<>(List.of(2));
        var event = new PersonalMemory.Event(1, 1, PersonalMemory.Kind.GIFT, 0, 1, 1, 0, witnesses);
        witnesses.clear();
        assertEquals(List.of(2), event.witnesses());
        assertThrows(UnsupportedOperationException.class, () -> event.witnesses().clear());
        assertThrows(IllegalArgumentException.class, () -> new MotivationSystem.Needs(Double.NaN, 0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new BeliefSystem(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new RelationshipGraph.Relationship(2, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new PersonalMemory(2, 2, 1,
                List.of(new PersonalMemory.Entry(1, event, PersonalMemory.Provenance.DIRECT, 1, 1))));
        assertThrows(IllegalArgumentException.class, () -> BeliefSystem.empty().at(-1));
    }
}
