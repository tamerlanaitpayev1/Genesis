package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.WorldAgentProtocol.Intent;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import dev.genesis.core.agent.WorldAgentProtocol.Observation;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Explicit external production requests; real work ticks, native inventories/blocks and production journals. */
public final class LiveAgentProductionGameTests implements FabricGameTest {
    private static final String ID = "resident-1", LOG = "minecraft:oak_log", PLANKS = "minecraft:oak_planks";
    private static final String TABLE = "minecraft:crafting_table", SLAB = "minecraft:oak_slab", BERRY = "minecraft:sweet_berries";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 650)
    public void realTreeBecomesAnIndependentWorkbenchAndPaidBlockOnlyThroughExplicitActions(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-production-bootstrap");
        SettlementFixture.oak(context, 28, 28);
        var tree = context.getAbsolutePos(new BlockPos(28, 1, 28));
        var bench = f.start.west(2);
        var plank = bench.south();
        actions(context, f, 640, List.of(
                action(Kind.HARVEST, tree, null, 0, () -> {
                    context.assertTrue(context.getWorld().getBlockState(tree).isAir()
                                    && count(f.state(), "produced", LOG) == 4 && cargo(f, LOG) == 4,
                            "Explicit harvest did not remove the prepared real tree and produce four logs");
                }),
                action(Kind.DEPOSIT, f.barrel, null, 0, () -> context.assertTrue(stock(f, LOG) == 4 && cargo(f, LOG) == 0,
                        "Explicit deposit did not place the four harvested logs in the real barrel")),
                action(Kind.WITHDRAW, f.barrel, LOG, 2, () -> context.assertTrue(stock(f, LOG) == 2 && cargo(f, LOG) == 2,
                        "Withdrawal changed a quantity other than the requested two logs")),
                action(Kind.CRAFT, null, PLANKS, 1, () -> context.assertTrue(cargo(f, LOG) == 1 && cargo(f, PLANKS) == 4,
                        "First manual craft did not turn one carried log into four planks")),
                action(Kind.CRAFT, null, PLANKS, 1, () -> context.assertTrue(cargo(f, LOG) == 0 && cargo(f, PLANKS) == 8,
                        "Second manual craft did not produce exactly eight total planks")),
                action(Kind.CRAFT, null, TABLE, 1, () -> context.assertTrue(cargo(f, PLANKS) == 4 && cargo(f, TABLE) == 1,
                        "Manual workbench recipe did not spend four carried planks")),
                action(Kind.PLACE, bench, TABLE, 1, () -> context.assertTrue(context.getWorld().getBlockState(bench).isOf(Blocks.CRAFTING_TABLE)
                                && cargo(f, TABLE) == 0 && f.state().getAsJsonArray("developmentPlan").isEmpty(),
                        "Paid free placement did not create an independent real workbench")),
                action(Kind.CRAFT, bench, SLAB, 1, () -> context.assertTrue(cargo(f, PLANKS) == 1 && cargo(f, SLAB) == 6,
                        "Workbench outside the baseline blueprint did not enable its real three-plank/six-slab recipe")),
                action(Kind.PLACE, plank, PLANKS, 1, () -> context.assertTrue(context.getWorld().getBlockState(plank).isOf(Blocks.OAK_PLANKS)
                                && cargo(f, PLANKS) == 0, "Free paid placement did not consume its final carried plank"))
        ), () -> {
            var state = f.state();
            context.assertTrue(count(state, "produced", LOG) == 4 && count(state, "consumed", LOG) == 2
                            && count(state, "crafted", PLANKS) == 8 && count(state, "consumed", PLANKS) == 8
                            && count(state, "crafted", TABLE) == 1 && count(state, "consumed", TABLE) == 1
                            && count(state, "crafted", SLAB) == 6 && stock(f, LOG) == 2 && cargo(f, SLAB) == 6
                            && state.getAsJsonArray("agentBlocks").size() == 2,
                    "End-to-end agent production did not preserve the exact paid material ledger");
            f.reopenExact(); f.reopenExact();
            context.assertTrue(context.getWorld().getBlockState(bench).isOf(Blocks.CRAFTING_TABLE)
                            && context.getWorld().getBlockState(plank).isOf(Blocks.OAK_PLANKS)
                            && f.state().getAsJsonArray("agentBlocks").size() == 2,
                    "Disk reopen lost or duplicated the two independently paid world blocks");
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 250)
    public void withdrawalIsExactBoundedReplaySafeAndNeverImplicitlySuppliesCraftOrPlacement(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-withdraw-contract", new ItemStack(Items.OAK_LOG, 3));
        f.prepare(state -> startingCargo(state, BERRY, 62));
        actions(context, f, 240, List.of(
                rejection(Kind.CRAFT, null, PLANKS, 1, null),
                rejection(Kind.PLACE, f.start.west(2), LOG, 1, null),
                rejection(Kind.WITHDRAW, f.barrel, LOG, 3, "CARGO_FULL"),
                action(Kind.DEPOSIT, f.barrel, null, 0, () -> context.assertTrue(stock(f, BERRY) == 62 && cargo(f, BERRY) == 0,
                        "Explicit deposit did not free carrying capacity without eating the supplied berries")),
                action(Kind.WITHDRAW, f.barrel, LOG, 2, () -> {
                    context.assertTrue(stock(f, LOG) == 1 && cargo(f, LOG) == 2,
                            "Successful withdrawal did not preserve the exact 3=1+2 split");
                    var before = f.state();
                    var replay = f.colony.submitAgent(ID, f.lastAccepted);
                    context.assertTrue(!replay.accepted() && before.equals(f.state()), "Replayed withdrawal duplicated or reserved cargo");
                }),
                cancelled(Kind.WITHDRAW, f.barrel, LOG, 2, () -> context.assertTrue(stock(f, LOG) == 1 && cargo(f, LOG) == 2,
                        "Unavailable two-log withdrawal partially removed the one remaining log"))
        ), () -> {
            context.assertTrue(stock(f, LOG) == 1 && cargo(f, LOG) == 2 && stock(f, BERRY) == 62
                            && f.state().getAsJsonObject("crafted").size() == 0
                            && f.state().getAsJsonObject("consumed").size() == 0,
                    "Rejected requests silently took, crafted, placed or consumed materials");
            f.reopenExact();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 220)
    public void unfinishedManualCraftResumesFromDiskAndProducesItsOutputOnce(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-craft-disk", new ItemStack(Items.OAK_LOG));
        int[] phase = {0}; long[] sequence = {0}, until = {0};
        run(context, f, 210, () -> {
            f.colony.tick(); assertBalance(context, f);
            if (phase[0] == 0) {
                sequence[0] = accept(context, f, Kind.WITHDRAW, f.barrel, LOG, 1); phase[0] = 1;
            } else if (phase[0] == 1) {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "COMPLETED");
                sequence[0] = accept(context, f, Kind.CRAFT, null, PLANKS, 1); phase[0] = 2;
            } else if (phase[0] == 2) {
                if (person(f.state()).get("work").getAsInt() < 7) return false;
                context.assertTrue(person(f.state()).get("task").getAsString().equals("AGENT_CRAFT")
                                && cargo(f, LOG) == 1 && count(f.state(), "consumed", LOG) == 0
                                && count(f.state(), "crafted", PLANKS) == 0,
                        "Unfinished craft consumed its input or published output prematurely");
                f.reopenExact();
                context.assertTrue(person(f.state()).get("work").getAsInt() >= 7 && cargo(f, LOG) == 1,
                        "Disk reopen lost paid crafting progress or its carried ingredient");
                f.colony.setPaused(false); phase[0] = 3;
            } else if (phase[0] == 3) {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "COMPLETED");
                context.assertTrue(cargo(f, LOG) == 0 && cargo(f, PLANKS) == 4
                                && count(f.state(), "consumed", LOG) == 1 && count(f.state(), "crafted", PLANKS) == 4,
                        "Resumed manual craft did not complete exactly one paid batch");
                f.reopenExact(); f.reopenExact(); f.colony.setPaused(false);
                until[0] = f.state().get("tick").getAsLong() + 25; phase[0] = 4;
            } else {
                context.assertTrue(idle(f) && cargo(f, PLANKS) == 4 && count(f.state(), "crafted", PLANKS) == 4,
                        "Disk replay or idle agent policy repeated the completed craft");
                return f.state().get("tick").getAsLong() >= until[0];
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 160)
    public void interruptedWithdrawalWalRecoversTheNativeBarrelAndCargoExactlyOnce(TestContext context) throws Exception {
        interruptedNativeCommit(context, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 160)
    public void interruptedPlacementWalRecoversTheNativeBlockAndCargoExactlyOnce(TestContext context) throws Exception {
        interruptedNativeCommit(context, true);
    }

    private static void interruptedNativeCommit(TestContext context, boolean placement) throws Exception {
        var f = new Fixture(context, "agent-native-wal-" + placement,
                placement ? new ItemStack[0] : new ItemStack[] {new ItemStack(Items.OAK_LOG)});
        if (placement) f.prepare(state -> startingCargo(state, LOG, 1));
        var target = placement ? f.start.west(2) : f.barrel;
        var failureField = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        failureField.setAccessible(true);
        @SuppressWarnings("unchecked") var failures = (AtomicReference<IOException>) failureField.get(context.getWorld().getServer());
        long[] sequence = {0};
        run(context, f, 150, () -> {
            if (sequence[0] == 0) {
                f.colony.tick();
                sequence[0] = accept(context, f, placement ? Kind.PLACE : Kind.WITHDRAW, target, LOG, 1);
                return false;
            }
            if (person(f.state()).get("work").getAsInt() != 11) {
                f.colony.tick(); assertBalance(context, f); return false;
            }
            IOException prior = failures.get();
            context.assertTrue(prior == null, "A genuine chunk-save error was already present before failure injection");
            boolean failed = false;
            failures.set(new IOException("Injected agent " + (placement ? "placement" : "withdrawal") + " checkpoint failure"));
            try { f.colony.tick(); }
            catch (IOException expected) { failed = true; }
            finally { failures.set(prior); }
            context.assertTrue(failed, "Native action did not report the injected durable-world checkpoint failure");
            var pending = WorldTransactionStore.open(f.file);
            context.assertTrue(!pending.pending().isEmpty(), "Interrupted action lost its pending write-ahead changes");
            context.assertTrue(placement ? context.getWorld().getBlockState(target).isOf(Blocks.OAK_LOG) : stock(f, LOG) == 0,
                    "Injected failure did not occur after the native block/inventory write");
            var expected = pending.state(); expected.addProperty("paused", true);
            // Do not close/save the failed instance: WAL after-images are the only recovery authority.
            f.colony.residents().forEach(net.minecraft.entity.Entity::discard);
            f.colony = LiveSettlement.open(context.getWorld().getServer(), f.file);
            context.assertTrue(expected.equals(f.state()) && WorldTransactionStore.open(f.file).pending().isEmpty(),
                    "Recovery did not checkpoint the exact committed after-state");
            assertBalance(context, f);
            f.reopenExact();
            if (placement) {
                context.assertTrue(context.getWorld().getBlockState(target).isOf(Blocks.OAK_LOG) && cargo(f, LOG) == 0
                                && count(f.state(), "consumed", LOG) == 1 && f.state().getAsJsonArray("agentBlocks").size() == 1,
                        "Placement recovery lost its block, refunded material or duplicated its ownership entry");
            } else context.assertTrue(stock(f, LOG) == 0 && cargo(f, LOG) == 1 && count(f.state(), "consumed", LOG) == 0,
                    "Withdrawal recovery lost, consumed or duplicated the one real starting log");
            context.assertTrue(person(f.state()).get("agentSequence").getAsLong() == sequence[0] && idle(f),
                    "Recovery changed accepted sequence or left a completed action running");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 300)
    public void cancellationOccupiedPlacementAndLostWorkbenchRetainAllUnspentMaterials(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-production-cancel");
        f.prepare(state -> { startingCargo(state, LOG, 1); startingCargo(state, PLANKS, 3); });
        var site = f.start.west(2); var unsupported = f.start.east(2).up(2); var bench = f.start.east(2);
        int[] phase = {0}; long[] sequence = {0}, until = {0};
        run(context, f, 290, () -> {
            f.colony.tick(); assertBalance(context, f);
            if (phase[0] == 0) {
                sequence[0] = accept(context, f, Kind.CRAFT, null, PLANKS, 1); phase[0] = 1;
            } else if (phase[0] == 1) {
                if (person(f.state()).get("work").getAsInt() < 5) return false;
                sequence[0] = accept(context, f, Kind.CANCEL, null, null, 0);
                feedback(context, f, sequence[0], "CANCELLED");
                assertUnspent(context, f);
                phase[0] = 2;
            } else if (phase[0] == 2) {
                sequence[0] = accept(context, f, Kind.PLACE, site, LOG, 1); phase[0] = 3;
            } else if (phase[0] == 3) {
                if (person(f.state()).get("work").getAsInt() < 2) return false;
                context.getWorld().setBlockState(site, Blocks.STONE.getDefaultState()); phase[0] = 4;
            } else if (phase[0] == 4) {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "CANCELLED"); assertUnspent(context, f);
                context.assertTrue(context.getWorld().getBlockState(site).isOf(Blocks.STONE), "Late placement conflict overwrote the existing block");
                reject(context, f, Kind.PLACE, site, LOG, 1, null);
                reject(context, f, Kind.PLACE, unsupported, LOG, 1, null);
                context.assertTrue(context.getWorld().getBlockState(unsupported).isAir(), "Unsupported placement created a floating block");
                context.getWorld().setBlockState(bench, Blocks.CRAFTING_TABLE.getDefaultState());
                phase[0] = 5;
            } else if (phase[0] == 5) {
                sequence[0] = accept(context, f, Kind.CRAFT, bench, SLAB, 1); phase[0] = 6;
            } else if (phase[0] == 6) {
                if (person(f.state()).get("work").getAsInt() < 5) return false;
                context.getWorld().setBlockState(bench, Blocks.AIR.getDefaultState()); phase[0] = 7;
            } else if (phase[0] == 7) {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "CANCELLED"); assertUnspent(context, f);
                until[0] = f.state().get("tick").getAsLong() + 25; phase[0] = 8;
            } else {
                context.assertTrue(idle(f), "Cancelled production triggered a replacement task"); assertUnspent(context, f);
                if (f.state().get("tick").getAsLong() < until[0]) return false;
                f.reopenExact(); assertUnspent(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 300)
    public void craftOutputCapacityCountsAllCargoAndAcceptsAnExactSixtyFourItemResult(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-craft-output-cap");
        f.prepare(state -> { startingCargo(state, LOG, 1); startingCargo(state, BERRY, 61); });
        actions(context, f, 290, List.of(
                rejection(Kind.CRAFT, null, PLANKS, 1, "CARGO_FULL"),
                action(Kind.DEPOSIT, f.barrel, null, 0, () -> context.assertTrue(stock(f, LOG) == 1 && stock(f, BERRY) == 61,
                        "Explicit deposit did not preserve the prepared starting materials")),
                action(Kind.WITHDRAW, f.barrel, LOG, 1, () -> { }),
                action(Kind.WITHDRAW, f.barrel, BERRY, 60, () -> context.assertTrue(cargo(f, LOG) == 1 && cargo(f, BERRY) == 60,
                        "Capacity fixture did not hold exactly 61 pre-craft items")),
                action(Kind.CRAFT, null, PLANKS, 1, () -> context.assertTrue(cargo(f, LOG) == 0 && cargo(f, PLANKS) == 4
                                && cargo(f, BERRY) == 60 && stock(f, BERRY) == 1,
                        "Exact-capacity craft did not finish with 64 carried items and one berry still in the barrel"))
        ), () -> {
            context.assertTrue(count(f.state(), "consumed", LOG) == 1 && count(f.state(), "crafted", PLANKS) == 4
                            && count(f.state(), "consumed", BERRY) == 0, "Craft overflow rejection or idle policy spent extra materials");
            f.reopenExact();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 180)
    public void withdrawalPreservesNamedAndWornStacksAndAcceptsOrdinaryItems(TestContext context) throws Exception {
        var named = new ItemStack(Items.OAK_LOG, 2);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Keep this original name"));
        var worn = new ItemStack(Items.WOODEN_AXE); worn.setDamage(17);
        var f = new Fixture(context, "agent-withdraw-components", named, worn, new ItemStack(Items.OAK_PLANKS, 2));
        actions(context, f, 170, List.of(
                cancelled(Kind.WITHDRAW, f.barrel, LOG, 1, () -> context.assertTrue(stock(f, LOG) == 2 && cargo(f, LOG) == 0,
                        "Unavailable plain-log withdrawal stripped a custom name")),
                cancelled(Kind.WITHDRAW, f.barrel, "minecraft:wooden_axe", 1, () -> context.assertTrue(stock(f, "minecraft:wooden_axe") == 1
                                && cargo(f, "minecraft:wooden_axe") == 0,
                        "Unavailable plain-tool withdrawal reset tool durability")),
                action(Kind.WITHDRAW, f.barrel, PLANKS, 1, () -> context.assertTrue(stock(f, PLANKS) == 1 && cargo(f, PLANKS) == 1,
                        "Ordinary plain stack could not be transferred after component-bearing stacks were rejected"))
        ), () -> {
            var barrel = f.inventory();
            context.assertTrue(barrel.getStack(0).getCount() == 2
                            && Text.literal("Keep this original name").equals(barrel.getStack(0).get(DataComponentTypes.CUSTOM_NAME))
                            && barrel.getStack(1).isOf(Items.WOODEN_AXE) && barrel.getStack(1).getDamage() == 17
                            && cargo(f, LOG) == 0 && cargo(f, "minecraft:wooden_axe") == 0,
                    "Rejected withdrawal flattened or replaced the original name/durability components");
            f.reopenExact();
            context.assertTrue(f.inventory().getStack(1).getDamage() == 17,
                    "Disk reopen replaced the rejected worn tool with a new one");
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 120)
    public void foreignWorldLeaseRejectsOrCancelsPlacementWithoutSpendingCargoOrPausingColony(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-placement-foreign-lease");
        f.prepare(state -> startingCargo(state, LOG, 1));
        var target = f.start.west(2);
        String owner = "agent-test-foreign-" + UUID.randomUUID();
        long[] sequence = {0};
        run(context, f, 110, () -> {
            if (sequence[0] == 0) {
                f.colony.tick();
                WorldMutationProtection.bind(context.getWorld(), target, owner);
                try {
                    reject(context, f, Kind.PLACE, target, LOG, 1, "PLACEMENT_UNAVAILABLE");
                    context.assertTrue(WorldMutationProtection.isProtected(context.getWorld(), target)
                                    && !f.state().get("paused").getAsBoolean(),
                            "Refused placement stole a foreign world lease or paused its colony");
                } finally { WorldMutationProtection.release(context.getWorld(), owner); }
                sequence[0] = accept(context, f, Kind.PLACE, target, LOG, 1);
                return false;
            }
            if (person(f.state()).get("work").getAsInt() < 11) {
                f.colony.tick(); assertBalance(context, f); return false;
            }
            // Acquire a foreign lease after acceptance, immediately before the real completion tick.
            WorldMutationProtection.bind(context.getWorld(), target, owner);
            try {
                f.colony.tick();
                feedback(context, f, sequence[0], "CANCELLED");
                context.assertTrue(!f.state().get("paused").getAsBoolean() && cargo(f, LOG) == 1
                                && count(f.state(), "consumed", LOG) == 0
                                && f.state().getAsJsonArray("agentBlocks").isEmpty()
                                && context.getWorld().getBlockState(target).isAir()
                                && WorldMutationProtection.isProtected(context.getWorld(), target),
                        "Late foreign ownership conflict spent material, stole the lease, placed a block or paused the colony");
                assertBalance(context, f);
            } finally { WorldMutationProtection.release(context.getWorld(), owner); }
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 200)
    public void paidWorkbenchLosingItsRealGroundCancelsCraftAndRetainsIngredients(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-paid-bench-support", new ItemStack(Items.CRAFTING_TABLE), new ItemStack(Items.OAK_PLANKS, 3));
        var bench = f.start.west(2);
        int[] phase = {0}; long[] sequence = {0};
        run(context, f, 190, () -> {
            f.colony.tick(); assertBalance(context, f);
            if (phase[0] == 0) {
                sequence[0] = accept(context, f, Kind.WITHDRAW, f.barrel, TABLE, 1); phase[0] = 1;
            } else if (phase[0] == 1) {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "COMPLETED");
                sequence[0] = accept(context, f, Kind.WITHDRAW, f.barrel, PLANKS, 3); phase[0] = 2;
            } else if (phase[0] == 2) {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "COMPLETED");
                sequence[0] = accept(context, f, Kind.PLACE, bench, TABLE, 1); phase[0] = 3;
            } else if (phase[0] == 3) {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "COMPLETED");
                context.assertTrue(context.getWorld().getBlockState(bench).isOf(Blocks.CRAFTING_TABLE)
                                && context.getWorld().getBlockState(bench.down()).isSolidBlock(context.getWorld(), bench.down())
                                && cargo(f, TABLE) == 0 && count(f.state(), "consumed", TABLE) == 1
                                && f.state().getAsJsonArray("agentBlocks").size() == 1,
                        "Workbench was not really withdrawn, paid, placed and recorded on solid ground");
                sequence[0] = accept(context, f, Kind.CRAFT, bench, SLAB, 1); phase[0] = 4;
            } else if (phase[0] == 4) {
                if (person(f.state()).get("work").getAsInt() < 5) return false;
                context.getWorld().setBlockState(bench.down(), Blocks.AIR.getDefaultState()); phase[0] = 5;
            } else {
                if (!idle(f)) return false;
                feedback(context, f, sequence[0], "CANCELLED");
                context.assertTrue(!f.state().get("paused").getAsBoolean()
                                && context.getWorld().getBlockState(bench).isOf(Blocks.CRAFTING_TABLE)
                                && context.getWorld().getBlockState(bench.down()).isAir()
                                && cargo(f, PLANKS) == 3 && cargo(f, SLAB) == 0
                                && count(f.state(), "consumed", PLANKS) == 0 && count(f.state(), "crafted", SLAB) == 0
                                && count(f.state(), "consumed", TABLE) == 1 && f.state().getAsJsonArray("agentBlocks").size() == 1,
                        "Unsupported paid station completed its recipe, refunded its block or lost unspent ingredients");
                f.reopenExact(); assertBalance(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 180)
    public void unpaidFutureShelterCellDoesNotClaimAnOrdinaryStoneSupport(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-unpaid-plan-support");
        var support = unpaidShelterFoot(f);
        var target = support.up();
        var originalPlan = f.state().getAsJsonArray("shelterBlocks").deepCopy();
        // Explicit native fixture foundation in an unpaid future log cell, not a Genesis construction.
        context.getWorld().setBlockState(support, Blocks.STONE.getDefaultState());
        f.prepare(state -> {
            startingCargo(state, LOG, 1);
            positionBeforeFirstAction(state, support.west(2));
        });
        actions(context, f, 170, List.of(
                action(Kind.PLACE, target, LOG, 1, () -> {
                    context.assertTrue(context.getWorld().getBlockState(target).isOf(Blocks.OAK_LOG)
                                    && context.getWorld().getBlockState(support).isOf(Blocks.STONE)
                                    && count(f.state(), "consumed", LOG) == 1 && cargo(f, LOG) == 0,
                            "Unpaid blueprint prevented a paid log from using its real ordinary stone support");
                })
        ), () -> {
            var state = f.state();
            var paid = state.getAsJsonArray("agentBlocks");
            context.assertTrue(state.getAsJsonArray("built").isEmpty()
                            && state.getAsJsonArray("developmentBuilt").isEmpty()
                            && originalPlan.equals(state.getAsJsonArray("shelterBlocks"))
                            && paid.size() == 1 && paid.get(0).getAsJsonObject().get("block").getAsString().equals(LOG),
                    "Independent placement adopted the unpaid legacy blueprint or its stone foundation");
            var recorded = paid.get(0).getAsJsonObject().getAsJsonObject("position");
            context.assertTrue(recorded.get("x").getAsInt() == target.getX()
                            && recorded.get("y").getAsInt() == target.getY()
                            && recorded.get("z").getAsInt() == target.getZ(),
                    "Paid construction record identifies the fixture support instead of the placed log");
            f.reopenExact(); assertBalance(context, f);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_production", tickLimit = 180)
    public void unpaidFutureShelterCellDoesNotClaimANativeCraftingTable(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-unpaid-plan-native-table");
        var bench = unpaidShelterFoot(f);
        var originalPlan = f.state().getAsJsonArray("shelterBlocks").deepCopy();
        // This ordinary native fixture table replaces no paid block and is never added to agentBlocks.
        context.getWorld().setBlockState(bench, Blocks.CRAFTING_TABLE.getDefaultState());
        f.prepare(state -> {
            startingCargo(state, PLANKS, 3);
            positionBeforeFirstAction(state, bench.west(2));
        });
        actions(context, f, 170, List.of(
                action(Kind.CRAFT, bench, SLAB, 1, () -> context.assertTrue(cargo(f, PLANKS) == 0 && cargo(f, SLAB) == 6
                                && count(f.state(), "consumed", PLANKS) == 3 && count(f.state(), "crafted", SLAB) == 6,
                        "A real native table in an unpaid future log cell did not execute its paid slab recipe"))
        ), () -> {
            var state = f.state();
            context.assertTrue(context.getWorld().getBlockState(bench).isOf(Blocks.CRAFTING_TABLE)
                            && state.getAsJsonArray("agentBlocks").isEmpty()
                            && state.getAsJsonArray("built").isEmpty()
                            && state.getAsJsonArray("developmentBuilt").isEmpty()
                            && originalPlan.equals(state.getAsJsonArray("shelterBlocks"))
                            && count(state, "initialItems", TABLE) == 0 && count(state, "consumed", TABLE) == 0
                            && count(state, "crafted", TABLE) == 0,
                    "Crafting at an ordinary native table fabricated payment or adopted an unpaid blueprint cell");
            f.reopenExact(); assertBalance(context, f);
        });
    }

    private static BlockPos unpaidShelterFoot(Fixture f) {
        if (!f.state().getAsJsonArray("built").isEmpty() || !f.state().getAsJsonArray("agentBlocks").isEmpty())
            throw new IllegalStateException("Unpaid-plan fixture already contains paid construction");
        var world = f.context.getWorld();
        for (var entry : f.state().getAsJsonArray("shelterBlocks")) {
            var cell = entry.getAsJsonObject();
            var pos = new BlockPos(cell.get("x").getAsInt(), cell.get("y").getAsInt(), cell.get("z").getAsInt());
            if (pos.getY() == f.barrel.getY() && world.getBlockState(pos).isAir()
                    && world.getBlockState(pos.up()).isAir()
                    && world.getBlockState(pos.down()).isSolidBlock(world, pos.down())
                    && dev.genesis.fabric.live.LiveEcology.walkable(world, pos.west(2))) return pos;
        }
        throw new IllegalStateException("Prepared settlement has no unpaid ground-level shelter cell with a clear approach");
    }

    private static void positionBeforeFirstAction(JsonObject state, BlockPos feet) {
        // Initial physical coordinates only; no entity is teleported while any action is running.
        person(state).addProperty("x", feet.getX() + 0.5);
        person(state).addProperty("y", (double) feet.getY());
        person(state).addProperty("z", feet.getZ() + 0.5);
    }

    private static void assertUnspent(TestContext context, Fixture f) {
        context.assertTrue(cargo(f, LOG) == 1 && cargo(f, PLANKS) == 3 && cargo(f, SLAB) == 0
                        && f.state().getAsJsonObject("crafted").size() == 0
                        && f.state().getAsJsonObject("consumed").size() == 0
                        && f.state().getAsJsonArray("agentBlocks").isEmpty(),
                "Cancelled/rejected crafting or placement spent, refunded or duplicated initial carried materials");
    }

    private record Action(Kind kind, BlockPos target, String resource, int count, boolean accepted, String reason, Checked after) { }
    private static Action action(Kind kind, BlockPos target, String resource, int count, Checked after) {
        return new Action(kind, target, resource, count, true, null, after);
    }
    private static Action rejection(Kind kind, BlockPos target, String resource, int count, String reason) {
        return new Action(kind, target, resource, count, false, reason, () -> { });
    }
    private static Action cancelled(Kind kind, BlockPos target, String resource, int count, Checked after) {
        return new Action(kind, target, resource, count, true, "CANCELLED", after);
    }

    /** Delays are actual native ticks; completed requests never automatically trigger the next request. */
    private static void actions(TestContext context, Fixture f, int timeout, List<Action> requests, Checked finished) {
        int[] index = {0}; long[] accepted = {0}, idleUntil = {0};
        run(context, f, timeout, () -> {
            f.colony.tick(); assertBalance(context, f);
            if (accepted[0] > 0) {
                if (!idle(f)) return false;
                feedback(context, f, accepted[0], requests.get(index[0]).reason == null ? "COMPLETED" : requests.get(index[0]).reason);
                requests.get(index[0]).after.run();
                accepted[0] = 0; index[0]++;
                idleUntil[0] = context.getWorld().getTime() + (index[0] == requests.size() ? 25 : 3);
                return false;
            }
            context.assertTrue(idle(f), "No controller request is active, but the resident started another task");
            if (context.getWorld().getTime() < idleUntil[0]) return false;
            if (index[0] == requests.size()) { finished.run(); assertBalance(context, f); return true; }
            var request = requests.get(index[0]);
            if (request.accepted) accepted[0] = accept(context, f, request.kind, request.target, request.resource, request.count);
            else {
                reject(context, f, request.kind, request.target, request.resource, request.count, request.reason);
                request.after.run(); index[0]++; idleUntil[0] = context.getWorld().getTime() + 1;
            }
            return false;
        });
    }

    private static long accept(TestContext context, Fixture f, Kind kind, BlockPos target, String resource, int count) throws IOException {
        var view = f.observe(target);
        var request = intent(view, kind, target, resource, count);
        var result = f.colony.submitAgent(ID, request);
        context.assertTrue(result.accepted() && result.sequence() == view.nextSequence(),
                "Prepared " + kind + " request was rejected: " + result);
        f.lastAccepted = request;
        return result.sequence();
    }

    private static void reject(TestContext context, Fixture f, Kind kind, BlockPos target, String resource, int count, String reason) throws IOException {
        var view = f.observe(target); var before = f.state(); var stockBefore = inventoryCounts(f);
        var result = f.colony.submitAgent(ID, intent(view, kind, target, resource, count));
        context.assertTrue(!result.accepted() && (reason == null || result.reason().equals(reason))
                        && before.equals(f.state()) && stockBefore.equals(inventoryCounts(f)),
                "Invalid " + kind + " request was accepted, changed resources/state or reported the wrong rejection: " + result);
    }

    private static Intent intent(Observation view, Kind kind, BlockPos target, String resource, int count) {
        return resource == null ? new Intent(view.token(), view.nextSequence(), kind, target == null ? null : position(target))
                : new Intent(view.token(), view.nextSequence(), kind, target == null ? null : position(target), resource, count);
    }

    private static void feedback(TestContext context, Fixture f, long sequence, String status) {
        var view = f.observe(null);
        context.assertTrue(view.feedback().source().equals("AGENT") && view.feedback().sequence() == sequence
                        && view.feedback().status().equals(status) && view.activeTask().equals("IDLE")
                        && person(f.state()).get("agentCount").getAsInt() == 0,
                "Action did not finish with the expected isolated feedback: " + view.feedback() + ", task=" + view.activeTask());
    }

    private static void assertBalance(TestContext context, Fixture f) {
        var state = f.state(); var actual = inventoryCounts(f); var expected = new HashMap<String, Integer>();
        for (String category : List.of("initialItems", "produced", "crafted", "imported"))
            state.getAsJsonObject(category).entrySet().forEach(entry -> expected.merge(entry.getKey(), entry.getValue().getAsInt(), Integer::sum));
        for (String category : List.of("consumed", "exported"))
            state.getAsJsonObject(category).entrySet().forEach(entry -> actual.merge(entry.getKey(), entry.getValue().getAsInt(), Integer::sum));
        for (var entry : state.getAsJsonArray("residents"))
            entry.getAsJsonObject().getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
        actual.entrySet().removeIf(entry -> entry.getValue() == 0); expected.entrySet().removeIf(entry -> entry.getValue() == 0);
        context.assertTrue(expected.equals(actual), "Physical production balance differs: expected=" + expected + ", actual=" + actual);
    }

    private static Map<String, Integer> inventoryCounts(Fixture f) {
        var result = new HashMap<String, Integer>(); var barrel = f.inventory();
        for (int slot = 0; slot < barrel.size(); slot++) {
            var stack = barrel.getStack(slot);
            if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        return result;
    }
    private static int stock(Fixture f, String item) { return inventoryCounts(f).getOrDefault(item, 0); }
    private static int cargo(Fixture f, String item) { return count(person(f.state()), "cargo", item); }
    private static int count(JsonObject state, String category, String item) {
        var values = state.getAsJsonObject(category); return values.has(item) ? values.get(item).getAsInt() : 0;
    }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static boolean idle(Fixture f) { return person(f.state()).get("task").getAsString().equals("IDLE"); }
    private static Position position(BlockPos pos) { return new Position(pos.getX(), pos.getY(), pos.getZ()); }
    private static void startingCargo(JsonObject state, String item, int count) {
        // Explicit fixture supplies are recorded as initialItems, never fabricated as harvested/crafted production.
        var initial = state.getAsJsonObject("initialItems");
        initial.addProperty(item, (initial.has(item) ? initial.get(item).getAsInt() : 0) + count);
        person(state).getAsJsonObject("cargo").addProperty(item, count);
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Tick action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Agent production timed out: " + f.colony.status() + " | " + person(f.state()));
            f.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel, start; final Path file;
        LiveSettlement colony; Intent lastAccepted; boolean closed;

        Fixture(TestContext context, String name, ItemStack... startingStacks) throws IOException {
            this.context = context; barrel = SettlementFixture.prepare(context); start = barrel.south(2);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            for (int slot = 0; slot < startingStacks.length; slot++) inventory().setStack(slot, startingStacks[slot].copy());
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 1, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", "gametest-production");
                colony.residents().getFirst().refreshPositionAndAngles(start.getX() + 0.5, start.getY(), start.getZ() + 0.5, 0, 0);
                colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        JsonObject state() { return colony.snapshot(); }
        BarrelBlockEntity inventory() { return (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel); }
        Observation observe(BlockPos target) {
            return colony.observeAgent(ID, target == null ? List.of() : List.of(position(target)));
        }
        void prepare(Consumer<JsonObject> edit) throws IOException {
            try {
                colony.close(); var journal = WorldTransactionStore.open(file); var state = journal.state();
                edit.accept(state); journal.updateState(state);
                colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        void reopenExact() throws IOException {
            colony.close(); var saved = WorldTransactionStore.open(file).state(); saved.addProperty("paused", true);
            colony = LiveSettlement.open(context.getWorld().getServer(), file);
            context.assertTrue(saved.equals(state()), "Disk reopen changed production progress, cargo, controller or placement ledger");
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (!closed) { closed = true; colony.close(); } }
    }
}
