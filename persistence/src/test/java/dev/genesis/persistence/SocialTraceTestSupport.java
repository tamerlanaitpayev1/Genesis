package dev.genesis.persistence;

import dev.genesis.core.social.SocialState;

/** Legacy fixtures predate observer traces; all actual simulation fields must still agree. */
final class SocialTraceTestSupport {
    private SocialTraceTestSupport() { }
    static SocialState withoutTrace(SocialState state) {
        var residents = state.residents().stream().map(r -> new SocialState.Resident(r.id(), r.position(),
                r.hunger(), r.thirst(), r.fatigue(), r.health(), r.inventory(), r.memory(), r.knowledge(),
                r.relationships(), r.beliefs(), r.reflection(), r.knownPatches(), r.nextSocialTick(),
                r.lastAction(), r.biology(), r.autonomy(), r.lastDecision(),
                dev.genesis.core.social.DecisionTrace.empty(), r.careObservations())).toList();
        return new SocialState(state.schemaVersion(), state.seed(), state.tick(), state.randomState(),
                state.nextEventId(), state.nextInteractionId(), state.condition(), state.memoryEnabled(),
                residents, state.patches(), state.ledger(), state.metrics(), state.events(), state.lifecycle(), state.dynamics(),
                state.foragingPolicy());
    }
}
