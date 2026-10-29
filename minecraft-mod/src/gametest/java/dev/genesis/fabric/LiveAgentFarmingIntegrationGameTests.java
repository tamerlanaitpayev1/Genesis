package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.WorldAgentProtocol.*;
import dev.genesis.core.production.ToolCatalog;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
import net.minecraft.block.FarmlandBlock;
import net.minecraft.block.SaplingBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Explicit executor trials only; no model is trained to farm and no native growth is forced. */
public final class LiveAgentFarmingIntegrationGameTests implements FabricGameTest {
    private static final String ID = "resident-1", HOE = "minecraft:wooden_hoe", SEED = "minecraft:wheat_seeds";
    private static final String BERRY = "minecraft:sweet_berries", SAPLING = "minecraft:oak_sapling";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 70)
    public void realMissingHoeAndAdversarialNullRejectingMapRejectWithoutMutation(TestContext context) throws Exception {
        var f = new Fixture(context, "till-absent-hoe"); var soil = f.start.east(2).down();
        run(context, f, 60, () -> {
            f.colony.tick();
            // Ordinary resident, unmodified equipment and the public observation/submission API first.
            var originalState = f.state(); var originalSoil = context.getWorld().getBlockState(soil);
            var realView = f.observe(Kind.TILL, soil, null);
            var realResult = f.colony.submitAgent(ID, new Intent(realView.token(), realView.nextSequence(), Kind.TILL, pos(soil)));
            context.assertTrue(!realResult.accepted() && realResult.reason().equals("FARMING_UNAVAILABLE")
                            && originalState.equals(f.state()) && context.getWorld().getBlockState(soil).equals(originalSoil),
                    "An ordinary resident without a hoe did not reject the real public TILL request unchanged");
            var dataField = LiveSettlement.class.getDeclaredField("data"); dataField.setAccessible(true);
            Object data = dataField.get(f.colony);
            var people = data.getClass().getDeclaredField("residents"); people.setAccessible(true);
            Object resident = ((List<?>) people.get(data)).getFirst();
            var gear = resident.getClass().getDeclaredField("tools"); gear.setAccessible(true);
            Object original = gear.get(resident);
            // Test representation only: this contains the same valid empty equipment, but rejects null lookups.
            gear.set(resident, Map.of());
            try {
                var before = f.state(); var blocks = context.getWorld().getBlockState(soil);
                var view = f.observe(Kind.TILL, soil, null);
                var result = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.TILL, pos(soil)));
                context.assertTrue(!result.accepted() && result.reason().equals("FARMING_UNAVAILABLE") && before.equals(f.state())
                                && context.getWorld().getBlockState(soil).equals(blocks),
                        "Missing hoe threw, authorized free tilling or changed state instead of returning an unavailable result");
                balance(context, f); return true;
            } finally { gear.set(resident, original); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 180)
    public void workerThenForeignLivingOccupancyCannotConsumeThePendingSeed(TestContext context) throws Exception {
        var f = new Fixture(context, "plant-entity-occupancy"); var plant = f.start.east(2);
        context.getWorld().setBlockState(plant.down(), Blocks.FARMLAND.getDefaultState());
        context.getWorld().setBlockState(plant.down().east(), Blocks.WATER.getDefaultState());
        f.prepare(state -> { person(state).getAsJsonObject("cargo").addProperty(SEED, 1); state.getAsJsonObject("initialItems").addProperty(SEED, 1); });
        int[] phase = {0}, work = {0}, blocked = {0};
        run(context, f, 170, () -> {
            var worker = f.colony.residents().getFirst();
            if (phase[0] == 2) worker.refreshPositionAndAngles(plant.getX() + .5, plant.getY(), plant.getZ() + .5, 0, 0);
            f.colony.tick(); balance(context, f);
            if (phase[0] == 0) { accept(context, f, Kind.PLACE, plant, SEED, 1); phase[0] = 1; }
            else if (phase[0] == 1 && person(f.state()).get("work").getAsInt() >= 4) {
                work[0] = person(f.state()).get("work").getAsInt(); phase[0] = 2;
            } else if (phase[0] == 2) {
                context.assertTrue(task(f).equals("AGENT_PLANT") && person(f.state()).get("work").getAsInt() == work[0]
                                && context.getWorld().getBlockState(plant).isAir() && count(person(f.state()), "cargo", SEED) == 1
                                && count(f.state(), "consumed", SEED) == 0,
                        "A worker occupying its own plant cell advanced or spent the pending seed");
                if (++blocked[0] < 14) return false;
                worker.freeze(); worker.refreshPositionAndAngles(f.start.getX() + .5, f.start.getY(), f.start.getZ() + .5, 0, 0);
                var other = EntityType.PIG.create(context.getWorld());
                context.assertTrue(other != null, "Could not create the native living-occupancy fixture");
                other.setAiDisabled(true); other.setNoGravity(true);
                other.refreshPositionAndAngles(plant.getX() + .5, plant.getY(), plant.getZ() + .5, 0, 0);
                context.assertTrue(context.getWorld().spawnEntity(other), "Could not spawn native living obstruction");
                f.cleanup = other::discard; phase[0] = 3;
            } else if (phase[0] == 3 && task(f).equals("IDLE")) {
                var result = f.colony.observeAgent(ID, List.of()).feedback();
                context.assertTrue(result.status().equals("CANCELLED") && context.getWorld().getBlockState(plant).isAir()
                                && count(person(f.state()), "cargo", SEED) == 1 && count(f.state(), "consumed", SEED) == 0,
                        "Completion planted through a living body or lost/refunded the original seed");
                replayRejected(context, f); f.reopenExact(); balance(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 180)
    public void deathAfterRealPlantWriteAndInterruptedWalNeverRefundsOrResurrects(TestContext context) throws Exception {
        var f = new Fixture(context, "plant-death-interrupted-wal"); var plant = f.start.east(2);
        context.getWorld().setBlockState(plant.down(), Blocks.FARMLAND.getDefaultState());
        context.getWorld().setBlockState(plant.down().east(), Blocks.WATER.getDefaultState());
        f.prepare(state -> { person(state).getAsJsonObject("cargo").addProperty(SEED, 1); state.getAsJsonObject("initialItems").addProperty(SEED, 1); });
        var boundary = new InterruptedPlantWrite(f); f.cleanup = boundary;
        boolean[] accepted = {false}, caught = {false};
        run(context, f, 170, () -> {
            try { f.colony.tick(); }
            catch (IOException expected) {
                if (!boundary.triggered || caught[0] || !expected.getMessage().equals(InterruptedPlantWrite.FAILURE)) throw expected;
                caught[0] = true;
            }
            if (!accepted[0]) { accept(context, f, Kind.PLACE, plant, SEED, 1); accepted[0] = true; return false; }
            if (!caught[0]) return false;
            context.assertTrue(boundary.triggered && person(f.state()).get("health").getAsDouble() == 0
                            && context.getWorld().getBlockState(plant).isOf(Blocks.WHEAT)
                            && count(person(f.state()), "cargo", SEED) == 0 && count(f.state(), "consumed", SEED) == 1,
                    "World-write interruption lost mortality or mixed pre-payment cargo into the paid plant state");
            boundary.close(); f.cleanup = null; f.reopenExact(); f.colony.setPaused(false); f.colony.tick();
            context.assertTrue(person(f.state()).get("health").getAsDouble() == 0 && f.colony.residents().isEmpty()
                            && task(f).equals("IDLE") && !person(f.state()).get("actionResult").getAsString().equals("ACCEPTED")
                            && context.getWorld().getBlockState(plant).isOf(Blocks.WHEAT)
                            && count(person(f.state()), "cargo", SEED) == 0 && count(f.state(), "consumed", SEED) == 1
                            && WorldTransactionStore.open(f.file).pending().isEmpty(),
                    "Disk recovery resurrected the planter, refunded/duplicated its seed or retained unfinished WAL work");
            replayRejected(context, f); balance(context, f); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 350)
    public void ownPaidHoeTillsDryThenOwnSeedPlantsWithoutAStaticBuildRecord(TestContext context) throws Exception {
        var f = new Fixture(context, "paid-till-seed", new ItemStack(Items.WOODEN_HOE), new ItemStack(Items.WHEAT_SEEDS));
        var soil = f.start.east(2).down();
        context.getWorld().setBlockState(soil.east(), Blocks.WATER.getDefaultState());
        actions(context, f, 340, List.of(
                action(Kind.WITHDRAW, f.barrel, HOE, 1, () -> { }),
                action(Kind.EQUIP, null, HOE, 1, () -> { }),
                action(Kind.WITHDRAW, f.barrel, SEED, 1, () -> { }),
                action(Kind.TILL, soil, null, 0, () -> context.assertTrue(
                        context.getWorld().getBlockState(soil).isOf(Blocks.FARMLAND)
                                && context.getWorld().getBlockState(soil).get(FarmlandBlock.MOISTURE) == 0
                                && uses(f) == ToolCatalog.maxUses(HOE) - 1,
                        "Explicit tilling failed to pay one own hoe use or fabricated moisture7")),
                action(Kind.PLACE, soil.up(), SEED, 1, () -> context.assertTrue(
                        context.getWorld().getBlockState(soil.up()).isOf(Blocks.WHEAT)
                                && context.getWorld().getBlockState(soil.up()).get(CropBlock.AGE) == 0
                                && count(person(f.state()), "cargo", SEED) == 0 && count(f.state(), "consumed", SEED) == 1,
                        "Planting did not atomically pay one own seed for native age-zero wheat"))
        ), () -> {
            context.assertTrue(f.state().getAsJsonArray("agentBlocks").isEmpty()
                            && f.state().getAsJsonArray("farmPlots").isEmpty(),
                    "Explicit field was turned into a permanent construction expectation or automatic farm plan");
            replayRejected(context, f); f.reopenExact(); balance(context, f);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 350)
    public void cancelledAndDiskResumedTillingBreaksItsLastHoeOnlyAtTheSingleCommit(TestContext context) throws Exception {
        var f = new Fixture(context, "till-cancel-reopen"); var soil = f.start.east(2).down();
        f.prepare(state -> { person(state).getAsJsonObject("tools").addProperty(HOE, 1); state.getAsJsonObject("initialItems").addProperty(HOE, 1); });
        int[] phase = {0}; long[] after = {0}; Intent[] first = {null};
        run(context, f, 340, () -> {
            f.colony.tick(); balance(context, f);
            if (phase[0] == 0) {
                accept(context, f, Kind.TILL, soil, null, 0); first[0] = f.last;
                context.assertTrue(task(f).equals("AGENT_TILL"), "Explicit request selected legacy scripted TILL"); phase[0] = 1;
            } else if (phase[0] == 1 && person(f.state()).get("work").getAsInt() >= 5) {
                accept(context, f, Kind.CANCEL, null, null, 0);
                context.assertTrue(context.getWorld().getBlockState(soil).isOf(Blocks.DIRT) && uses(f) == 1
                                && count(f.state(), "consumed", HOE) == 0, "Cancelled tilling changed soil or spent/broke the hoe");
                f.reopenExact(); f.colony.setPaused(false); after[0] = context.getWorld().getTime() + 21; phase[0] = 2;
            } else if (phase[0] == 2 && context.getWorld().getTime() >= after[0]) {
                context.assertTrue(!f.colony.submitAgent(ID, first[0]).accepted(), "Cancelled TILL replayed after reopening");
                accept(context, f, Kind.TILL, soil, null, 0); phase[0] = 3;
            } else if (phase[0] == 3 && person(f.state()).get("work").getAsInt() >= 5) {
                int work = person(f.state()).get("work").getAsInt(); f.reopenExact();
                context.assertTrue(task(f).equals("AGENT_TILL") && person(f.state()).get("work").getAsInt() == work && uses(f) == 1,
                        "Disk continuation reset accepted tilling progress or prematurely spent its hoe");
                f.colony.setPaused(false); phase[0] = 4;
            } else if (phase[0] == 4 && task(f).equals("IDLE")) {
                feedback(context, f, f.last.sequence());
                context.assertTrue(context.getWorld().getBlockState(soil).isOf(Blocks.FARMLAND)
                                && uses(f) == 0 && count(f.state(), "consumed", HOE) == 1,
                        "Final hoe use did not break exactly once at the paid native tilling commit");
                replayRejected(context, f); f.reopenExact(); balance(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 90)
    public void missingOrStalePairCannotAuthorizeAChangedSupportOrAirCell(TestContext context) throws Exception {
        var f = new Fixture(context, "farming-observation-authority"); var soil = f.start.east(2).down();
        f.prepare(state -> {
            person(state).getAsJsonObject("tools").addProperty(HOE, 5); state.getAsJsonObject("initialItems").addProperty(HOE, 1);
            person(state).getAsJsonObject("cargo").addProperty(SEED, 1); state.getAsJsonObject("initialItems").addProperty(SEED, 1);
        });
        int[] phase = {0};
        run(context, f, 80, () -> {
            f.colony.tick();
            if (phase[0] == 0) {
                var seen = f.colony.observeAgent(ID, List.of(pos(soil)));
                rejectedUnchanged(context, f, new Intent(seen.token(), seen.nextSequence(), Kind.TILL, pos(soil)));
                phase[0] = 1;
            } else if (phase[0] == 1) {
                var seen = f.observe(Kind.TILL, soil, null);
                context.getWorld().setBlockState(soil.up(), Blocks.STONE.getDefaultState());
                rejectedUnchanged(context, f, new Intent(seen.token(), seen.nextSequence(), Kind.TILL, pos(soil)));
                context.getWorld().setBlockState(soil.up(), Blocks.AIR.getDefaultState());
                // Explicit adversarial fixture state, not a growth or irrigation claim.
                context.getWorld().setBlockState(soil, Blocks.FARMLAND.getDefaultState()); phase[0] = 2;
            } else {
                var seen = f.observe(Kind.PLACE, soil.up(), SEED);
                context.getWorld().setBlockState(soil, Blocks.FARMLAND.getDefaultState().with(FarmlandBlock.MOISTURE, 7));
                rejectedUnchanged(context, f, new Intent(seen.token(), seen.nextSequence(), Kind.PLACE, pos(soil.up()), SEED, 1));
                context.assertTrue(context.getWorld().getBlockState(soil.up()).isAir()
                                && uses(f) == 5 && count(person(f.state()), "cargo", SEED) == 1,
                        "Stale support properties or missing air observation created a plant or spent inputs");
                balance(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 350)
    public void plantingResumesFromDiskButChangedAirCancelsWithoutLosingItsSeed(TestContext context) throws Exception {
        var f = new Fixture(context, "plant-reopen-changed-air"); var plant = f.start.east(2);
        context.getWorld().setBlockState(plant.down(), Blocks.FARMLAND.getDefaultState());
        context.getWorld().setBlockState(plant.down().east(), Blocks.WATER.getDefaultState());
        f.prepare(state -> {
            person(state).getAsJsonObject("cargo").addProperty(SEED, 1); state.getAsJsonObject("initialItems").addProperty(SEED, 1);
            // Declared worn tool input; recovering native dirt must pay an actual use, not reset the soil.
            person(state).getAsJsonObject("tools").addProperty(HOE, 5); state.getAsJsonObject("initialItems").addProperty(HOE, 1);
        });
        int[] phase = {0}; long[] retryAt = {0};
        run(context, f, 340, () -> {
            f.colony.tick(); balance(context, f);
            if (phase[0] == 0) { accept(context, f, Kind.PLACE, plant, SEED, 1); phase[0] = 1; }
            else if (phase[0] == 1 && person(f.state()).get("work").getAsInt() >= 4) {
                int work = person(f.state()).get("work").getAsInt(); f.reopenExact();
                context.assertTrue(task(f).equals("AGENT_PLANT") && person(f.state()).get("work").getAsInt() == work
                                && count(person(f.state()), "cargo", SEED) == 1,
                        "Disk reopen reset accepted plant progress or spent its seed early");
                // Real changed-world fixture after restart, not a replacement task or fabricated growth event.
                context.getWorld().setBlockState(plant, Blocks.STONE.getDefaultState());
                f.colony.setPaused(false); phase[0] = 2;
            } else if (phase[0] == 2 && task(f).equals("IDLE")) {
                var feedback = f.colony.observeAgent(ID, List.of()).feedback();
                context.assertTrue(feedback.status().equals("CANCELLED") && count(person(f.state()), "cargo", SEED) == 1
                                && count(f.state(), "consumed", SEED) == 0 && context.getWorld().getBlockState(plant).isOf(Blocks.STONE),
                        "Occupied plant cell was overwritten, refunded or consumed a seed on cancellation");
                replayRejected(context, f); f.reopenExact();
                // Keep the real obstruction for ordinary native ticks: covered farmland becomes dirt.
                f.colony.setPaused(false); retryAt[0] = context.getWorld().getTime() + 21; phase[0] = 3;
            } else if (phase[0] == 3 && context.getWorld().getTime() >= retryAt[0]) {
                context.assertTrue(context.getWorld().getBlockState(plant).isOf(Blocks.STONE)
                                && context.getWorld().getBlockState(plant.down()).isOf(Blocks.DIRT)
                                && count(person(f.state()), "cargo", SEED) == 1 && count(f.state(), "consumed", SEED) == 0
                                && uses(f) == 5 && count(f.state(), "consumed", HOE) == 0,
                        "Native covered farmland did not become dirt, or cancellation spent its seed/hoe");
                context.getWorld().setBlockState(plant, Blocks.AIR.getDefaultState());
                var onDirt = f.observe(Kind.PLACE, plant, SEED); var before = f.state();
                var rejected = f.colony.submitAgent(ID, new Intent(onDirt.token(), onDirt.nextSequence(), Kind.PLACE, pos(plant), SEED, 1));
                context.assertTrue(!rejected.accepted() && rejected.reason().equals("FARMING_UNAVAILABLE") && before.equals(f.state()),
                        "Removing an obstruction silently restored farmland or spent the retained seed on dirt");
                accept(context, f, Kind.TILL, plant.down(), null, 0); phase[0] = 4;
            } else if (phase[0] == 4 && task(f).equals("IDLE")) {
                feedback(context, f, f.last.sequence());
                context.assertTrue(context.getWorld().getBlockState(plant.down()).isOf(Blocks.FARMLAND)
                                && context.getWorld().getBlockState(plant).isAir() && uses(f) == 4
                                && count(f.state(), "consumed", HOE) == 0 && count(person(f.state()), "cargo", SEED) == 1
                                && count(f.state(), "consumed", SEED) == 0,
                        "Recovering dirt did not pay exactly one own hoe use while retaining the seed");
                replayRejected(context, f); f.reopenExact(); f.colony.setPaused(false);
                retryAt[0] = context.getWorld().getTime() + 21; phase[0] = 5;
            } else if (phase[0] == 5 && context.getWorld().getTime() >= retryAt[0]) {
                context.assertTrue(uses(f) == 4 && count(person(f.state()), "cargo", SEED) == 1,
                        "Disk reopen repaired the worn hoe or lost the unspent seed");
                accept(context, f, Kind.PLACE, plant, SEED, 1); phase[0] = 6;
            } else if (phase[0] == 6 && task(f).equals("IDLE")) {
                feedback(context, f, f.last.sequence());
                context.assertTrue(context.getWorld().getBlockState(plant).isOf(Blocks.WHEAT)
                                && count(person(f.state()), "cargo", SEED) == 0 && count(f.state(), "consumed", SEED) == 1 && uses(f) == 4,
                        "Fresh retry did not consume exactly the retained original seed");
                replayRejected(context, f); balance(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_farming", tickLimit = 1250)
    public void testServerPlantRetentionAndReopenDoNotClaimNaturalGrowth(TestContext context) throws Exception {
        var f = new Fixture(context, "native-plants", new ItemStack(Items.WHEAT_SEEDS),
                new ItemStack(Items.SWEET_BERRIES), new ItemStack(Items.OAK_SAPLING));
        var wheat = f.start.east(2); var berries = f.start.west(2); var sapling = f.start.south(2);
        context.getWorld().setBlockState(wheat.down(), Blocks.FARMLAND.getDefaultState());
        context.getWorld().setBlockState(wheat.down().east(), Blocks.WATER.getDefaultState());
        List<Action> requests = List.of(
                action(Kind.WITHDRAW, f.barrel, SEED, 1, () -> { }),
                action(Kind.PLACE, wheat, SEED, 1, () -> context.assertTrue(context.getWorld().getBlockState(wheat).get(CropBlock.AGE) == 0, "Wheat did not start at native age0")),
                action(Kind.WITHDRAW, f.barrel, BERRY, 1, () -> { }),
                action(Kind.PLACE, berries, BERRY, 1, () -> context.assertTrue(context.getWorld().getBlockState(berries).get(SweetBerryBushBlock.AGE) == 0, "Berries did not start at native age0")),
                action(Kind.WITHDRAW, f.barrel, SAPLING, 1, () -> { }),
                action(Kind.PLACE, sapling, SAPLING, 1, () -> context.assertTrue(context.getWorld().getBlockState(sapling).get(SaplingBlock.STAGE) == 0, "Sapling did not start at native stage0")));
        int[] step = {0}; long[] sequence = {0}, ready = {0}, observeUntil = {-1};
        var initialNative = new HashMap<BlockPos, String>(); int[] actualChanges = {0};
        Path trace = f.file.resolveSibling(f.file.getFileName() + ".native-plant-retention.jsonl");
        run(context, f, 1240, () -> {
            f.colony.tick(); balance(context, f);
            if (step[0] < requests.size()) {
                if (sequence[0] > 0) {
                    if (!task(f).equals("IDLE")) return false;
                    feedback(context, f, sequence[0]); requests.get(step[0]).after.run(); step[0]++; sequence[0] = 0;
                    ready[0] = context.getWorld().getTime() + 6; return false;
                }
                if (context.getWorld().getTime() < ready[0]) return false;
                var action = requests.get(step[0]); sequence[0] = accept(context, f, action.kind, action.target, action.item, action.count); return false;
            }
            if (observeUntil[0] < 0) {
                observeUntil[0] = context.getWorld().getTime() + 800;
                for (var cell : List.of(wheat, berries, sapling)) initialNative.put(cell, context.getWorld().getBlockState(cell).toString());
                var header = new JsonObject(); header.addProperty("evidence", "Native TestServer plant retention after paid explicit planting; no forced randomTick, bonemeal or growth-speed change");
                header.addProperty("limit", "Minecraft TestServer disables ordinary native random ticks; this800-tick retention/reopen fixture does not test natural growth");
                header.addProperty("naturalGrowthVerified", false);
                Files.writeString(trace, header + "\n", StandardOpenOption.CREATE_NEW);
            }
            for (var cell : List.of(wheat, berries, sapling)) {
                String current = context.getWorld().getBlockState(cell).toString();
                if (current.equals(initialNative.get(cell))) continue;
                var row = new JsonObject(); row.addProperty("worldTick", context.getWorld().getTime()); row.addProperty("position", cell.toShortString());
                row.addProperty("before", initialNative.put(cell, current)); row.addProperty("after", current);
                actualChanges[0]++; Files.writeString(trace, row + "\n", StandardOpenOption.APPEND);
            }
            context.assertTrue(f.state().getAsJsonArray("agentBlocks").isEmpty() && task(f).equals("IDLE"),
                    "Living plants triggered a static-build conflict or scripted farming task");
            if (context.getWorld().getTime() < observeUntil[0]) return false;
            var before = new HashMap<BlockPos, String>();
            for (var cell : List.of(wheat, berries, sapling)) before.put(cell, context.getWorld().getBlockState(cell).toString());
            f.reopenExact();
            for (var cell : before.keySet()) context.assertTrue(before.get(cell).equals(context.getWorld().getBlockState(cell).toString()), "Disk reopen reset actual native plant state");
            var result = new JsonObject(); result.addProperty("observedNativePlantChanges", actualChanges[0]);
            result.addProperty("forcedGrowth", false); result.addProperty("naturalGrowthVerified", false); result.addProperty("staticAgentBlockRecords", 0);
            Files.writeString(trace, result + "\n", StandardOpenOption.APPEND); return true;
        });
    }

    private record Action(Kind kind, BlockPos target, String item, int count, Checked after) { }
    private static Action action(Kind kind, BlockPos target, String item, int count, Checked after) { return new Action(kind, target, item, count, after); }
    private static void actions(TestContext context, Fixture f, int timeout, List<Action> requests, Checked finish) {
        int[] index = {0}; long[] sequence = {0}, next = {0};
        run(context, f, timeout, () -> {
            f.colony.tick(); balance(context, f);
            if (sequence[0] > 0) {
                if (!task(f).equals("IDLE")) return false;
                feedback(context, f, sequence[0]); requests.get(index[0]).after.run(); sequence[0] = 0; index[0]++;
                next[0] = context.getWorld().getTime() + 6; return false;
            }
            if (context.getWorld().getTime() < next[0]) return false;
            if (index[0] == requests.size()) { finish.run(); return true; }
            var action = requests.get(index[0]); sequence[0] = accept(context, f, action.kind, action.target, action.item, action.count); return false;
        });
    }
    private static long accept(TestContext context, Fixture f, Kind kind, BlockPos target, String item, int count) throws IOException {
        var view = f.observe(kind, target, item);
        var intent = item == null ? new Intent(view.token(), view.nextSequence(), kind, target == null ? null : pos(target))
                : new Intent(view.token(), view.nextSequence(), kind, target == null ? null : pos(target), item, count);
        var result = f.colony.submitAgent(ID, intent); context.assertTrue(result.accepted(), "Explicit farming request rejected: " + result);
        f.last = intent; return result.sequence();
    }
    private static void rejectedUnchanged(TestContext context, Fixture f, Intent intent) throws IOException {
        var before = f.state(); var inventory = inventoryCounts(f);
        context.assertTrue(!f.colony.submitAgent(ID, intent).accepted() && before.equals(f.state()) && inventory.equals(inventoryCounts(f)),
                "Invalid observation pair accepted a farming action or changed paid state");
    }
    private static void replayRejected(TestContext context, Fixture f) throws IOException { rejectedUnchanged(context, f, f.last); }
    private static void feedback(TestContext context, Fixture f, long sequence) {
        var result = f.colony.observeAgent(ID, List.of()).feedback();
        context.assertTrue(result.sequence() == sequence && result.status().equals("COMPLETED"), "Explicit farming failed: " + result);
    }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static String task(Fixture f) { return person(f.state()).get("task").getAsString(); }
    private static int uses(Fixture f) { return count(person(f.state()), "tools", HOE); }
    private static int count(JsonObject state, String key, String item) { var map = state.getAsJsonObject(key); return map.has(item) ? map.get(item).getAsInt() : 0; }
    private static Position pos(BlockPos p) { return new Position(p.getX(), p.getY(), p.getZ()); }
    private static Map<String, Integer> inventoryCounts(Fixture f) {
        var result = new HashMap<String, Integer>(); var inventory = f.inventory();
        for (int slot = 0; slot < inventory.size(); slot++) { var stack = inventory.getStack(slot);
            if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum); }
        return result;
    }
    private static void balance(TestContext context, Fixture f) {
        var state = f.state(); var expected = new HashMap<String, Integer>(); var actual = inventoryCounts(f);
        for (String key : List.of("initialItems", "produced", "crafted", "imported")) state.getAsJsonObject(key).entrySet().forEach(e -> expected.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
        for (String key : List.of("consumed", "exported")) state.getAsJsonObject(key).entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
        person(state).getAsJsonObject("cargo").entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
        person(state).getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        expected.entrySet().removeIf(e -> e.getValue() == 0); actual.entrySet().removeIf(e -> e.getValue() == 0);
        context.assertTrue(expected.equals(actual), "Farming item ledger differs: " + expected + " vs " + actual);
    }
    @FunctionalInterface private interface Checked { void run() throws Exception; }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Tick action) {
        boolean[] done = {false}; context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Explicit farming timed out: " + f.colony.status() + " | " + person(f.state()));
            f.failed(failure); throw failure;
        });
    }
    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel, start; final Path file; LiveSettlement colony; Intent last; boolean closed;
        AutoCloseable cleanup;
        Fixture(TestContext context, String name, ItemStack... supplies) throws IOException {
            this.context = context; barrel = SettlementFixture.prepare(context); start = barrel.south(2);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            for (int slot = 0; slot < supplies.length; slot++) inventory().setStack(slot, supplies[slot].copy());
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest"); Files.createDirectories(directory);
            file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 1, file); colony.setPaused(true);
            colony.configureController("AGENT", "test-farming-executor");
            colony.residents().getFirst().refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0); colony.setPaused(false);
        }
        JsonObject state() { return colony.snapshot(); }
        BarrelBlockEntity inventory() { return (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel); }
        Observation observe(Kind kind, BlockPos target, String item) {
            List<Position> cells = target == null ? List.of() : kind == Kind.TILL ? List.of(pos(target), pos(target.up()))
                    : kind == Kind.PLACE && List.of(SEED, BERRY, SAPLING).contains(item) ? List.of(pos(target), pos(target.down())) : List.of(pos(target));
            return colony.observeAgent(ID, cells);
        }
        void prepare(Consumer<JsonObject> edit) throws IOException {
            colony.close(); var journal = WorldTransactionStore.open(file); var state = journal.state(); edit.accept(state); journal.updateState(state);
            colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.tick(); colony.setPaused(false);
        }
        void reopenExact() throws IOException {
            colony.close(); var saved = WorldTransactionStore.open(file).state(); saved.addProperty("paused", true);
            colony = LiveSettlement.open(context.getWorld().getServer(), file);
            context.assertTrue(saved.equals(state()), "Disk reopening changed explicit farming progress, personal evidence or ledger"); colony.tick();
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws Exception {
            if (closed) return; closed = true;
            try { if (cleanup != null) cleanup.close(); } finally { colony.close(); }
        }
    }

    /** Actual native block write and native death first; one explicit injected I/O failure then exercises WAL recovery. */
    private static final class InterruptedPlantWrite implements AutoCloseable {
        static final String FAILURE = "Injected farming fixture interruption after actual plant write and death";
        final LiveSettlement owner; final Field access; final WorldTransactionStore.WorldAccess original;
        boolean triggered, restored;
        InterruptedPlantWrite(Fixture f) throws Exception {
            owner = f.colony; access = LiveSettlement.class.getDeclaredField("access"); access.setAccessible(true);
            original = (WorldTransactionStore.WorldAccess) access.get(owner);
            access.set(owner, new WorldTransactionStore.WorldAccess() {
                @Override public String read(String key) throws IOException { return original.read(key); }
                @Override public void write(String key, String value) throws IOException {
                    original.write(key, value);
                    if (triggered || !key.startsWith("block/")) return;
                    triggered = true;
                    f.context.assertTrue(f.colony.residents().getFirst().damage(f.context.getWorld().getDamageSources().generic(), 1000),
                            "Actual planter death callback did not execute at its real world-write boundary");
                    throw new IOException(FAILURE);
                }
                @Override public void flush() throws IOException { original.flush(); }
            });
        }
        @Override public void close() throws IllegalAccessException {
            if (!restored) { restored = true; access.set(owner, original); }
        }
    }
}
