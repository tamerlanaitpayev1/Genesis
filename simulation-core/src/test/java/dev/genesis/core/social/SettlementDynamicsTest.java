package dev.genesis.core.social;

import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.GeneticsEngine;
import dev.genesis.core.biology.Genotype;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.biology.ReproductiveHealth;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementDynamicsTest {
    private static BiologicalProfile adult(boolean ova) {
        return new BiologicalProfile(300, ova ? BiologicalProfile.SexDevelopment.FEMALE : BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(ova, !ova, ova), BiologicalProfile.SexualOrientation.UNSPECIFIED,
                ReproductiveHealth.unaffected(), GeneticsEngine.seeded(ova ? 123 : 456,
                ova ? Genotype.Chromosomes.XX : Genotype.Chromosomes.XY));
    }

    private static Resident resident(int id, Position position, double fatigue, Inventory stock, BiologicalProfile biology) {
        return new Resident(id, position, 0.2, 0.2, fatigue, 1, stock, PersonalMemory.empty(id), KnowledgeBase.empty(),
                RelationshipGraph.empty(), BeliefSystem.empty(), ReflectionSystem.empty(), List.of(), 100, "FIXTURE",
                biology, AutonomySystem.Context.neutral(), AutonomySystem.Decision.none());
    }

    private static SocialSimulation nearbyAdults(boolean distant) {
        var residents = List.of(resident(0, new Position(7, 7), 0.9, new Inventory(4, 4), adult(true)),
                resident(1, distant ? new Position(15, 15) : new Position(7, 8), 0.9, new Inventory(4, 4), adult(false)));
        return SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 0, 42, 9, 1,
                Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(7, 7), 160),
                        new Patch(1, Resource.WATER, new Position(7, 8), 160)),
                new Ledger(168, 168, 8, 8, 0, 0), new Metrics(0, 8, 0, 0, 0, 0, 0, 0, 0), List.of()));
    }

    private static SettlementDynamics.Config frequentFamilyChecks() {
        return new SettlementDynamics.Config(SettlementDynamics.Regime.NORMAL, true, 20, 160, 80, 1, 60);
    }

    private static void assertBalance(SocialState state) {
        long food = state.residents().stream().mapToLong(resident -> resident.inventory().food()).sum()
                + state.patches().stream().filter(patch -> patch.resource() == Resource.FOOD).mapToLong(Patch::remaining).sum()
                + state.ledger().foodConsumed();
        long water = state.residents().stream().mapToLong(resident -> resident.inventory().water()).sum()
                + state.patches().stream().filter(patch -> patch.resource() == Resource.WATER).mapToLong(Patch::remaining).sum()
                + state.ledger().waterConsumed();
        assertEquals(state.ledger().initialFood() + state.dynamics().foodGenerated() - state.dynamics().foodLost(), food);
        assertEquals(state.ledger().initialWater() + state.dynamics().waterGenerated() - state.dynamics().waterLost(), water);
    }

    @Test
    void renewalStartsAtExplicitPhaseAndReplaysAcrossAMidCycleSnapshot() {
        SocialSimulation simulation = SocialSimulation.create(8, 10);
        simulation.advance(7);
        assertEquals(SettlementDynamics.disabled(), simulation.state().dynamics());
        simulation.configureDynamics(SettlementDynamics.Config.normal(false));
        simulation.advance(19);
        assertEquals(0, simulation.state().dynamics().renewalCycles());
        SocialSimulation resumed = SocialSimulation.restore(simulation.state());
        simulation.advance(101); resumed.advance(101);
        assertEquals(simulation.state(), resumed.state());
        assertEquals(6, resumed.state().dynamics().renewalCycles());
        assertTrue(resumed.state().dynamics().foodGenerated() > 0);
        assertTrue(resumed.state().dynamics().waterGenerated() > 0);
        assertBalance(resumed.state());
        assertThrows(IllegalArgumentException.class, () -> simulation.configureDynamics(SettlementDynamics.Config.drought(false)));
    }

    @Test
    void droughtLossesAndLowerInputsRemainInTheSameConservedResourceLedger() {
        SocialSimulation normal = SocialSimulation.create(3, 10);
        SocialSimulation drought = SocialSimulation.create(3, 10);
        normal.configureDynamics(SettlementDynamics.Config.normal(false));
        drought.configureDynamics(SettlementDynamics.Config.drought(false));
        normal.advance(1000); drought.advance(1000);
        assertEquals(0, normal.state().dynamics().waterLost());
        assertEquals(0, normal.state().dynamics().foodLost());
        assertTrue(drought.state().dynamics().waterLost() > 0);
        assertTrue(drought.state().dynamics().foodLost() > 0);
        assertTrue(normal.state().dynamics().foodGenerated() > drought.state().dynamics().foodGenerated());
        assertTrue(normal.state().dynamics().waterGenerated() > drought.state().dynamics().waterGenerated());
        assertBalance(normal.state()); assertBalance(drought.state());
    }

    @Test
    void knownEmptyResourceIsRevisitedWithoutGivingRemoteLiveKnowledge() {
        var source = resident(0, new Position(0, 0), 0.1, new Inventory(3, 0), adult(true));
        Resident thirsty = new Resident(0, source.position(), 0.2, 0.7, source.fatigue(), source.health(), source.inventory(),
                source.memory(), source.knowledge(), source.relationships(), source.beliefs(), source.reflection(),
                List.of(new KnownPatch(0, Resource.WATER, new Position(6, 0), 0, 0)), 100, "FIXTURE",
                source.biology(), source.autonomy(), source.lastDecision());
        var config = new SettlementDynamics.Config(SettlementDynamics.Regime.NORMAL, false, 20, 3, 80, 40, 60);
        var dynamics = new SettlementDynamics(config, 0, 5, 0, 3, 0, 0, 0, 0, 0, List.of(), List.of(), List.of());
        SocialSimulation simulation = SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 100, 42, 3, 1,
                Condition.ABUNDANT, true, List.of(thirsty), List.of(new Patch(0, Resource.WATER, new Position(6, 0), 3)),
                new Ledger(3, 0, 3, 0, 0, 0), new Metrics(0, 2, 0, 0, 0, 0, 0, 0, 0), List.of(),
                LifecycleState.disabled(), dynamics));
        simulation.tick();
        assertEquals(new Position(1, 0), simulation.state().residents().getFirst().position());
        assertEquals("RECHECKING_RESOURCE_PATCH", simulation.state().residents().getFirst().lastAction());
        assertEquals(0, simulation.state().residents().getFirst().knownPatches().getFirst().lastAmount());
        simulation.advance(10);
        assertTrue(simulation.state().ledger().waterHarvested() > 0);
        assertTrue(simulation.state().ledger().waterConsumed() > 0);
        assertBalance(simulation.state());
    }

    @Test
    void independentNearbyChoicesCanCreateARealFamilyWithoutSubmittingAPlanFromTheTest() {
        SocialSimulation simulation = nearbyAdults(false);
        simulation.configureLifecycle(new LifecycleState.Config(20, 2, 1200));
        simulation.configureDynamics(frequentFamilyChecks());
        simulation.advance(3);
        SocialState agreed = simulation.state();
        assertEquals(1, agreed.dynamics().autonomousPlans());
        assertEquals(List.of(1L), agreed.dynamics().autonomousPlanIds());
        assertEquals(LifecycleState.Status.PENDING, agreed.lifecycle().plans().getFirst().status());
        assertEquals(2, agreed.lifecycle().plans().getFirst().proposal().agreements().size());
        assertTrue(agreed.dynamics().decisions().stream().filter(decision -> decision.proposalId() == 1)
                .allMatch(SettlementDynamics.Decision::willing));
        assertTrue(agreed.dynamics().encounters().getFirst().meetings() >= 3);
        SocialSimulation restored = SocialSimulation.restore(agreed);
        simulation.advance(397); restored.advance(397);
        assertEquals(simulation.state(), restored.state());
        SocialState result = simulation.state();
        assertEquals(3, result.residents().size());
        assertTrue(result.residents().get(2).alive());
        assertFalse(result.residents().get(2).biology().isAdult());
        assertTrue(result.metrics().gifts() > 0);
        assertFalse(result.events().stream().anyMatch(event -> event.actor() == 2 && event.kind() == PersonalMemory.Kind.GATHER));
        assertEquals(1, result.lifecycle().plans().size());
        assertTrue(result.dynamics().decisions().size() <= SettlementDynamics.MAX_DECISIONS);
        assertBalance(result);
    }

    @Test
    void autonomousConsentIsWithdrawnBeforeDueBirthAndImmediatelyAfterNewPerceivedPressure() {
        SocialSimulation simulation = nearbyAdults(false);
        simulation.configureLifecycle(new LifecycleState.Config(20, 2, 1200));
        simulation.configureDynamics(frequentFamilyChecks());
        simulation.advance(39);
        SocialState pending = simulation.state();
        assertEquals(LifecycleState.Status.PENDING, pending.lifecycle().plans().getFirst().status());

        // A restored intervention just before the due boundary must not be hidden by this tick's meal.
        Resident source = pending.residents().getFirst();
        var hungryResidents = new ArrayList<>(pending.residents());
        hungryResidents.set(0, new Resident(source.id(), source.position(), 0.9, source.thirst(), source.fatigue(),
                source.health(), source.inventory(), source.memory(), source.knowledge(), source.relationships(),
                source.beliefs(), source.reflection(), source.knownPatches(), source.nextSocialTick(), source.lastAction(),
                source.biology(), source.autonomy(), source.lastDecision()));
        SocialSimulation hungry = SocialSimulation.restore(withResidents(pending, hungryResidents));
        hungry.tick();
        SocialState withdrawn = hungry.state();
        assertEquals(2, withdrawn.residents().size());
        assertEquals(LifecycleState.Status.REVOKED, withdrawn.lifecycle().plans().getFirst().status());
        assertEquals(LifecycleState.Resolution.WITHDRAWN, withdrawn.lifecycle().plans().getFirst().resolution());
        assertEquals(2, withdrawn.lifecycle().plans().getFirst().resolvedMonth());
        assertTrue(withdrawn.dynamics().decisions().stream().anyMatch(decision -> decision.proposalId() == 1
                && decision.tick() == 40 && decision.reason() == SettlementDynamics.Reason.WITHDREW));
        assertBalance(withdrawn);

        // Perceived pressure remains relevant even when its source is no longer alive.
        var pressuredResidents = new ArrayList<>(pending.residents());
        pressuredResidents.add(new Resident(2, new Position(7, 7), 0.2, 0.2, 0.1, 0, Inventory.EMPTY,
                PersonalMemory.empty(2), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                ReflectionSystem.empty(), List.of(), 0, "DEAD"));
        SocialSimulation pressured = SocialSimulation.restore(withResidents(pending, pressuredResidents));
        pressured.configureAutonomy(0, new AutonomySystem.Context(2, 0.5, 0.5, 0.9, 0.9, 0, 0.5, 0.5));
        assertEquals(LifecycleState.Status.REVOKED, pressured.state().lifecycle().plans().getFirst().status());
        assertEquals(1, pressured.state().lifecycle().plans().getFirst().resolvedMonth());
        pressured.tick();
        assertEquals(3, pressured.state().residents().size());
        assertTrue(pressured.state().lifecycle().families().isEmpty());
        assertBalance(pressured.state());
    }

    private static SocialState withResidents(SocialState source, List<Resident> residents) {
        return new SocialState(source.schemaVersion(), source.seed(), source.tick(), source.randomState(),
                source.nextEventId(), source.nextInteractionId(), source.condition(), source.memoryEnabled(), residents,
                source.patches(), source.ledger(), source.metrics(), source.events(), source.lifecycle(), source.dynamics(),
                source.foragingPolicy());
    }

    @Test
    void pressureAndLackOfDirectContactCannotBeReplacedByGlobalPairMatching() {
        SocialSimulation pressured = nearbyAdults(false);
        pressured.configureLifecycle(new LifecycleState.Config(20, 2, 1200));
        pressured.configureAutonomy(0, new AutonomySystem.Context(1, 0.5, 0.5, 0.9, 0.9, 0, 0.5, 0.5));
        pressured.configureDynamics(frequentFamilyChecks());
        pressured.advance(4);
        assertEquals(0, pressured.state().dynamics().autonomousPlans());
        assertTrue(pressured.state().dynamics().decisions().stream()
                .anyMatch(decision -> decision.actorId() == 0 && decision.reason() == SettlementDynamics.Reason.PRESSURE));
        assertTrue(pressured.state().dynamics().decisions().stream()
                .anyMatch(decision -> decision.actorId() == 1 && decision.willing()));
        pressured.advance(200);
        assertTrue(pressured.state().lifecycle().plans().isEmpty());
        assertEquals(1, pressured.state().lifecycle().nextPlanId());

        SocialSimulation distant = nearbyAdults(true);
        distant.configureLifecycle(new LifecycleState.Config(20, 2, 1200));
        distant.configureDynamics(frequentFamilyChecks());
        distant.advance(3);
        assertTrue(distant.state().dynamics().encounters().isEmpty());
        assertTrue(distant.state().lifecycle().plans().isEmpty());
        SocialSimulation noClock = nearbyAdults(false);
        SocialState before = noClock.state();
        assertThrows(IllegalArgumentException.class, () -> noClock.configureDynamics(frequentFamilyChecks()));
        assertEquals(before, noClock.state());
    }

    @Test
    void normalRenewalSupportsTenResidentsBeyondTheirInitialFiniteFoodSupply() {
        SocialSimulation simulation = SocialSimulation.create(4, 10);
        simulation.configureDynamics(SettlementDynamics.Config.normal(false));
        for (int batch = 0; batch < 10; batch++) {
            simulation.advance(1000);
            assertBalance(simulation.state());
        }
        SocialState result = simulation.state();
        assertEquals(10, result.residents().stream().filter(Resident::alive).count());
        assertTrue(result.ledger().foodHarvested() > result.ledger().initialFood());
        assertTrue(result.ledger().waterHarvested() > result.ledger().initialWater());
        assertTrue(result.dynamics().foodGenerated() > 0);
        assertTrue(result.dynamics().waterGenerated() > 0);
    }
}
