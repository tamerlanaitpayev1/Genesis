package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveItemExchange;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.block.PillarBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Moving a colony must be a physical, journaled transfer rather than a second initial inventory. */
public final class RelocationGameTests implements FabricGameTest {
    private static final String LOG = "minecraft:oak_log";
    private static final String BARREL = "minecraft:barrel";
    private static final String TABLE = "minecraft:crafting_table";

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 18100)
    public void developedColonyCraftsMovesExactStacksAndRebuildsAfterCargoReload(TestContext context) throws IOException {
        BlockPos origin = prepare(context, true, 256, 192);
        BlockPos target = origin.add(0, 0, 16);
        Path journal = freshJournal(context, "relocation-development");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), origin, 10, journal)};
        colony[0].develop();
        colony[0].setPaused(false);
        Map<String, UUID> identities = identities(colony[0]);
        context.assertTrue(identities.size() == 10, "Relocation must preserve all ten residents");
        Map<String, Vec3d> positions = positions(colony[0]);
        Map<String, Double> distances = new HashMap<>();
        Set<BlockPos> abandoned = new HashSet<>();
        Map<BlockPos, BlockState> abandonedEngineering = new HashMap<>();
        int[] stage = {0};
        long[] settledAfter = {-1};
        boolean[] reloadedCargo = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, origin, target, state);
                trackWalking(context, colony[0], identities, positions, distances);
                if (stage[0] == 0) {
                    if (!allBuilt(context, state)) return;
                    for (var entry : state.getAsJsonArray("shelterBlocks")) abandoned.add(pos(entry.getAsJsonObject()));
                    colony[0].setPaused(true);
                    BlockPos sawmill = origin.add(-12, 0, -10);
                    context.getWorld().setBlockState(sawmill, Blocks.STONECUTTER.getDefaultState());
                    for (int offset = 1; offset <= 5; offset++) context.getWorld().setBlockState(sawmill.west(offset),
                            Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
                    colony[0].configureSawmill(sawmill);
                    BlockPos smelter = origin.add(-12, 0, -7);
                    context.getWorld().setBlockState(smelter, Blocks.FURNACE.getDefaultState());
                    colony[0].configureSmelter(smelter);
                    for (int offset = 0; offset <= 5; offset++) {
                        BlockPos part = sawmill.west(offset);
                        abandonedEngineering.put(part, context.getWorld().getBlockState(part));
                        abandonedEngineering.put(part.down(), context.getWorld().getBlockState(part.down()));
                    }
                    abandonedEngineering.put(smelter, context.getWorld().getBlockState(smelter));
                    abandonedEngineering.put(smelter.down(), context.getWorld().getBlockState(smelter.down()));
                    context.getWorld().setBlockState(workbench(state), Blocks.AIR.getDefaultState());
                    settledAfter[0] = context.getTick() + 20;
                    stage[0] = 1;
                    return;
                }
                if (stage[0] == 1) {
                    // Let outstanding vanilla jumps land before requesting a route for every resident.
                    if (context.getTick() < settledAfter[0]
                            || colony[0].residents().stream().anyMatch(entity -> !entity.canPlanRoute())) return;
                    colony[0].relocate(target);
                    context.assertTrue(!colony[0].snapshot().get("relocation").isJsonNull(), "Explicit move did not save its plan");
                    colony[0].setPaused(false);
                    stage[0] = 2;
                    return;
                }
                if (!reloadedCargo[0] && hasHaul(state)) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    context.assertTrue(hasHaul(colony[0].snapshot()), "Reload discarded the exact carried stack");
                    colony[0].setPaused(false);
                    reloadedCargo[0] = true;
                    return;
                }
                if (!colony[0].stockpile().equals(target) || !state.get("relocation").isJsonNull()
                        || !allBuilt(context, state)) return;
                context.assertTrue(reloadedCargo[0], "Move never exercised save/reload with a carried stack");
                for (var entry : state.getAsJsonArray("residents")) context.assertTrue(
                        entry.getAsJsonObject().get("health").getAsDouble() > 90,
                        "A resident did not survive relocation and rebuilding in good health");
                context.assertTrue(count(state, "crafted", BARREL) == 1 && count(state, "consumed", BARREL) == 1,
                        "Move did not craft and place exactly one real barrel");
                context.assertTrue(count(state, "crafted", "minecraft:oak_slab") == 6,
                        "Barrel recipe did not retain its unused vanilla slab batch");
                context.assertTrue(count(state, "crafted", TABLE) >= 2,
                        "Lost original workbench and new site were not supplied through real crafting");
                assertEmpty(context, origin);
                assertValuables(context, target);
                for (String id : identities.keySet()) context.assertTrue(distances.getOrDefault(id, 0.0) >= 12,
                        "Resident did not physically walk to the new colony: " + id);
                for (BlockPos old : abandoned) context.assertTrue(context.getWorld().getBlockState(old).isOf(Blocks.OAK_LOG),
                        "Moving silently demolished the old shelter");
                context.assertTrue(pos(state.getAsJsonObject("origin")).equals(origin), "Relocation changed the stable colony origin");
                Set<BlockPos> retired = new HashSet<>();
                state.getAsJsonArray("retiredBlocks").forEach(entry -> retired.add(pos(entry.getAsJsonObject())));
                context.assertTrue(retired.containsAll(abandonedEngineering.keySet()),
                        "Relocation forgot a remote shaft, furnace or engineering foundation");
                for (var part : abandonedEngineering.entrySet()) context.assertTrue(
                        context.getWorld().getBlockState(part.getKey()).equals(part.getValue()),
                        "Relocation demolished or altered old engineering infrastructure");
                context.assertTrue(state.get("sawmill").isJsonNull() && state.get("smelter").isJsonNull(),
                        "Relocation retained an active station at the old settlement");
                colony[0] = reopenTwice(context, colony[0], journal);
                colony[0].setPaused(false);
                colony[0].tick();
                context.assertTrue(identities(colony[0]).equals(identities), "Resident UUIDs changed after moving and reopening");
                assertConserved(context, origin, target, colony[0].snapshot());
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(18000, () -> context.assertTrue(done[0], "Developed relocation stalled at stage " + stage[0]
                + ": " + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 10100)
    public void occupiedDestinationKeepsCarriedBarrelAcrossCancellationAndReload(TestContext context) throws IOException {
        BlockPos origin = prepare(context, false);
        BlockPos target = origin.add(0, 0, 16);
        Path journal = freshJournal(context, "relocation-obstructed-barrel");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), origin, 1, journal)};
        requestMoveAfterLanding(context, colony, target);
        int[] stage = {0};
        long[] blockedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                JsonObject worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                assertConserved(context, origin, target, state);
                if (stage[0] == 0 && worker.get("task").getAsString().equals("PLACE_MOVE_BUILD")
                        && count(worker, "cargo", BARREL) == 1) {
                    context.getWorld().setBlockState(target, Blocks.STONE.getDefaultState());
                    blockedAt[0] = context.getTick();
                    stage[0] = 1;
                    return;
                }
                if (stage[0] == 1) {
                    context.assertTrue(context.getWorld().getBlockState(target).isOf(Blocks.STONE),
                            "Resident removed an occupied destination to place the moving stockpile");
                    context.assertTrue(count(state, "consumed", BARREL) == 0 && held(context, origin, target, state, BARREL) == 1,
                            "Interrupted placement lost or consumed the carried barrel");
                    if (context.getTick() < blockedAt[0] + 450) return;
                    colony[0] = reopenTwice(context, colony[0], journal);
                    context.assertTrue(held(context, origin, target, colony[0].snapshot(), BARREL) == 1,
                            "Reload duplicated or lost the unplaced barrel");
                    context.getWorld().setBlockState(target, Blocks.AIR.getDefaultState());
                    colony[0].setPaused(false);
                    stage[0] = 2;
                    return;
                }
                if (stage[0] != 2 || !colony[0].stockpile().equals(target) || !state.get("relocation").isJsonNull()) return;
                context.assertTrue(count(state, "crafted", BARREL) == 1 && count(state, "consumed", BARREL) == 1,
                        "Retry crafted or consumed a second barrel");
                assertEmpty(context, origin);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(10000, () -> context.assertTrue(done[0], "Occupied relocation stalled at stage " + stage[0]
                + ": " + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 12100)
    public void missingFoundationTriggersAutonomousMoveAndNewShelter(TestContext context) throws IOException {
        BlockPos origin = prepare(context, false);
        Path journal = freshJournal(context, "relocation-damaged-foundation");
        LiveSettlement colony = LiveSettlement.create(context.getWorld(), origin, 2, journal);
        colony.setPaused(false);
        Set<BlockPos> brokenGround = new HashSet<>();
        BlockPos[] destination = {null};
        long[] damagedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject state = colony.snapshot();
                if (damagedAt[0] < 0) {
                    if (!allBuilt(context, state)) return;
                    for (var entry : state.getAsJsonArray("shelterBlocks")) {
                        BlockPos block = pos(entry.getAsJsonObject());
                        if (block.getY() != origin.getY()) continue;
                        brokenGround.add(block.down());
                        context.getWorld().setBlockState(block.down(), Blocks.AIR.getDefaultState());
                    }
                    context.assertTrue(!brokenGround.isEmpty(), "Fixture did not destroy a real building foundation");
                    damagedAt[0] = state.get("tick").getAsLong();
                    return;
                }
                JsonObject moving = state.get("relocation").isJsonNull() ? null : state.getAsJsonObject("relocation");
                if (destination[0] == null && moving != null) {
                    destination[0] = pos(moving.getAsJsonObject("target"));
                    context.assertTrue(state.get("tick").getAsLong() - damagedAt[0] >= 600,
                            "A single moment of damage triggered relocation before its grace period");
                    context.assertTrue(origin.getSquaredDistance(destination[0]) >= 144,
                            "Autonomous relocation selected the same unusable site");
                }
                assertConserved(context, origin, destination[0], state);
                if (destination[0] == null || !colony.stockpile().equals(destination[0])
                        || moving != null || !allBuilt(context, state)) return;
                for (BlockPos ground : brokenGround) context.assertTrue(context.getWorld().getBlockState(ground).isAir(),
                        "Relocation silently generated replacement foundation blocks");
                assertEmpty(context, origin);
                context.assertTrue(state.getAsJsonArray("retiredBlocks").size() >= 12,
                        "Old building positions were forgotten after relocation");
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(12000, () -> context.assertTrue(done[0], "Autonomous relocation stalled: "
                + colony.status() + " | " + colony.snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 10100)
    public void failedHaulDepositCheckpointRecoversExactStackOnce(TestContext context) throws Exception {
        BlockPos origin = prepare(context, true);
        BlockPos target = origin.add(0, 0, 16);
        Path journal = freshJournal(context, "relocation-haul-recovery");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), origin, 1, journal)};
        requestMoveAfterLanding(context, colony, target);
        var field = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var failures = (AtomicReference<IOException>) field.get(context.getWorld().getServer());
        boolean[] recovered = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                JsonObject worker = before.getAsJsonArray("residents").get(0).getAsJsonObject();
                boolean deposit = worker.get("task").getAsString().equals("HAUL_DEPOSIT") && hasHaul(before)
                        && colony[0].residents().stream().anyMatch(entity -> entity.near(target, 2.4));
                if (!recovered[0] && deposit) {
                    IOException prior = failures.get();
                    context.assertTrue(prior == null, "Server already has a real checkpoint failure");
                    boolean rejected = false;
                    failures.set(new IOException("Injected moving stockpile deposit checkpoint failure"));
                    try { colony[0].tick(); }
                    catch (IOException expected) { rejected = true; }
                    finally { failures.set(prior); }
                    if (!rejected) return;
                    WorldTransactionStore pending = WorldTransactionStore.open(journal);
                    context.assertTrue(!pending.pending().isEmpty(), "Failed hauling checkpoint lost its durable operations");
                    String targetKey = "inventory/" + target.getX() + "/" + target.getY() + "/" + target.getZ();
                    context.assertTrue(pending.pending().stream().anyMatch(operation -> operation.key().equals(targetKey)),
                            "Haul journal must identify the absolute destination inventory before the colony anchor changes");
                    JsonObject expected = pending.state();
                    expected.addProperty("paused", true);
                    colony[0].residents().forEach(Entity::discard);
                    colony[0] = LiveSettlement.open(context.getWorld().getServer(), journal);
                    context.assertTrue(colony[0].snapshot().equals(expected), "Haul recovery changed committed cargo or inventory state");
                    context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Haul recovery left unapplied operations");
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    recovered[0] = true;
                } else colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, origin, target, state);
                if (!recovered[0] || !colony[0].stockpile().equals(target) || !state.get("relocation").isJsonNull()) return;
                assertValuables(context, target);
                assertEmpty(context, origin);
                context.assertTrue(count(state, "consumed", BARREL) == 1, "Recovery charged the placed barrel twice");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(10000, () -> context.assertTrue(done[0], "Haul recovery stalled: recovered=" + recovered[0]
                + ", " + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 6100)
    public void unsupportedHaulStackIsRejectedBeforeSourceMutation(TestContext context) throws IOException {
        BlockPos origin = prepare(context, false);
        BlockPos target = origin.add(0, 0, 16);
        Path journal = freshJournal(context, "relocation-invalid-stack");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), origin, 1, journal)};
        requestMoveAfterLanding(context, colony, target);
        ItemStack[] unsupported = {null};
        int[] slot = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                byte[] committed = unsupported[0] == null ? null : Files.readAllBytes(journal);
                try {
                    colony[0].tick();
                } catch (IOException rejected) {
                    if (unsupported[0] == null || !"Invalid relocation cargo".equals(rejected.getMessage())) {
                        throw rejected;
                    }
                    context.assertTrue(before.getAsJsonArray("residents").get(0).getAsJsonObject()
                                    .get("task").getAsString().equals("HAUL_TAKE"),
                            "Unsupported stack failed before reaching the actual hauling action");
                    var source = (BarrelBlockEntity) context.getWorld().getBlockEntity(origin);
                    context.assertTrue(ItemStack.areEqual(source.getStack(slot[0]), unsupported[0]),
                            "Rejected hauling changed the source stack's count or components");
                    context.assertTrue(java.util.Arrays.equals(committed, Files.readAllBytes(journal)),
                            "Rejected hauling published an unreadable after-state or changed the durable journal");
                    context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(),
                            "Rejected hauling prepared a world mutation before checking its stack");
                    JsonObject state = colony[0].snapshot();
                    context.assertTrue(!hasHaul(state) && state.get("paused").getAsBoolean(),
                            "Rejected hauling left an invalid carried stack or continued the settlement");
                    assertConserved(context, origin, target, state);
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].tick(); // Paused reload still checks the resource balance without retrying the move.
                    context.assertTrue(!hasHaul(colony[0].snapshot())
                                    && ItemStack.areEqual(source.getStack(slot[0]), unsupported[0]),
                            "Reload discarded the unsupported source item or restored an invalid haul payload");
                    assertConserved(context, origin, target, colony[0].snapshot());
                    context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(),
                            "Reopening the rejected transfer invented a pending operation");
                    colony[0].close();
                    done[0] = true;
                    context.complete();
                    return;
                }
                JsonObject state = colony[0].snapshot();
                assertConserved(context, origin, target, state);
                if (unsupported[0] != null || state.get("relocation").isJsonNull()
                        || !state.getAsJsonObject("relocation").get("phase").getAsString().equals("HAUL")) return;
                var source = (BarrelBlockEntity) context.getWorld().getBlockEntity(origin);
                for (int index = 0; index < source.size(); index++) {
                    if (source.getStack(index).isEmpty()) continue;
                    slot[0] = index;
                    break;
                }
                context.assertTrue(slot[0] >= 0 && source.getStack(slot[0]).getCount() > 1,
                        "Fixture must reach the hauling phase with a multi-item source stack");
                context.assertTrue(!hasHaul(state), "Fixture changed components after a stack was already taken");
                // Artificially corrupt only the stack limit after all preparation writes have finished.
                // Native setStack would cap its count; direct component mutation preserves every item
                // and the original count ledger while making the next exact haul unsupported.
                source.getStack(slot[0]).set(DataComponentTypes.MAX_STACK_SIZE, 1);
                source.markDirty();
                unsupported[0] = source.getStack(slot[0]).copy();
                assertConserved(context, origin, target, state);
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(6000, () -> context.assertTrue(done[0], "Unsupported haul was not rejected before mutation: "
                + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    static JsonObject preRelocationProjection(JsonObject state) {
        JsonObject legacy = state.deepCopy();
        legacy.addProperty("version", 3);
        for (String field : Set.of("origin", "relocation", "unusableTicks", "retiredBlocks", "quarryCenter", "sawmill", "smelter",
                "society", "incidents", "needs", "autonomousDevelopment", "lastDevelopmentPlanTick", "mechanicalPlan",
                "controller", "controllerId", "agentBlocks", "personalLearningEnabled")) legacy.remove(field);
        for (var entry : legacy.getAsJsonArray("residents")) {
            entry.getAsJsonObject().remove("haul");
            entry.getAsJsonObject().remove("careTarget");
            entry.getAsJsonObject().remove("resourceMemory");
            entry.getAsJsonObject().remove("agentSequence");
            entry.getAsJsonObject().remove("decisionSource");
            entry.getAsJsonObject().remove("actionResult");
            entry.getAsJsonObject().remove("agentCount");
            entry.getAsJsonObject().remove("agentExperience");
            entry.getAsJsonObject().remove("witnessMemory");
            entry.getAsJsonObject().remove("environmentalBurden");
            entry.getAsJsonObject().remove("personalLearning");
            entry.getAsJsonObject().remove("spatialMemory");
        }
        return legacy;
    }

    private static void requestMoveAfterLanding(TestContext context, LiveSettlement[] colony, BlockPos target) {
        // Vanilla navigation cannot plan before a newly spawned entity receives its first ground tick.
        context.runAtTick(5, () -> {
            try {
                colony[0].relocate(target);
                colony[0].setPaused(false);
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    private static BlockPos prepare(TestContext context, boolean valuables) {
        return prepare(context, valuables, 128, 96);
    }

    private static BlockPos prepare(TestContext context, boolean valuables, int logs, int bread) {
        BlockPos origin = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(origin, Blocks.BARREL.getDefaultState());
        world.setBlockState(origin.add(0, -1, -8), Blocks.WATER.getDefaultState());
        world.setBlockState(origin.add(0, -1, 22), Blocks.WATER.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(origin);
        int slot = 0;
        while (logs > 0) {
            int count = Math.min(64, logs);
            inventory.setStack(slot++, new ItemStack(Items.OAK_LOG, count));
            logs -= count;
        }
        while (bread > 0) {
            int count = Math.min(64, bread);
            inventory.setStack(slot++, new ItemStack(Items.BREAD, count));
            bread -= count;
        }
        if (valuables) {
            inventory.setStack(slot++, namedDiamonds(17));
            inventory.setStack(slot++, namedDiamonds(37));
            // This test follows exact heirloom stacks through hauling/recovery. An
            // ordinary worn axe can legitimately be equipped during later rebuilding,
            // so give this fixture a component residents must retain as exact cargo.
            var axe = namedAxe();
            context.assertTrue(!LiveItemExchange.acceptableImport(axe), "Heirloom fixture must not become a working tool");
            inventory.setStack(slot, axe);
        }
        inventory.markDirty();
        return origin;
    }

    private static ItemStack namedDiamonds(int count) {
        var result = new ItemStack(Items.DIAMOND, count);
        result.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Retain the settlement's exact heirlooms"));
        return result;
    }

    private static ItemStack namedAxe() {
        var result = new ItemStack(Items.IRON_AXE);
        result.setDamage(123);
        result.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Retain the settlement's worn heirloom axe"));
        return result;
    }

    private static void assertValuables(TestContext context, BlockPos target) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(target);
        int diamonds = 0;
        int axes = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (stack.isOf(Items.DIAMOND)) {
                context.assertTrue(ItemStack.areItemsAndComponentsEqual(stack, namedDiamonds(1)), "Hauling flattened custom stack components");
                diamonds += stack.getCount();
            }
            if (stack.isOf(Items.IRON_AXE)) {
                context.assertTrue(stack.getDamage() == 123, "Hauling reset or changed tool durability");
                context.assertTrue(ItemStack.areItemsAndComponentsEqual(stack, namedAxe()), "Hauling changed heirloom axe components");
                axes += stack.getCount();
            }
        }
        context.assertTrue(diamonds == 54 && axes == 1, "Hauling duplicated or lost exact stacks: diamonds=" + diamonds + ", axes=" + axes);
    }

    private static void trackWalking(TestContext context, LiveSettlement colony, Map<String, UUID> ids,
            Map<String, Vec3d> previous, Map<String, Double> distances) {
        for (LiveResident entity : colony.residents()) {
            String id = entity.residentId();
            context.assertTrue(entity.getUuid().equals(ids.get(id)), "Moving changed a resident's identity: " + id);
            Vec3d last = previous.put(id, entity.getPos());
            if (last == null) continue;
            double distance = entity.getPos().distanceTo(last);
            context.assertTrue(distance <= 1.3, "Resident teleported during relocation: " + id + " moved " + distance);
            distances.merge(id, distance, Double::sum);
        }
    }

    private static Map<String, UUID> identities(LiveSettlement colony) {
        Map<String, UUID> result = new HashMap<>();
        colony.residents().forEach(entity -> result.put(entity.residentId(), entity.getUuid()));
        return result;
    }

    private static Map<String, Vec3d> positions(LiveSettlement colony) {
        Map<String, Vec3d> result = new HashMap<>();
        colony.residents().forEach(entity -> result.put(entity.residentId(), entity.getPos()));
        return result;
    }

    private static boolean hasHaul(JsonObject state) {
        for (var entry : state.getAsJsonArray("residents")) {
            var worker = entry.getAsJsonObject();
            if (worker.has("haul") && !worker.get("haul").isJsonNull()) return true;
        }
        return false;
    }

    private static boolean allBuilt(TestContext context, JsonObject state) {
        if (state.getAsJsonArray("built").size() != state.getAsJsonArray("shelterBlocks").size()
                || state.getAsJsonArray("developmentBuilt").size() != state.getAsJsonArray("developmentPlan").size()) return false;
        for (var entry : state.getAsJsonArray("shelterBlocks")) {
            if (!context.getWorld().getBlockState(pos(entry.getAsJsonObject())).isOf(Blocks.OAK_LOG)) return false;
        }
        for (var entry : state.getAsJsonArray("developmentPlan")) {
            JsonObject cell = entry.getAsJsonObject();
            var actual = context.getWorld().getBlockState(pos(cell.getAsJsonObject("position")));
            if (!Registries.BLOCK.getId(actual.getBlock()).toString().equals(cell.get("block").getAsString())) return false;
        }
        return true;
    }

    private static BlockPos workbench(JsonObject state) {
        for (var entry : state.getAsJsonArray("developmentPlan")) {
            var cell = entry.getAsJsonObject();
            if (cell.get("material").getAsString().equals(TABLE)) return pos(cell.getAsJsonObject("position"));
        }
        throw new AssertionError("Completed workshop has no workbench cell");
    }

    private static LiveSettlement reopenTwice(TestContext context, LiveSettlement colony, Path journal) throws IOException {
        colony.close();
        JsonObject expected = WorldTransactionStore.open(journal).state();
        expected.addProperty("paused", true);
        for (int attempt = 0; attempt < 2; attempt++) {
            LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
            context.assertTrue(restored.snapshot().equals(expected), "Reload changed moving plans, cargo, needs or material accounting");
            if (attempt == 1) return restored;
            restored.close();
        }
        throw new AssertionError("unreachable");
    }

    private static void assertEmpty(TestContext context, BlockPos origin) {
        context.assertTrue(context.getWorld().getBlockEntity(origin) instanceof BarrelBlockEntity,
                "Relocation silently removed the old barrel");
        context.assertTrue(((BarrelBlockEntity) context.getWorld().getBlockEntity(origin)).isEmpty(),
                "Relocation completed with inventory still in the old barrel");
    }

    private static void assertConserved(TestContext context, BlockPos origin, BlockPos target, JsonObject state) {
        Map<String, Integer> actual = heldItems(context, origin, target, state);
        Set<String> items = new HashSet<>(actual.keySet());
        for (String category : new String[]{"initialItems", "produced", "crafted", "imported", "consumed", "exported"}) {
            items.addAll(state.getAsJsonObject(category).keySet());
        }
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Relocation imbalance for " + item
                    + ": ledger=" + expected + ", actual=" + actual.getOrDefault(item, 0));
        }
    }

    private static Map<String, Integer> heldItems(TestContext context, BlockPos origin, BlockPos target, JsonObject state) {
        Map<String, Integer> result = new HashMap<>();
        Set<BlockPos> stores = new HashSet<>();
        stores.add(origin);
        if (target != null) stores.add(target);
        stores.add(pos(state.getAsJsonObject("stockpile")));
        for (BlockPos location : stores) if (context.getWorld().getBlockEntity(location) instanceof BarrelBlockEntity barrel) {
            for (int slot = 0; slot < barrel.size(); slot++) addStack(result, barrel.getStack(slot));
        }
        for (var entry : state.getAsJsonArray("residents")) {
            JsonObject worker = entry.getAsJsonObject();
            worker.getAsJsonObject("cargo").entrySet().forEach(item -> result.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            worker.getAsJsonObject("tools").keySet().forEach(item -> result.merge(item, 1, Integer::sum));
            if (worker.has("haul") && !worker.get("haul").isJsonNull()) {
                try {
                    var stacks = DefaultedList.ofSize(1, ItemStack.EMPTY);
                    Inventories.readNbt(StringNbtReader.parse(worker.get("haul").getAsString()), stacks, context.getWorld().getRegistryManager());
                    stacks.forEach(stack -> addStack(result, stack));
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) {
                    throw new AssertionError("Saved hauling stack is not valid inventory SNBT", exception);
                }
            }
        }
        return result;
    }

    private static void addStack(Map<String, Integer> result, ItemStack stack) {
        if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
    }

    private static int held(TestContext context, BlockPos origin, BlockPos target, JsonObject state, String item) {
        return heldItems(context, origin, target, state).getOrDefault(item, 0);
    }

    private static int count(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values == null || !values.has(item) ? 0 : values.get(item).getAsInt();
    }

    private static BlockPos pos(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        return root.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
}
