package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import dev.genesis.core.agent.AgentPerception;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.passive.PigEntity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Native bodies, hurt animation, visibility and actual damage callbacks; no policy or simulated sympathy. */
public final class LiveAgentSocialViewGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();

    @GameTest(templateName = TEMPLATE)
    public void visiblePeopleUseStableNativeIdsAndVisibleHurtAnimationOnly(TestContext context) {
        try (Scene scene = new Scene(context)) {
            var observer = scene.resident("resident-1", 20, 20);
            var resident = scene.resident("resident-2", 23, 20);
            var pig = scene.pig(17, 20);
            var ids = LiveAgentSocialView.residentIds(List.of(observer, resident));
            resident.setHealth(resident.getMaxHealth() / 3);
            resident.hurtTime = 0;
            var visible = LiveAgentSocialView.observe(scene.world, observer, ids).people();
            var person = visible.stream().filter(value -> value.id().equals("resident:resident-2")).findFirst().orElseThrow();
            context.assertTrue(!person.hurt(), "Hidden low health was exposed as a visible hurt animation");
            context.assertTrue(visible.stream().anyMatch(value -> value.id().equals("mob:" + pig.getUuidAsString())
                    && value.entityTypeId().equals("minecraft:pig")), "Native mob identity/type was not observed");
            context.assertTrue(resident.damage(scene.world.getDamageSources().generic(), 1), "Native injury fixture failed");
            context.assertTrue(LiveAgentSocialView.observe(scene.world, observer, ids).people().stream()
                    .anyMatch(value -> value.id().equals("resident:resident-2") && value.hurt()), "Visible hurt flash was omitted");
            var player = new ServerPlayerEntity(scene.world.getServer(), scene.world,
                    new GameProfile(UUID.randomUUID(), "ObservedPlayer"), SyncedClientOptions.createDefault());
            context.assertTrue(LiveAgentSocialView.subjectId(player, ids).equals("player:" + player.getUuidAsString()),
                    "Player identity used a display name or transient native entity number");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE)
    public void observingNativeInjuryDoesNotRevealItsOccludedAttacker(TestContext context) {
        try (Scene scene = new Scene(context)) {
            var observer = scene.resident("resident-1", 20, 20);
            var victim = scene.resident("resident-2", 20, 24);
            var attacker = scene.pig(24, 20);
            var ids = LiveAgentSocialView.residentIds(List.of(observer, victim));
            for (int y = 1; y <= 4; y++) for (int z = 18; z <= 22; z++)
                context.setBlockState(new BlockPos(22, y, z), Blocks.STONE);
            AtomicReference<AgentPerception.LocalEvent> event = new AtomicReference<>();
            victim.setDamageListener((body, source) -> event.set(LiveAgentSocialView.witness(scene.world, observer,
                    body, source.getAttacker(), ids, AgentPerception.EventKind.INJURY, 7, 20).orElseThrow()));
            context.assertTrue(victim.damage(scene.world.getDamageSources().mobAttack(attacker), 1), "Actual native damage was not applied");
            context.assertTrue(event.get() != null && event.get().subjectId().equals("resident:resident-2")
                    && event.get().actorId().isEmpty() && event.get().sequence() == 7,
                    "Seeing a victim disclosed an attacker hidden behind a wall");
            context.assertTrue(!LiveAgentSocialView.canWitness(scene.world, observer, attacker, 12), "Wall did not block this fixture's sightline");
            for (int y = 1; y <= 4; y++) context.setBlockState(new BlockPos(22, y, 20), Blocks.AIR);
            var seen = LiveAgentSocialView.witness(scene.world, observer, victim, attacker, ids,
                    AgentPerception.EventKind.INJURY, 8, 21).orElseThrow();
            context.assertTrue(seen.actorId().equals("mob:" + attacker.getUuidAsString()),
                    "Independently visible attacker lost its native identity");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE)
    public void environmentalDeathIsLocallyWitnessedAndOwnRingSurvivesDiskSerialization(TestContext context) throws Exception {
        try (Scene scene = new Scene(context)) {
            var observer = scene.resident("resident-1", 20, 20);
            var victim = scene.resident("resident-2", 23, 20);
            var ids = LiveAgentSocialView.residentIds(List.of(observer, victim));
            var memory = new AtomicReference<>(AgentPerception.empty(observer.residentId()));
            victim.setDamageListener((body, source) -> record(scene, observer, body, source.getAttacker(), ids,
                    AgentPerception.EventKind.INJURY, memory));
            victim.setDeathListener((body, source) -> record(scene, observer, body, source.getAttacker(), ids,
                    AgentPerception.EventKind.DEATH, memory));
            context.assertTrue(victim.damage(scene.world.getDamageSources().generic(), 1), "Native initial injury did not occur");
            context.assertTrue(victim.damage(scene.world.getDamageSources().generic(), 1000), "Native environmental death did not occur");
            context.assertTrue(!victim.isAlive() && memory.get().events().size() == 2, "Death without an attacker was omitted or duplicated");
            var death = memory.get().events().getLast();
            context.assertTrue(death.kind() == AgentPerception.EventKind.DEATH && death.actorId().isEmpty()
                            && death.witnessId().equals(observer.residentId()) && death.sequence() == 2,
                    "Environmental death invented an attacker or used a global witness sequence");
            var directory = scene.world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-social-perception-tests");
            Files.createDirectories(directory);
            var file = directory.resolve("native-witness-ring-" + UUID.randomUUID() + ".json");
            Files.writeString(file, JSON.toJson(memory.get()), StandardOpenOption.CREATE_NEW);
            var restored = JSON.fromJson(Files.readString(file), AgentPerception.WitnessMemory.class);
            context.assertTrue(restored.equals(memory.get()), "Actual native witness facts changed during own-ring disk serialization");
            context.assertTrue(LiveAgentSocialView.witness(scene.world, victim, observer, null, ids,
                    AgentPerception.EventKind.INJURY, 1, 20).isEmpty(), "Dead observer continued observing another body");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE)
    public void peopleCollectionHasAnExplicitNativeCandidateAndOutputBudget(TestContext context) {
        try (Scene scene = new Scene(context)) {
            var observer = scene.resident("resident-1", 20, 20);
            for (int i = 0; i < 70; i++) scene.pig(17 + i % 7, 18 + i / 7 % 6);
            var view = LiveAgentSocialView.observe(scene.world, observer, LiveAgentSocialView.residentIds(List.of(observer)));
            context.assertTrue(view.candidateLimitReached(), "Dense native sensing did not declare its candidate cutoff");
            context.assertTrue(view.people().size() == AgentPerception.MAX_PEOPLE, "Visible output exceeded or failed its16-person bound");
            context.assertTrue(view.people().stream().map(AgentPerception.SeenPerson::id).distinct().count() == view.people().size(),
                    "Candidate limiting duplicated native identities");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE)
    public void occludedOutOfRangeAndUnloadedVictimsSupplyNoWitnessKnowledge(TestContext context) {
        try (Scene scene = new Scene(context)) {
            var observer = scene.resident("resident-1", 20, 20);
            var victim = scene.resident("resident-2", 24, 20);
            var ids = LiveAgentSocialView.residentIds(List.of(observer, victim));
            for (int y = 1; y <= 4; y++) for (int z = 18; z <= 22; z++)
                context.setBlockState(new BlockPos(22, y, z), Blocks.STONE);
            context.assertTrue(LiveAgentSocialView.witness(scene.world, observer, victim, null, ids,
                    AgentPerception.EventKind.DEATH, 1, 20).isEmpty(), "Death became known through an opaque wall");
            victim.refreshPositionAndAngles(observer.getX(), observer.getY(), observer.getZ() + 13, 0, 0);
            context.assertTrue(LiveAgentSocialView.witness(scene.world, observer, victim, null, ids,
                    AgentPerception.EventKind.DEATH, 1, 20).isEmpty(), "Witness knowledge escaped its12-block limit");
            BlockPos far = observer.getBlockPos().add(16_000, 0, 0);
            var unloaded = new LiveResident(scene.world, "resident-3", "Unloaded", Vec3d.ofBottomCenter(far));
            context.assertTrue(!scene.world.isChunkLoaded(far), "Unloaded endpoint fixture was unexpectedly loaded");
            context.assertTrue(!LiveAgentSocialView.canWitness(scene.world, observer, unloaded, 12)
                    && !scene.world.isChunkLoaded(far), "Witness probe loaded an absent chunk");
        }
        context.complete();
    }

    private static void record(Scene scene, LiveResident observer, LiveResident victim, Entity attacker,
            java.util.Map<UUID, String> ids, AgentPerception.EventKind kind,
            AtomicReference<AgentPerception.WitnessMemory> memory) {
        LiveAgentSocialView.witness(scene.world, observer, victim, attacker, ids, kind, memory.get().nextSequence(), 20)
                .ifPresent(event -> memory.set(AgentPerception.remember(memory.get(), event.tick(), event.kind(),
                        event.position(), event.subjectId(), event.actorId())));
    }

    private static final class Scene implements AutoCloseable {
        final TestContext context;
        final ServerWorld world;
        final List<Entity> entities = new ArrayList<>();
        Scene(TestContext context) {
            this.context = context; world = context.getWorld();
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        }
        LiveResident resident(String id, int x, int z) {
            var entity = new LiveResident(world, id, id, Vec3d.ofBottomCenter(context.getAbsolutePos(new BlockPos(x, 1, z))));
            entity.setAiDisabled(true); entities.add(entity);
            if (!world.spawnEntity(entity)) throw new IllegalStateException("Could not spawn native resident fixture");
            return entity;
        }
        PigEntity pig(int x, int z) {
            var entity = EntityType.PIG.create(world);
            if (entity == null) throw new IllegalStateException("Could not create native pig fixture");
            BlockPos position = context.getAbsolutePos(new BlockPos(x, 1, z));
            entity.refreshPositionAndAngles(position.getX() + .5, position.getY(), position.getZ() + .5, 0, 0);
            entity.setAiDisabled(true); entities.add(entity);
            if (!world.spawnEntity(entity)) throw new IllegalStateException("Could not spawn native pig fixture");
            return entity;
        }
        @Override public void close() { entities.forEach(Entity::discard); }
    }
}
