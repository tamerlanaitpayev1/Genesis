package dev.genesis.core.social;

import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.FamilyFormation;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class CareLocalityTest {
    @Test
    void unseenDistantChildCannotChangeTheCaregiversChoiceOrCreateKnowledge() {
        SocialState initial = family(false, false, .2).state();
        SocialSimulation calm = SocialSimulation.restore(initial);
        SocialSimulation distressed = SocialSimulation.restore(replace(initial, 1,
                person(initial.residents().get(1), new Position(14, 14), .95, .95, .5,
                        initial.residents().get(1).biology())));
        calm.advance(5); distressed.advance(5); // Care is considered after the parent's initial rest.
        assertEquals(calm.state().residents().getFirst(), distressed.state().residents().getFirst());
        var parent = distressed.state().residents().getFirst();
        assertTrue(parent.careObservations().isEmpty());
        assertTrue(parent.decisionTrace().entries().stream()
                .noneMatch(e -> e.goal() == MotivationSystem.Goal.CARE_FOR_DEPENDENT));
    }

    @Test
    void rememberedCalmChildIsRecheckedWithoutPretendingToKnowCurrentNeeds() {
        SocialSimulation simulation = family(true, false, .2);
        simulation.tick();
        var observed = simulation.state().residents().getFirst().careObservations().getFirst();
        SocialState far = moveParent(simulation.state(), new Position(15, 15));
        simulation = SocialSimulation.restore(far);
        boolean rechecked = false;
        for (int step = 0; step < 30; step++) {
            simulation.tick();
            var parent = simulation.state().residents().getFirst();
            var entry = parent.decisionTrace().entries().getLast();
            if (entry.action() == DecisionTrace.Action.CHECK_DEPENDENT) {
                assertEquals(DecisionTrace.Reason.DEPENDENT_OBSERVATION_STALE, entry.reason());
                assertEquals(List.of(observed), entry.context().careEvidence());
                assertTrue(entry.tick() - observed.observedAt() >= SocialSimulation.CARE_RECHECK_TICKS);
                assertEquals(-1, entry.context().otherWater());
                rechecked = true;
                break;
            }
        }
        assertTrue(rechecked, "A calm last sighting must not abandon a known child indefinitely");
    }

    @Test
    void remoteInventoryTransferDoesNotReachAnUninformedCaregiver() {
        SocialState initial = family(false, true, .6).state();
        Resident helper = initial.residents().get(2);
        initial = replace(initial, 2, person(helper, new Position(14, 15), helper.hunger(), helper.thirst(),
                helper.health(), helper.biology()));
        SocialSimulation noHelp = SocialSimulation.restore(initial);
        SocialSimulation helped = SocialSimulation.restore(initial);
        assertEquals(SocialInteraction.Outcome.ACCEPTED, helped.interact(new SocialInteraction.Proposal(
                initial.nextInteractionId(), 2, 1, new Inventory(1, 1), Inventory.EMPTY)));
        noHelp.advance(5); helped.advance(5);
        assertEquals(noHelp.state().residents().getFirst(), helped.state().residents().getFirst());
        assertTrue(helped.state().residents().getFirst().careObservations().isEmpty());
        assertTrue(helped.state().residents().getFirst().memory().entries().isEmpty());
        assertTrue(helped.state().ledger().foodConsumed() > noHelp.state().ledger().foodConsumed());
    }

    @Test
    void becomingAdultIsObservedLocallyRatherThanUpdatingADistantPersonalRecord() {
        SocialSimulation original = family(true, false, .6);
        original.tick();
        SocialState state = moveParent(original.state(), new Position(5, 1));
        Resident child = state.residents().get(1);
        var profile = child.biology();
        var adult = new BiologicalProfile(BiologicalProfile.ADULT_AGE_MONTHS, profile.sexDevelopment(),
                profile.reproductiveCapabilities(), profile.sexualOrientation(), profile.reproductiveHealth(), profile.genotype());
        // Explicit test intervention changes biology while the caregiver is absent.
        SocialSimulation changed = SocialSimulation.restore(replace(state, 1,
                person(child, child.position(), child.hunger(), child.thirst(), child.health(), adult)));
        changed.tick();
        assertTrue(changed.state().residents().getFirst().careObservations().getFirst().dependent());
        changed = SocialSimulation.restore(moveParent(changed.state(), changed.state().residents().get(1).position()));
        changed.tick();
        assertFalse(changed.state().residents().getFirst().careObservations().getFirst().dependent());
    }

    @Test
    void caregiverWalksUsingDirectEvidenceAndTransfersRealSupplies() {
        SocialSimulation simulation = family(true, false, .6);
        simulation.tick(); // Parent is tired: observes the child and rests before making a care decision.
        var observation = simulation.state().residents().getFirst().careObservations().getFirst();
        simulation = SocialSimulation.restore(moveParent(simulation.state(), new Position(6, 1)));
        Position previous = simulation.state().residents().getFirst().position();
        boolean walked = false, offered = false, consumed = false;
        for (int i = 0; i < 35; i++) {
            simulation.tick();
            var state = simulation.state();
            var parent = state.residents().getFirst();
            assertTrue(previous.distance(parent.position()) <= 1, "Care cannot teleport the caregiver");
            previous = parent.position();
            walked |= parent.decisionTrace().entries().stream().anyMatch(e ->
                    e.action() == DecisionTrace.Action.MOVE_TO_DEPENDENT
                            && e.context().careEvidence().contains(observation));
            offered |= state.events().stream().anyMatch(e -> e.kind() == PersonalMemory.Kind.GIFT
                    && e.actor() == 0 && e.target() == 1);
            consumed |= state.events().stream().anyMatch(e -> e.kind() == PersonalMemory.Kind.CONSUME && e.actor() == 1);
            SocialSimulation.restore(state); // Includes quantitative conservation checks.
        }
        assertTrue(walked); assertTrue(offered); assertTrue(consumed);
    }

    @Test
    void helpFromAnotherAdultDoesNotUpdateRemoteKnowledgeAndPreventsAnUnneededDeliveryOnArrival() {
        SocialSimulation simulation = family(true, true, .6);
        simulation.tick();
        SocialState far = moveParent(simulation.state(), new Position(5, 1));
        simulation = SocialSimulation.restore(far);
        var before = simulation.state().residents().getFirst().careObservations();
        assertEquals(SocialInteraction.Outcome.ACCEPTED, simulation.interact(new SocialInteraction.Proposal(
                simulation.state().nextInteractionId(), 2, 1, new Inventory(1, 1), Inventory.EMPTY)));
        assertEquals(before, simulation.state().residents().getFirst().careObservations());
        boolean revisited = false;
        for (int i = 0; i < 14; i++) {
            simulation.tick();
            var state = simulation.state();
            var parent = state.residents().getFirst();
            if (parent.careObservations().getFirst().observedAt() > before.getFirst().observedAt()) {
                assertFalse(state.events().stream().anyMatch(e -> e.kind() == PersonalMemory.Kind.GIFT
                        && e.actor() == 0 && e.target() == 1));
                assertNotEquals(DecisionTrace.Action.OFFER_CARE, parent.decisionTrace().entries().getLast().action());
                revisited = true;
                break;
            }
        }
        assertTrue(revisited);
    }

    @Test
    void missingOrDeadDependentIsDiscoveredLocallyInsteadOfRedirectingToHiddenState() {
        SocialSimulation observed = family(true, false, .6);
        observed.tick();
        SocialState far = moveParent(observed.state(), new Position(5, 1));
        Resident child = far.residents().get(1);
        SocialSimulation moved = SocialSimulation.restore(replace(far, 1,
                person(child, new Position(15, 15), child.hunger(), child.thirst(), child.health(), child.biology())));
        SocialSimulation dead = SocialSimulation.restore(replace(far, 1,
                person(child, child.position(), 1, 1, .004, child.biology())));
        dead.tick(); // The child's own needs cause a real recorded death, outside the parent's view.
        assertFalse(dead.state().residents().get(1).alive());
        assertTrue(dead.state().residents().getFirst().careObservations().getFirst().alive());
        for (int i = 0; i < 14; i++) { moved.tick(); dead.tick(); }
        assertTrue(moved.state().residents().getFirst().careObservations().isEmpty());
        assertTrue(moved.state().residents().getFirst().position().distance(new Position(15, 15)) > 1);
        assertFalse(dead.state().residents().getFirst().careObservations().getFirst().alive());
        assertFalse(dead.state().events().stream().anyMatch(e -> e.kind() == PersonalMemory.Kind.GIFT && e.target() == 1));
    }

    @Test
    void boundedEvidenceSurvivesExactInMemoryReplayWithoutRequiringSocialEpisodicMemory() {
        SocialSimulation original = family(true, false, .6);
        original.tick();
        SocialState checkpoint = moveParent(original.state(), new Position(10, 1));
        original = SocialSimulation.restore(checkpoint);
        SocialSimulation resumed = SocialSimulation.restore(checkpoint);
        original.advance(80); resumed.advance(80);
        assertEquals(original.state(), resumed.state());
        assertThrows(UnsupportedOperationException.class, () -> checkpoint.residents().getFirst().careObservations().clear());
        // Configure the ablation at initialization; even an empty reflected belief has a timestamp.
        SocialSimulation ablated = family(true, false, .6, false);
        ablated.advance(30);
        assertFalse(ablated.state().residents().getFirst().careObservations().isEmpty());
        assertTrue(ablated.state().residents().stream().allMatch(r -> r.memory().entries().isEmpty()));
    }

    private static SocialSimulation family(boolean nearby, boolean helper, double childNeed) {
        return family(nearby, helper, childNeed, true);
    }

    private static SocialSimulation family(boolean nearby, boolean helper, double childNeed, boolean memoryEnabled) {
        List<Resident> people = new ArrayList<>();
        for (int id = 0; id < (helper ? 3 : 2); id++) {
            boolean child = id == 1;
            BiologicalProfile profile = BiologicalProfile.seededAdult(42, id);
            if (child) profile = new BiologicalProfile(100, profile.sexDevelopment(), profile.reproductiveCapabilities(),
                    profile.sexualOrientation(), profile.reproductiveHealth(), profile.genotype());
            Position position = child && !nearby ? new Position(15, 15) : new Position(1, child ? 1 : 0);
            people.add(new Resident(id, position, child ? childNeed : .2, child ? childNeed : .2,
                    child ? .1 : .9, 1, child ? Inventory.EMPTY : new Inventory(4, 4),
                    PersonalMemory.empty(id), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                    ReflectionSystem.empty(), List.of(), 100, "FIXTURE", profile, AutonomySystem.Context.neutral(),
                    AutonomySystem.Decision.none()));
        }
        int held = helper ? 8 : 4;
        SocialSimulation result = SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 0, 42,
                held + 1, 1, Condition.ABUNDANT, memoryEnabled, people,
                List.of(new Patch(0, Resource.FOOD, new Position(14, 14), 100 - held),
                        new Patch(1, Resource.WATER, new Position(14, 15), 100 - held)),
                new Ledger(100, 100, held, held, 0, 0), new Metrics(0, held, 0, 0, 0, 0, 0, 0, 0), List.of()));
        result.configureLifecycle(new LifecycleState.Config(1000, 2, 1200));
        var free = new FamilyFormation.Consent(true, true, true, false, true);
        assertEquals(LifecycleState.Submission.ADOPTED, result.submitFamily(new LifecycleState.Proposal(1,
                FamilyFormation.Route.ADOPTION, List.of(0), -1, -1, -1, 1,
                List.of(new LifecycleState.Agreement(0, free)))));
        return result;
    }

    private static Resident person(Resident r, Position position, double hunger, double thirst,
                                   double health, BiologicalProfile biology) {
        return new Resident(r.id(), position, hunger, thirst, r.fatigue(), health, r.inventory(), r.memory(),
                r.knowledge(), r.relationships(), r.beliefs(), r.reflection(), r.knownPatches(), r.nextSocialTick(),
                r.lastAction(), biology, r.autonomy(), r.lastDecision(), r.decisionTrace(), r.careObservations());
    }
    private static SocialState moveParent(SocialState state, Position position) {
        Resident r = state.residents().getFirst();
        return replace(state, 0, person(r, position, r.hunger(), r.thirst(), r.health(), r.biology()));
    }
    private static SocialState replace(SocialState s, int id, Resident resident) {
        List<Resident> people = new ArrayList<>(s.residents());
        people.set(id, resident);
        return new SocialState(s.schemaVersion(), s.seed(), s.tick(), s.randomState(), s.nextEventId(),
                s.nextInteractionId(), s.condition(), s.memoryEnabled(), people, s.patches(), s.ledger(),
                s.metrics(), s.events(), s.lifecycle(), s.dynamics(), s.foragingPolicy());
    }
}
