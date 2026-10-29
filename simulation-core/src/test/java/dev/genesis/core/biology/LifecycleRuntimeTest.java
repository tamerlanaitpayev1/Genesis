package dev.genesis.core.biology;

import dev.genesis.core.social.*;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class LifecycleRuntimeTest {
    private static final FamilyFormation.Consent FREE = new FamilyFormation.Consent(true, true, true, false, true);

    private static BiologicalProfile parent(boolean ova) {
        return new BiologicalProfile(300, ova ? BiologicalProfile.SexDevelopment.FEMALE : BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(ova, !ova, ova), BiologicalProfile.SexualOrientation.UNSPECIFIED,
                ReproductiveHealth.unaffected(), GeneticsEngine.seeded(ova ? 123 : 456,
                ova ? Genotype.Chromosomes.XX : Genotype.Chromosomes.XY));
    }

    private static BiologicalProfile withAge(BiologicalProfile profile, int age) {
        return new BiologicalProfile(age, profile.sexDevelopment(), profile.reproductiveCapabilities(),
                profile.sexualOrientation(), profile.reproductiveHealth(), profile.genotype());
    }

    private static SocialSimulation fixture(long seed, List<BiologicalProfile> profiles, boolean distantChild) {
        List<Resident> residents = new ArrayList<>();
        long food = 0, water = 0;
        for (int id = 0; id < profiles.size(); id++) {
            boolean child = profiles.get(id).ageKnown() && !profiles.get(id).isAdult();
            Inventory inventory = child ? Inventory.EMPTY : new Inventory(4, 4);
            food += inventory.food(); water += inventory.water();
            Position position = distantChild ? child ? new Position(15, 15) : new Position(0, id % 2)
                    : new Position(7, 7 + id % 2);
            residents.add(new Resident(id, position, 0.2, 0.2, 0.1, 1, inventory,
                    PersonalMemory.empty(id), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                    ReflectionSystem.empty(), List.of(), 100, "FIXTURE", profiles.get(id),
                    AutonomySystem.Context.neutral(), AutonomySystem.Decision.none()));
        }
        long gathers = (food + water + 1) / 2;
        return SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, seed, 0, seed,
                gathers + 1, 1, Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, distantChild ? new Position(0, 0) : new Position(7, 7), (int) (1000 - food)),
                        new Patch(1, Resource.WATER, distantChild ? new Position(0, 1) : new Position(7, 8), (int) (1000 - water))),
                new Ledger(1000, 1000, food, water, 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of()));
    }

    private static SocialSimulation parents() { return fixture(42, List.of(parent(true), parent(false)), false); }

    private static LifecycleState.Proposal birth(long id, List<Integer> caregivers, int ova, int sperm, int gestation) {
        List<Integer> participants = new ArrayList<>(caregivers);
        for (int participant : List.of(ova, sperm, gestation)) if (!participants.contains(participant)) participants.add(participant);
        return new LifecycleState.Proposal(id, FamilyFormation.Route.BIOLOGICAL, caregivers,
                ova, sperm, gestation, -1, participants.stream().map(value -> new LifecycleState.Agreement(value, FREE)).toList());
    }

    private static LifecycleState.Proposal adoption(long id, List<Integer> caregivers, int child) {
        return new LifecycleState.Proposal(id, FamilyFormation.Route.ADOPTION, caregivers, -1, -1, -1, child,
                caregivers.stream().map(value -> new LifecycleState.Agreement(value, FREE)).toList());
    }

    @Test
    void clockIsOptInStartsNowAndLeavesUnknownAgesUnknown() {
        SocialSimulation simulation = fixture(42, List.of(parent(true), BiologicalProfile.unspecified()), false);
        simulation.advance(17);
        assertEquals(300, simulation.state().residents().get(0).biology().ageMonths());
        assertEquals(LifecycleState.disabled(), simulation.state().lifecycle());
        simulation.configureLifecycle(new LifecycleState.Config(5, 2, 1200));
        simulation.advance(4);
        assertEquals(300, simulation.state().residents().get(0).biology().ageMonths());
        SocialSimulation resumed = SocialSimulation.restore(simulation.state());
        simulation.tick(); resumed.tick();
        assertEquals(simulation.state(), resumed.state());
        assertEquals(301, resumed.state().residents().get(0).biology().ageMonths());
        assertEquals(-1, resumed.state().residents().get(1).biology().ageMonths());
        assertEquals(1, resumed.state().lifecycle().month());
        assertThrows(IllegalArgumentException.class, () -> simulation.configureLifecycle(new LifecycleState.Config(2, 1, 1200)));
    }

    @Test
    void actualBirthAppendsANewIdentityWithInheritedMarkersButNoInheritedMemories() {
        SocialSimulation simulation = parents();
        simulation.interact(new SocialInteraction.Proposal(1, 0, 1, new Inventory(1, 0), Inventory.EMPTY));
        simulation.configureLifecycle(new LifecycleState.Config(2, 2, 1200));
        LifecycleState.Proposal proposal = birth(1, List.of(0, 1), 0, 1, 0);
        assertEquals(LifecycleState.Submission.QUEUED, simulation.submitFamily(proposal));
        simulation.advance(3);
        assertEquals(2, simulation.state().residents().size());
        SocialSimulation resumed = SocialSimulation.restore(simulation.state());
        simulation.tick(); resumed.tick();
        assertEquals(simulation.state(), resumed.state());
        Resident child = resumed.state().residents().get(2);
        assertEquals(0, child.biology().ageMonths());
        assertEquals(Inventory.EMPTY, child.inventory());
        assertEquals(BiologicalProfile.SexualOrientation.UNSPECIFIED, child.biology().sexualOrientation());
        assertEquals(BiologicalProfile.ReproductiveCapabilities.unspecified(), child.biology().reproductiveCapabilities());
        assertEquals(GeneticsEngine.inherit(parent(true).genotype(), parent(false).genotype(),
                LifecycleState.offspringSeed(42, 1)), child.biology().genotype());
        assertTrue(child.memory().entries().stream().allMatch(entry -> entry.event().tick() >= 4));
        assertTrue(child.memory().entries().stream().noneMatch(entry -> entry.event().tick() == 0));
        SocialState committed = resumed.state();
        assertEquals(LifecycleState.Submission.DUPLICATE, resumed.submitFamily(proposal));
        assertEquals(committed, resumed.state());
        assertEquals(LifecycleState.Status.BORN, committed.lifecycle().plans().getFirst().status());
        assertEquals(List.of(0, 1), committed.lifecycle().families().getFirst().geneticContributorIds());
    }

    @Test
    void withdrawalIsTerminalAcrossRestoreAndCannotRestartTheSamePlan() {
        SocialSimulation simulation = parents();
        simulation.configureLifecycle(new LifecycleState.Config(2, 2, 1200));
        LifecycleState.Proposal proposal = birth(1, List.of(0, 1), 0, 1, 0);
        assertEquals(LifecycleState.Submission.QUEUED, simulation.submitFamily(proposal));
        assertFalse(simulation.revokeFamily(1, 20));
        assertTrue(simulation.revokeFamily(1, 1));
        assertFalse(simulation.revokeFamily(1, 1));
        SocialSimulation restored = SocialSimulation.restore(simulation.state());
        assertEquals(LifecycleState.Submission.DUPLICATE, restored.submitFamily(proposal));
        restored.advance(10);
        assertEquals(2, restored.state().residents().size());
        assertEquals(LifecycleState.Status.REVOKED, restored.state().lifecycle().plans().getFirst().status());
        assertEquals(LifecycleState.Resolution.WITHDRAWN, restored.state().lifecycle().plans().getFirst().resolution());
    }

    @Test
    void changedPressureCancelsPendingFamilyEvenWhenEarlierAgreementWasFree() {
        SocialSimulation simulation = parents();
        simulation.configureLifecycle(new LifecycleState.Config(10, 2, 1200));
        LifecycleState.Proposal proposal = birth(1, List.of(0, 1), 0, 1, 0);
        simulation.submitFamily(proposal);
        simulation.configureAutonomy(0, new AutonomySystem.Context(1, 0.5, 0.5, 0.9, 0.9, 0, 0.5, 0.5));
        assertEquals(LifecycleState.Status.CANCELLED, simulation.state().lifecycle().plans().getFirst().status());
        assertEquals(LifecycleState.Resolution.PRESSURE, simulation.state().lifecycle().plans().getFirst().resolution());
        simulation.configureAutonomy(0, AutonomySystem.Context.neutral());
        simulation.advance(25);
        assertEquals(2, simulation.state().residents().size());
        assertEquals(LifecycleState.Submission.DUPLICATE, simulation.submitFamily(proposal));
    }

    @Test
    void requiredCareReservesAreRecheckedAtDueMonthWithoutCreatingFood() {
        SocialSimulation simulation = fixture(42, List.of(parent(true), parent(false), parent(false)), false);
        simulation.configureLifecycle(new LifecycleState.Config(1, 1, 1200));
        assertEquals(LifecycleState.Submission.QUEUED, simulation.submitFamily(birth(1, List.of(0), 0, 1, 0)));
        assertEquals(SocialInteraction.Outcome.ACCEPTED, simulation.interact(new SocialInteraction.Proposal(
                1, 0, 2, new Inventory(4, 4), Inventory.EMPTY)));
        simulation.tick();
        assertEquals(3, simulation.state().residents().size());
        assertEquals(LifecycleState.Resolution.RESOURCES, simulation.state().lifecycle().plans().getFirst().resolution());
        assertEquals(1000, simulation.state().ledger().initialFood());
        SocialSimulation.restore(simulation.state());
    }

    @Test
    void configuredAgeLimitRetainsEstateResourcesAndCancelsAnUnresolvedBirth() {
        SocialSimulation simulation = parents();
        SocialState initial = simulation.state();
        simulation.configureLifecycle(new LifecycleState.Config(1, 2, 301));
        simulation.submitFamily(birth(1, List.of(0, 1), 0, 1, 0));
        simulation.tick();
        SocialState result = simulation.state();
        assertEquals(2, result.residents().size());
        assertTrue(result.residents().stream().noneMatch(Resident::alive));
        assertEquals(2, result.lifecycle().deaths().size());
        assertTrue(result.lifecycle().deaths().stream().allMatch(death -> death.cause() == LifecycleState.Cause.AGE_LIMIT));
        assertEquals(LifecycleState.Resolution.NOT_ALIVE, result.lifecycle().plans().getFirst().resolution());
        for (int id = 0; id < 2; id++) assertEquals(initial.residents().get(id).inventory(), result.residents().get(id).inventory());
        assertEquals(initial.ledger(), result.ledger());
        simulation.advance(5);
        assertEquals(2, simulation.state().lifecycle().deaths().size());
        assertEquals(301, simulation.state().residents().get(0).biology().ageMonths());
    }

    @Test
    void adoptionChangesCareOnlyAndCaregiverWalksRealSuppliesToDependent() {
        BiologicalProfile childProfile = withAge(BiologicalProfile.seededAdult(8, 2), 100);
        SocialSimulation simulation = fixture(42, List.of(parent(true), parent(false), childProfile), false);
        simulation.configureLifecycle(new LifecycleState.Config(1000, 2, 1200));
        assertEquals(LifecycleState.Submission.ADOPTED, simulation.submitFamily(adoption(1, List.of(0, 1), 2)));
        assertEquals(childProfile.genotype(), simulation.state().residents().get(2).biology().genotype());
        assertEquals(3, simulation.state().residents().size());
        assertTrue(simulation.state().lifecycle().families().getFirst().geneticContributorIds().isEmpty());
        simulation.tick(); // Establish actual local observations before moving caregivers away.
        SocialState seen = simulation.state();
        assertTrue(seen.residents().stream().filter(r -> r.id() < 2).allMatch(r -> !r.careObservations().isEmpty()));
        List<Resident> moved = new ArrayList<>(seen.residents());
        for (int id = 0; id < 2; id++) {
            Resident r = moved.get(id);
            moved.set(id, new Resident(r.id(), new Position(2, 7 + id), r.hunger(), r.thirst(), r.fatigue(), r.health(),
                    r.inventory(), r.memory(), r.knowledge(), r.relationships(), r.beliefs(), r.reflection(), r.knownPatches(),
                    r.nextSocialTick(), r.lastAction(), r.biology(), r.autonomy(), r.lastDecision(), r.decisionTrace(), r.careObservations()));
        }
        simulation = SocialSimulation.restore(new SocialState(seen.schemaVersion(), seen.seed(), seen.tick(), seen.randomState(),
                seen.nextEventId(), seen.nextInteractionId(), seen.condition(), seen.memoryEnabled(), moved, seen.patches(),
                seen.ledger(), seen.metrics(), seen.events(), seen.lifecycle(), seen.dynamics(), seen.foragingPolicy()));
        boolean returned = false, delivered = false, consumed = false;
        for (int i = 0; i < 180; i++) {
            simulation.tick();
            SocialState state = simulation.state();
            returned |= state.residents().stream().anyMatch(resident -> resident.lastAction().equals("RETURNING_TO_DEPENDENT")
                    || resident.lastAction().equals("RECHECKING_DEPENDENT"));
            delivered |= state.events().stream().anyMatch(event -> event.kind() == PersonalMemory.Kind.GIFT && event.target() == 2);
            consumed |= state.events().stream().anyMatch(event -> event.kind() == PersonalMemory.Kind.CONSUME && event.actor() == 2);
            assertFalse(state.events().stream().anyMatch(event -> event.kind() == PersonalMemory.Kind.GATHER && event.actor() == 2));
        }
        assertTrue(returned, "Caregiver must travel rather than teleport inventory");
        assertTrue(delivered, "Care is an actual inventory transfer");
        assertTrue(consumed, "Child consumes real received inventory");
        assertEquals(new Position(7, 7), simulation.state().residents().get(2).position());
        assertTrue(simulation.state().residents().get(2).alive());
        assertEquals(childProfile.genotype(), simulation.state().residents().get(2).biology().genotype());
        SocialSimulation.restore(simulation.state());
    }

    @Test
    void dependentCannotInitiateBarterOrHaveGoodsRequestedButCanReceiveCare() {
        var child = withAge(BiologicalProfile.seededAdult(8, 1), 100);
        SocialSimulation simulation = fixture(42, List.of(parent(true), child), false);
        assertEquals(SocialInteraction.Outcome.INVALID, simulation.interact(new SocialInteraction.Proposal(
                1, 1, 0, Inventory.EMPTY, new Inventory(1, 0))));
        assertEquals(SocialInteraction.Outcome.ACCEPTED, simulation.interact(new SocialInteraction.Proposal(
                2, 0, 1, new Inventory(1, 0), Inventory.EMPTY)));
        assertEquals(SocialInteraction.Outcome.INVALID, simulation.interact(new SocialInteraction.Proposal(
                3, 0, 1, Inventory.EMPTY, new Inventory(1, 0))));
        long eventId = simulation.state().events().getLast().id();
        assertFalse(simulation.relay(1, 0, eventId));
        assertEquals(new Inventory(1, 0), simulation.state().residents().get(1).inventory());
    }

    @Test
    void bornChildMaturesAtCalendarBoundaryWithoutChangingGenotypeOrInheritingOrientation() {
        SocialSimulation simulation = parents();
        simulation.configureLifecycle(new LifecycleState.Config(1, 1, 1200));
        simulation.submitFamily(birth(1, List.of(0, 1), 0, 1, 0));
        simulation.tick();
        Genotype genotype = simulation.state().residents().get(2).biology().genotype();
        simulation.advance(215);
        assertFalse(simulation.state().residents().get(2).biology().isAdult());
        assertEquals(BiologicalProfile.ReproductiveCapabilities.unspecified(),
                simulation.state().residents().get(2).biology().reproductiveCapabilities());
        simulation.tick();
        BiologicalProfile grown = simulation.state().residents().get(2).biology();
        assertTrue(simulation.state().residents().get(2).alive());
        assertEquals(216, grown.ageMonths());
        assertEquals(BiologicalProfile.seededAdult(42, 2).reproductiveCapabilities(), grown.reproductiveCapabilities());
        assertEquals(genotype, grown.genotype());
        assertEquals(BiologicalProfile.SexualOrientation.UNSPECIFIED, grown.sexualOrientation());
    }

    @Test
    void registeredPopulationCapacityRejectsBirthWithoutReusingResidentIds() {
        List<BiologicalProfile> profiles = new ArrayList<>();
        for (int id = 0; id < 32; id++) profiles.add(parent(id % 2 == 0));
        SocialSimulation simulation = fixture(42, profiles, false);
        simulation.configureLifecycle(new LifecycleState.Config(1, 1, 1200));
        assertEquals(LifecycleState.Submission.REJECTED, simulation.submitFamily(birth(1, List.of(0, 1), 0, 1, 0)));
        assertEquals(LifecycleState.Resolution.CAPACITY, simulation.state().lifecycle().plans().getFirst().resolution());
        assertEquals(32, simulation.state().residents().size());
        assertEquals(LifecycleState.Submission.DUPLICATE, simulation.submitFamily(birth(1, List.of(0, 1), 0, 1, 0)));
        assertEquals(31, simulation.state().residents().getLast().id());
    }

    @Test
    void existingLivingCaregiversCannotBeOverwrittenByAnAdoptionRequest() {
        SocialSimulation simulation = fixture(42, List.of(parent(true), parent(false), parent(false)), false);
        simulation.configureLifecycle(new LifecycleState.Config(1, 1, 1200));
        simulation.submitFamily(birth(1, List.of(0, 1), 0, 1, 0));
        simulation.tick();
        Genotype before = simulation.state().residents().get(3).biology().genotype();
        assertEquals(LifecycleState.Submission.REJECTED, simulation.submitFamily(adoption(2, List.of(2), 3)));
        assertEquals(LifecycleState.Resolution.CHILD_INELIGIBLE, simulation.state().lifecycle().plans().getLast().resolution());
        assertEquals(List.of(0, 1), simulation.state().lifecycle().families().getFirst().caregiverIds());
        assertEquals(before, simulation.state().residents().get(3).biology().genotype());
    }

    @Test
    void knownAncestorAndDescendantCannotStartAnotherGeneticPlan() {
        long seed = 1;
        for (; seed < 1000; seed++) {
            Genotype child = GeneticsEngine.inherit(parent(true).genotype(), parent(false).genotype(),
                    LifecycleState.offspringSeed(seed, 1));
            boolean ova = BiologicalProfile.seededAdult(seed, 2).reproductiveCapabilities().producesOva();
            if (ova == (child.xLinkedMarker().chromosomes() == Genotype.Chromosomes.XX)) break;
        }
        assertTrue(seed < 1000);
        SocialSimulation simulation = fixture(seed, List.of(parent(true), parent(false)), false);
        simulation.configureLifecycle(new LifecycleState.Config(1, 1, 1200));
        simulation.submitFamily(birth(1, List.of(0, 1), 0, 1, 0));
        simulation.advance(217);
        boolean childOva = simulation.state().residents().get(2).biology().reproductiveCapabilities().producesOva();
        LifecycleState.Proposal forbidden = birth(2, List.of(0, 1, 2), childOva ? 2 : 0,
                childOva ? 1 : 2, childOva ? 2 : 0);
        assertEquals(LifecycleState.Submission.REJECTED, simulation.submitFamily(forbidden));
        assertEquals(LifecycleState.Resolution.CLOSE_KIN, simulation.state().lifecycle().plans().getLast().resolution());
    }
}
