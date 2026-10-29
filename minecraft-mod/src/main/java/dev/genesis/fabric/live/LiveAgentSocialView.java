package dev.genesis.fabric.live;

import dev.genesis.core.agent.AgentPerception;
import dev.genesis.core.agent.WorldAgentProtocol;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.TypeFilter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Factual native sensing only. No other person's needs, inventory, opinion, biography or inferred reaction. */
public final class LiveAgentSocialView {
    public static final int MAX_CANDIDATES = 64;
    public static final double PEOPLE_RANGE = 8, WITNESS_RANGE = 12;

    private LiveAgentSocialView() { }

    /** True means the raw candidate budget was reached, not that every nearby entity was examined. */
    public record PeopleView(List<AgentPerception.SeenPerson> people, boolean candidateLimitReached) {
        public PeopleView {
            people = List.copyOf(people);
            if (people.size() > AgentPerception.MAX_PEOPLE) throw new IllegalArgumentException("Too many visible subjects");
        }
    }

    /** This colony's durable identities; unrelated villagers are native mobs even when they share a display name. */
    public static Map<UUID, String> residentIds(Collection<LiveResident> residents) {
        if (residents == null || residents.size() > LiveSociety.MAX_PEOPLE)
            throw new IllegalArgumentException("Resident identity map exceeds colony bound");
        Map<UUID, String> result = new LinkedHashMap<>();
        for (LiveResident resident : residents) {
            Objects.requireNonNull(resident);
            String id = "resident:" + resident.residentId();
            if (result.size() >= LiveSociety.MAX_PEOPLE || result.putIfAbsent(resident.getUuid(), id) != null)
                throw new IllegalArgumentException("Duplicate or excessive resident body identity");
        }
        return Map.copyOf(result);
    }

    public static PeopleView observe(ServerWorld world, LiveResident observer, Map<UUID, String> residentIds) {
        requireServerThread(world); Objects.requireNonNull(observer); checkIdentities(residentIds);
        if (!present(world, observer) || !observer.isAlive()) return new PeopleView(List.of(), false);
        List<Entity> candidates = new ArrayList<>(MAX_CANDIDATES);
        // Cap the native collection itself, before expensive line-of-sight or any final list limiting.
        world.collectEntitiesByType(TypeFilter.instanceOf(Entity.class), observer.getBoundingBox().expand(PEOPLE_RANGE),
                entity -> entity != observer && !entity.isRemoved(), candidates, MAX_CANDIDATES);
        boolean truncated = candidates.size() == MAX_CANDIDATES;
        candidates.sort(Comparator.<Entity>comparingDouble(observer::squaredDistanceTo).thenComparing(Entity::getUuidAsString));
        List<AgentPerception.SeenPerson> people = new ArrayList<>(AgentPerception.MAX_PEOPLE);
        for (Entity candidate : candidates) {
            if (!(candidate instanceof LivingEntity person) || !person.isAlive()
                    || !canWitness(world, observer, person, PEOPLE_RANGE)) continue;
            people.add(new AgentPerception.SeenPerson(subjectId(person, residentIds),
                    Registries.ENTITY_TYPE.getId(person.getType()).toString(), position(person),
                    person.hurtTime > 0, person.isOnFire()));
            if (people.size() == AgentPerception.MAX_PEOPLE) break;
        }
        return new PeopleView(people, truncated);
    }

    /** Does not require a living subject: native injury/death callbacks may already have set its health to zero. */
    public static boolean canWitness(ServerWorld world, LiveResident observer, Entity subject, double radius) {
        requireServerThread(world);
        if (!Double.isFinite(radius) || radius < 0 || radius > WITNESS_RANGE)
            throw new IllegalArgumentException("Witness radius must be bounded");
        return observer != null && subject != null && observer.isAlive() && present(world, observer)
                && present(world, subject) && observer.squaredDistanceTo(subject) <= radius * radius
                && LiveEcology.loadedSightline(world, observer.getEyePos(), subject.getEyePos()) && observer.canSee(subject);
    }

    /** The caller supplies this witness's next sequence and persists the returned fact in that witness's own ring. */
    public static Optional<AgentPerception.LocalEvent> witness(ServerWorld world, LiveResident observer,
            Entity victim, Entity attacker, Map<UUID, String> residentIds, AgentPerception.EventKind kind,
            long sequence, long tick) {
        requireServerThread(world); Objects.requireNonNull(observer); Objects.requireNonNull(victim);
        Objects.requireNonNull(kind); checkIdentities(residentIds);
        if (!(victim instanceof LivingEntity) || !present(world, victim) || !present(world, observer)) return Optional.empty();
        boolean self = observer == victim;
        if (!self && !canWitness(world, observer, victim, WITNESS_RANGE)) return Optional.empty();
        if (self && !observer.isAlive() && kind != AgentPerception.EventKind.DEATH) return Optional.empty();
        // Seeing a victim or feeling a wound does not reveal a hidden/ranged attacker.
        String actor = "";
        if (attacker instanceof LivingEntity && present(world, attacker)
                && observer.squaredDistanceTo(attacker) <= WITNESS_RANGE * WITNESS_RANGE
                && LiveEcology.loadedSightline(world, observer.getEyePos(), attacker.getEyePos()) && observer.canSee(attacker))
            actor = subjectId(attacker, residentIds);
        return Optional.of(new AgentPerception.LocalEvent(observer.residentId(), sequence, tick, kind,
                position(victim), subjectId(victim, residentIds), actor));
    }

    public static String subjectId(Entity entity, Map<UUID, String> residentIds) {
        Objects.requireNonNull(entity); checkIdentities(residentIds);
        String resident = residentIds.get(entity.getUuid());
        if (resident != null) return resident;
        return (entity instanceof PlayerEntity ? "player:" : "mob:") + entity.getUuidAsString();
    }

    private static WorldAgentProtocol.Position position(Entity entity) {
        var point = entity.getBlockPos();
        return new WorldAgentProtocol.Position(point.getX(), point.getY(), point.getZ());
    }
    private static boolean present(ServerWorld world, Entity entity) {
        return entity.getWorld() == world && !entity.isRemoved() && world.isChunkLoaded(entity.getBlockPos());
    }
    private static void checkIdentities(Map<UUID, String> residentIds) {
        if (residentIds == null || residentIds.size() > LiveSociety.MAX_PEOPLE)
            throw new IllegalArgumentException("Resident identity map exceeds colony bound");
    }
    private static void requireServerThread(ServerWorld world) {
        Objects.requireNonNull(world);
        if (!world.getServer().isOnThread()) throw new IllegalStateException("Native social sensing requires the server thread");
    }
}
