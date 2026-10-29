package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.UUID;

/** Real local perception and native navigation. Static controls explicitly disable only the fixture mob's AI. */
public final class ThreatResponseGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 300)
    public void movingZombieIsSeenBeforeFirstHitAndRetreatContinuesPastOriginalPosition(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "moving-pursuer", 1, false);
        LiveSettlement colony = fixture.colony;
        LiveResident resident = colony.residents().getFirst();
        Vec3d start = resident.getPos();
        ZombieEntity pursuer = zombie(context, start.add(0, 0, -6), resident, true);
        Vec3d attackerStart = pursuer.getPos();
        Vec3d[] previous = {start};
        var trace = new java.util.ArrayList<JsonObject>();
        pursuitObservation(trace, colony.snapshot(), resident, pursuer, start, attackerStart, "INITIAL", false, false);
        JsonObject[] firstTarget = {null};
        boolean[] movedBeforeHit = {false}, retargeted = {false}, done = {false};
        colony.setPaused(false);
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject state = colony.snapshot();
                JsonObject worker = person(state, 0);
                Vec3d current = resident.getPos();
                if (state.get("tick").getAsLong() % 5 == 0)
                    pursuitObservation(trace, state, resident, pursuer, start, attackerStart, "SAMPLE", movedBeforeHit[0], retargeted[0]);
                context.assertTrue(current.distanceTo(previous[0]) < 1.5, "Retreat teleported instead of following native navigation");
                previous[0] = current;
                if (worker.get("task").getAsString().equals("FLEE")) {
                    if (firstTarget[0] == null) {
                        context.assertTrue(state.getAsJsonArray("incidents").isEmpty() && resident.getHealth() == resident.getMaxHealth(),
                                "First danger response required a real injury instead of seeing the approaching zombie");
                        firstTarget[0] = worker.getAsJsonObject("target").deepCopy();
                    } else if (!firstTarget[0].equals(worker.getAsJsonObject("target"))) retargeted[0] = true;
                    if (current.squaredDistanceTo(start) > 1 && state.getAsJsonArray("incidents").isEmpty()) movedBeforeHit[0] = true;
                }
                if (!retargeted[0] || !movedBeforeHit[0] || current.squaredDistanceTo(start) < 64
                        || !worker.get("task").getAsString().equals("FLEE")
                        || pursuer.getTarget() != resident || resident.squaredDistanceTo(pursuer) > 144
                        || !resident.canSee(pursuer)
                        || pursuer.getPos().squaredDistanceTo(attackerStart) <= 4) return;
                // Both entities must have moved. Reaching the resident threshold before the mob threshold
                // is a pending observation, not evidence that the native pursuer cannot navigate.
                context.assertTrue(!pursuer.isAiDisabled() && !resident.isInvulnerable(), "Escape relied on disabling pursuit or resident damage");
                done[0] = true;
                finishPursuit(fixture, resident, pursuer, start, attackerStart, trace, "PASS", "Both displacement thresholds observed",
                        movedBeforeHit[0], retargeted[0]);
                context.complete();
            } catch (IOException error) {
                if (!done[0]) {
                    done[0] = true;
                    failedPursuit(fixture, resident, pursuer, start, attackerStart, trace, error, movedBeforeHit[0], retargeted[0]);
                }
                throw new RuntimeException(error);
            } catch (RuntimeException | Error failure) {
                if (!done[0]) {
                    done[0] = true;
                    failedPursuit(fixture, resident, pursuer, start, attackerStart, trace, failure, movedBeforeHit[0], retargeted[0]);
                }
                throw failure;
            }
        });
        context.runAtTick(290, () -> {
            if (done[0]) return;
            String evidence = "resident=" + resident.getPos() + " start=" + start
                    + " attacker=" + pursuer.getPos() + " attackerStart=" + attackerStart
                    + " attackerMovedSquared=" + pursuer.getPos().squaredDistanceTo(attackerStart)
                    + " separationSquared=" + resident.squaredDistanceTo(pursuer)
                    + " attackerNavigationIdle=" + pursuer.getNavigation().isIdle()
                    + " attackerTarget=" + (pursuer.getTarget() == null ? "none" : pursuer.getTarget().getUuidAsString())
                    + " movedBeforeHit=" + movedBeforeHit[0] + " retargeted=" + retargeted[0];
            done[0] = true;
            try {
                finishPursuit(fixture, resident, pursuer, start, attackerStart, trace, "TIMEOUT", evidence,
                        movedBeforeHit[0], retargeted[0]);
            } catch (IOException error) { throw new RuntimeException(error); }
            context.assertTrue(false, "Native pursuit/retreat failed: " + evidence);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 80)
    public void nearbyResidentCrowdDoesNotHideAnActivePursuer(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "resident-crowd", 1, false);
        var colony = fixture.colony;
        var resident = colony.residents().getFirst();
        var crowd = new java.util.ArrayList<LiveResident>();
        // Thirty-two other colony projections are not attack candidates and must not fill the sample.
        // Keep this perception-only control synchronous, without native collision movement between observations.
        for (int index = 0; index < 32; index++) {
            var bystander = new LiveResident(context.getWorld(), "fixture-bystander-" + index, "Fixture bystander",
                    resident.getPos().add(2, 0, 0));
            context.assertTrue(context.getWorld().spawnEntity(bystander), "Could not spawn crowd control");
            crowd.add(bystander);
        }
        var zombie = zombie(context, resident.getPos().add(0, 0, -6), resident, false);
        try {
            colony.setPaused(false);
            for (int tick = 0; tick < 20; tick++) colony.tick();
            context.assertTrue(person(colony.snapshot(), 0).get("task").getAsString().equals("FLEE")
                            && colony.snapshot().getAsJsonArray("incidents").isEmpty(),
                    "Resident projections exhausted the local candidate sample before the visible pursuer");
        } finally {
            zombie.discard(); crowd.forEach(LiveResident::discard); colony.close();
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 80)
    public void opaqueWallHidesAnActiveNearbyPursuer(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "hidden-pursuer", 1, false);
        var resident = fixture.colony.residents().getFirst();
        var zombie = zombie(context, resident.getPos().add(0, 0, -6), resident, false);
        BlockPos barrier = resident.getBlockPos().north(3);
        for (int x = -9; x <= 9; x++) for (int y = 0; y < 4; y++)
            context.getWorld().setBlockState(barrier.add(x, y, 0), Blocks.STONE.getDefaultState());
        context.assertTrue(!resident.canSee(zombie), "Hidden control does not actually block line of sight");
        noObservation(context, fixture.colony, zombie::discard);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 80)
    public void remoteTargetingMobDoesNotRevealItselfThroughItsTarget(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "remote-pursuer", 1, false);
        var resident = fixture.colony.residents().getFirst();
        var zombie = zombie(context, resident.getPos().add(18, 0, 0), resident, false);
        context.assertTrue(resident.squaredDistanceTo(zombie) > 144, "Remote control starts inside perception range");
        noObservation(context, fixture.colony, zombie::discard);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 80)
    public void visibleNeutralEndermanDoesNotCreateFearOrAggression(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "neutral-enderman", 1, false);
        var resident = fixture.colony.residents().getFirst();
        var enderman = new EndermanEntity(EntityType.ENDERMAN, context.getWorld());
        enderman.refreshPositionAndAngles(resident.getX() + 5, resident.getY(), resident.getZ(), 0, 0);
        enderman.setAiDisabled(true); // Hold the neutral control in the same visible location.
        enderman.setPersistent();
        context.assertTrue(context.getWorld().spawnEntity(enderman), "Could not spawn neutral control");
        context.assertTrue(resident.canSee(enderman) && enderman.getTarget() == null, "Neutral control is not visible and neutral");
        noObservation(context, fixture.colony, () -> {
            context.assertTrue(enderman.getTarget() == null, "Perception manufactured a hostile target"); enderman.discard();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void knownAttackerBehindWallIsRememberedWithoutTrackingItsCurrentPosition(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "hidden-known-attacker", 1, false);
        var colony = fixture.colony;
        var resident = colony.residents().getFirst();
        var zombie = zombie(context, resident.getPos().add(0, 0, -6), resident, false);
        context.assertTrue(resident.damage(context.getWorld().getDamageSources().mobAttack(zombie), 4), "Incident fixture damage was rejected");
        BlockPos barrier = resident.getBlockPos().north(3);
        for (int x = -12; x <= 12; x++) for (int y = 0; y < 4; y++)
            context.getWorld().setBlockState(barrier.add(x, y, 0), Blocks.STONE.getDefaultState());
        var remembered = colony.snapshot().getAsJsonArray("incidents").deepCopy();
        colony.close();
        var restored = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
        restored.tick(); zombie.setTarget(restored.residents().getFirst()); restored.setPaused(false);
        // No native movement in this bounded control: only real loaded-world perception and route computation.
        for (int tick = 0; tick < 20; tick++) restored.tick();
        JsonObject worker = person(restored.snapshot(), 0);
        context.assertTrue(worker.get("task").getAsString().equals("FLEE")
                        && worker.get("lastDecision").getAsString().contains("remembered violence"),
                "Saved attacker UUID bypassed the wall or failed to retain the local incident");
        context.assertTrue(remembered.equals(restored.snapshot().getAsJsonArray("incidents")),
                "Perception invented a new violence event or rewrote its remembered position");
        zombie.discard(); restored.close(); context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void interruptedCargoAndToolWearSurviveReopenAndPausedDamageStillPersists(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "cargo-retreat", 1, true);
        LiveSettlement[] colony = {fixture.colony};
        var resident = colony[0].residents().getFirst();
        var zombie = zombie(context, resident.getPos().add(0, 0, -6), resident, false);
        boolean[] done = {false};
        colony[0].setPaused(false);
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject worker = person(colony[0].snapshot(), 0);
                if (!worker.get("task").getAsString().equals("FLEE")) return;
                assertCargo(context, colony[0]);
                long tick = colony[0].snapshot().get("tick").getAsLong();
                colony[0].close(); zombie.discard();
                colony[0] = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
                context.assertTrue(person(colony[0].snapshot(), 0).get("task").getAsString().equals("FLEE"), "Reload lost interrupted retreat");
                colony[0].tick(); assertCargo(context, colony[0]);
                context.assertTrue(colony[0].residents().getFirst().damage(context.getWorld().getDamageSources().generic(), 4),
                        "Paused resident became invulnerable");
                double health = person(colony[0].snapshot(), 0).get("health").getAsDouble();
                context.assertTrue(health < 100 && colony[0].snapshot().get("tick").getAsLong() == tick,
                        "Paused damage advanced the colony clock or was ignored");
                context.assertTrue(person(WorldTransactionStore.open(fixture.journal).state(), 0).get("health").getAsDouble() == health,
                        "Paused native damage was not durable immediately");
                colony[0].close();
                colony[0] = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
                colony[0].tick(); assertCargo(context, colony[0]);
                context.assertTrue(person(colony[0].snapshot(), 0).get("health").getAsDouble() == health,
                        "Repeated reopening healed away native damage");
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(90, () -> {
            if (done[0]) return;
            String state = colony[0].snapshot().toString(); zombie.discard(); close(colony[0]); done[0] = true;
            context.assertTrue(false, "Cargo fixture failed to enter retreat: " + state);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 160)
    public void tenResidentsRetreatWithinOnePathProbePerTick(TestContext context) throws IOException {
        Fixture fixture = fixture(context, "bounded-group", 10, false);
        LiveSettlement colony = fixture.colony;
        var runtime = new PerformanceRuntime(new PerformanceConfig("custom", 1024, 1, 4, 64, 32));
        colony.setPerformanceRuntime(runtime);
        var first = colony.residents().getFirst();
        var zombie = zombie(context, first.getPos().add(0, 0, -6), first, false);
        var retreated = new HashSet<String>();
        var moved = new HashSet<String>();
        var initial = new java.util.HashMap<String, Vec3d>();
        colony.residents().forEach(resident -> initial.put(resident.residentId(), resident.getPos()));
        boolean[] done = {false};
        colony.setPaused(false);
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                context.assertTrue(runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 1,
                        "Danger response bypassed shared path capacity");
                for (var entry : colony.snapshot().getAsJsonArray("residents")) {
                    var worker = entry.getAsJsonObject();
                    if (worker.get("task").getAsString().equals("FLEE")) retreated.add(worker.get("id").getAsString());
                }
                colony.residents().forEach(resident -> {
                    if (resident.getPos().squaredDistanceTo(initial.get(resident.residentId())) > 1) moved.add(resident.residentId());
                });
                if (retreated.size() != 10 || moved.size() != 10) return;
                zombie.discard(); colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(150, () -> {
            if (done[0]) return;
            String evidence = "tasks=" + retreated + " moved=" + moved + " | " + colony.snapshot().getAsJsonArray("residents");
            zombie.discard(); close(colony); done[0] = true;
            context.assertTrue(false, "Bounded threat scheduling did not progress: " + evidence);
        });
    }

    /** Bounded real observations; the final sample is taken before cleanup can change the journal. */
    private static void pursuitObservation(java.util.List<JsonObject> trace, JsonObject state, LiveResident resident,
                                           ZombieEntity pursuer, Vec3d start, Vec3d attackerStart, String phase,
                                           boolean movedBeforeHit, boolean retargeted) {
        var sample = new JsonObject();
        sample.addProperty("phase", phase); sample.addProperty("colonyTick", state.get("tick").getAsLong());
        sample.addProperty("worldTick", resident.getWorld().getTime());
        sample.addProperty("residentUuid", resident.getUuidAsString()); sample.addProperty("attackerUuid", pursuer.getUuidAsString());
        sample.add("residentPosition", vector(resident.getPos())); sample.add("attackerPosition", vector(pursuer.getPos()));
        sample.addProperty("residentMovedSquared", resident.getPos().squaredDistanceTo(start));
        sample.addProperty("attackerMovedSquared", pursuer.getPos().squaredDistanceTo(attackerStart));
        sample.addProperty("separationSquared", resident.squaredDistanceTo(pursuer));
        sample.addProperty("visible", resident.canSee(pursuer)); sample.addProperty("targetingResident", pursuer.getTarget() == resident);
        sample.addProperty("attackerTargetUuid", pursuer.getTarget() == null ? null : pursuer.getTarget().getUuidAsString());
        sample.addProperty("attackerAlive", pursuer.isAlive()); sample.addProperty("attackerRemoved", pursuer.isRemoved());
        sample.addProperty("attackerAiDisabled", pursuer.isAiDisabled()); sample.addProperty("attackerOnGround", pursuer.isOnGround());
        sample.addProperty("attackerNavigationIdle", pursuer.getNavigation().isIdle());
        sample.addProperty("residentNavigationIdle", resident.getNavigation().isIdle());
        sample.addProperty("residentHealth", resident.getHealth()); sample.addProperty("attackerHealth", pursuer.getHealth());
        sample.addProperty("incidents", state.getAsJsonArray("incidents").size());
        sample.addProperty("movedBeforeHit", movedBeforeHit); sample.addProperty("retargeted", retargeted);
        JsonObject worker = person(state, 0);
        sample.add("task", worker.get("task").deepCopy()); sample.add("target", worker.get("target").deepCopy());
        sample.add("lastDecision", worker.get("lastDecision").deepCopy());
        if (trace.size() == 64) trace.remove(1); // Retain the initial sample and a bounded recent tail.
        trace.add(sample);
    }

    private static JsonObject vector(Vec3d position) {
        var value = new JsonObject();
        value.addProperty("x", position.x); value.addProperty("y", position.y); value.addProperty("z", position.z);
        return value;
    }

    private static void finishPursuit(Fixture fixture, LiveResident resident, ZombieEntity pursuer,
                                      Vec3d start, Vec3d attackerStart, java.util.List<JsonObject> trace,
                                      String outcome, String diagnostic, boolean movedBeforeHit, boolean retargeted) throws IOException {
        // Resource closure preserves a write failure as the primary exception, with cleanup failures suppressed.
        try (LiveSettlement colony = fixture.colony) {
            try {
                pursuitObservation(trace, colony.snapshot(), resident, pursuer, start, attackerStart, outcome, movedBeforeHit, retargeted);
                var evidence = new JsonObject();
                evidence.addProperty("kind", "Fabric GameTest fixture with actual native entities; not a natural-world trial");
                evidence.addProperty("outcome", outcome); evidence.addProperty("diagnostic", diagnostic);
                evidence.addProperty("difficulty", resident.getWorld().getDifficulty().name());
                evidence.addProperty("residentRequiredDistance", 8); evidence.addProperty("attackerRequiredDistance", 2);
                evidence.addProperty("maximumSamples", 64); evidence.addProperty("sampleIntervalColonyTicks", 5);
                evidence.add("initialResidentPosition", vector(start)); evidence.add("initialAttackerPosition", vector(attackerStart));
                var samples = new com.google.gson.JsonArray(); trace.forEach(samples::add); evidence.add("samples", samples);
                Path destination = fixture.journal.resolveSibling(fixture.journal.getFileName() + ".trace.json");
                Files.writeString(destination, evidence + "\n", java.nio.charset.StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
            } finally { pursuer.discard(); }
        }
    }

    private static void failedPursuit(Fixture fixture, LiveResident resident, ZombieEntity pursuer,
                                      Vec3d start, Vec3d attackerStart, java.util.List<JsonObject> trace,
                                      Throwable failure, boolean movedBeforeHit, boolean retargeted) {
        try { finishPursuit(fixture, resident, pursuer, start, attackerStart, trace, "FAILED", failure.toString(), movedBeforeHit, retargeted); }
        catch (IOException | RuntimeException | Error cleanupFailure) { failure.addSuppressed(cleanupFailure); }
    }

    private static void noObservation(TestContext context, LiveSettlement colony, Runnable cleanup) throws IOException {
        boolean[] done = {false};
        colony.setPaused(false);
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject state = colony.snapshot();
                context.assertTrue(!person(state, 0).get("task").getAsString().equals("FLEE")
                                && state.getAsJsonArray("incidents").isEmpty(),
                        "Hidden, remote or neutral entity caused a fabricated threat observation");
                if (state.get("tick").getAsLong() < 45) return;
                cleanup.run(); colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(70, () -> {
            if (done[0]) return;
            cleanup.run(); close(colony); done[0] = true;
            context.assertTrue(false, "Negative perception control did not complete");
        });
    }

    private static ZombieEntity zombie(TestContext context, Vec3d position, LiveResident target, boolean nativeAi) {
        var zombie = new ZombieEntity(EntityType.ZOMBIE, context.getWorld());
        zombie.refreshPositionAndAngles(position.x, position.y, position.z, 0, 0);
        zombie.setBaby(false); zombie.setPersistent(); zombie.setCanPickUpLoot(false);
        zombie.equipStack(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET)); // The fixture tests pursuit, not sunlight damage.
        zombie.setAiDisabled(!nativeAi);
        context.assertTrue(context.getWorld().spawnEntity(zombie), "Could not spawn fixture zombie");
        zombie.setTarget(target);
        return zombie;
    }

    private static Fixture fixture(TestContext context, String name, int population, boolean cargo) throws IOException {
        BlockPos barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        if (cargo) {
            inventory.setStack(0, new ItemStack(Items.OAK_LOG, 4));
            var axe = new ItemStack(Items.IRON_AXE); axe.setDamage(axe.getMaxDamage() - 7);
            inventory.setStack(1, axe);
        }
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("threat-" + name + "-" + UUID.randomUUID() + ".json");
        JsonObject state;
        try (var created = LiveSettlement.create(world, barrel, population, journal)) { state = created.snapshot(); }
        for (int index = 0; index < population; index++) {
            JsonObject worker = person(state, index);
            worker.addProperty("x", barrel.getX() - 4 + index % 4 + 0.5);
            worker.addProperty("y", barrel.getY());
            worker.addProperty("z", barrel.getZ() - 4 + index / 4 + 0.5);
            if (cargo && index == 0) {
                // Explicit initial fixture transfer. Initial ledger totals still equal these exact physical items.
                worker.getAsJsonObject("cargo").addProperty("minecraft:oak_log", 4);
                worker.getAsJsonObject("tools").addProperty("minecraft:iron_axe", 7);
                inventory.setStack(0, ItemStack.EMPTY); inventory.setStack(1, ItemStack.EMPTY);
            }
        }
        WorldTransactionStore.open(journal).updateState(state);
        LiveSettlement colony = LiveSettlement.open(world.getServer(), journal);
        colony.tick();
        return new Fixture(colony, journal);
    }

    private static void assertCargo(TestContext context, LiveSettlement colony) {
        JsonObject state = colony.snapshot(), worker = person(state, 0);
        context.assertTrue(worker.getAsJsonObject("cargo").size() == 1
                        && worker.getAsJsonObject("cargo").get("minecraft:oak_log").getAsInt() == 4
                        && worker.getAsJsonObject("tools").size() == 1
                        && worker.getAsJsonObject("tools").get("minecraft:iron_axe").getAsInt() == 7,
                "Interrupting or reopening changed paid cargo or tool durability");
        var barrel = (BarrelBlockEntity) colony.residents().getFirst().getWorld().getBlockEntity(colony.stockpile());
        context.assertTrue(barrel.isEmpty() && state.getAsJsonObject("produced").isEmpty()
                        && state.getAsJsonObject("consumed").isEmpty() && state.getAsJsonObject("crafted").isEmpty(),
                "Retreat duplicated carried items or performed a second paid operation");
    }

    private static JsonObject person(JsonObject state, int index) { return state.getAsJsonArray("residents").get(index).getAsJsonObject(); }
    private static void close(LiveSettlement colony) {
        try { colony.close(); } catch (IOException error) { throw new RuntimeException(error); }
    }
    private record Fixture(LiveSettlement colony, Path journal) { }
}
