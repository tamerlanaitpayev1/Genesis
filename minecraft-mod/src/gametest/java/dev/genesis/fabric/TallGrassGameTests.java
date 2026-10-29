package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveFarming;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LiveResourceIndex;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.TallPlantBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Native vanilla loot may be zero. Fixtures and fault injection are not a natural survival trial. */
public final class TallGrassGameTests implements FabricGameTest {
    private static final String SEED = "minecraft:wheat_seeds";

    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void plannerTreatsIntactTallGrassAsOneReservedAndLoadedResource(TestContext context) {
        BlockPos anchor = SettlementFixture.prepare(context), lower = anchor.east(5);
        var world = context.getWorld();
        tall(context, lower);
        context.assertTrue(LiveFarming.seedGrass(world.getBlockState(lower))
                        && !LiveFarming.seedGrass(world.getBlockState(lower.up())), "Both halves were indexable resources");
        context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of()).orElseThrow().equals(lower),
                "Intact tall grass was not found through its lower half");
        for (BlockPos excluded : Set.of(lower, lower.up())) {
            context.assertTrue(LiveFarming.findSeedGrass(world, anchor, 24, Set.of(excluded)).isEmpty()
                            && LiveFarming.planSeedGrass(world, lower, null, Set.of(excluded)).isEmpty(),
                    "Reservation of one half did not protect the entire plant");
        }
        context.assertTrue(LiveFarming.planSeedGrass(world, lower.up(), null).isEmpty(), "Upper half offered a second loot roll");
        String owner = "tall-grass-protection-" + UUID.randomUUID();
        try {
            WorldMutationProtection.bind(world, lower.up(), owner);
            context.assertTrue(LiveFarming.planSeedGrass(world, lower, null).isEmpty()
                            && LiveFarming.findSeedGrass(world, anchor, 24, Set.of()).isEmpty(),
                    "Pending ownership of the upper half was bypassed");
        } finally { WorldMutationProtection.release(world, owner); }
        // Forced-state writes deliberately leave malformed fixtures for validation; normal
        // neighbour updates would remove a dangling half before the planner observed it.
        world.setBlockState(lower.up(), Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        context.assertTrue(LiveFarming.planSeedGrass(world, lower, null).isEmpty(), "Dangling lower half was harvested");
        world.setBlockState(lower.up(), Blocks.TALL_GRASS.getDefaultState()
                .with(TallPlantBlock.HALF, DoubleBlockHalf.LOWER), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        context.assertTrue(LiveFarming.planSeedGrass(world, lower, null).isEmpty(), "Wrong counterpart half was accepted");
        world.setBlockState(lower.up(), Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        world.setBlockState(lower, Blocks.SHORT_GRASS.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        context.assertTrue(LiveFarming.planSeedGrass(world, lower, null).orElseThrow().changes().size() == 1,
                "Existing short-grass harvesting changed into a two-cell operation");
        BlockPos remote = anchor.add(1_000_000, 0, 1_000_000);
        context.assertTrue(!world.isChunkLoaded(remote) && LiveFarming.planSeedGrass(world, remote, null).isEmpty()
                        && !world.isChunkLoaded(remote), "Planning loaded a remote chunk");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 120)
    public void resourceIndexCountsOnlyLowerHalfAndRechecksItsCounterpart(TestContext context) {
        BlockPos anchor = SettlementFixture.prepare(context), lower = anchor.east(5);
        tall(context, lower);
        var index = new LiveResourceIndex();
        index.configure(context.getWorld(), Set.of(anchor));
        var budget = PerformanceConfig.low().createBudget();
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            budget.reset(); index.advance(budget);
            if (!index.firstPassComplete()) return;
            context.assertTrue(index.observedCounts(anchor).get(LiveResourceIndex.Kind.SEED_GRASS) == 1,
                    "Index counted both halves or omitted tall grass");
            try (var ignored = index.activate()) {
                context.assertTrue(LiveFarming.findSeedGrass(context.getWorld(), anchor, 24, Set.of()).orElseThrow().equals(lower),
                        "Active bounded index could not find tall grass");
                context.getWorld().setBlockState(lower.up(), Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                context.assertTrue(LiveFarming.findSeedGrass(context.getWorld(), anchor, 24, Set.of(), pos -> {
                    throw new AssertionError("Incomplete stale observation reached an expensive path probe");
                }).isEmpty(), "Stale indexed lower half hid a missing upper half");
            }
            done[0] = true; context.complete();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void sampledLootSurvivesPartialNativeWriteAndRepeatedDiskJournalRecovery(TestContext context) throws IOException {
        BlockPos lower = SettlementFixture.prepare(context).east(5);
        tall(context, lower);
        var world = context.getWorld();
        var plan = LiveFarming.planSeedGrass(world, lower, null).orElseThrow();
        int seeds = plan.yields().stream().mapToInt(ItemStack::getCount).sum();
        context.assertTrue(seeds <= 1 && plan.yields().stream().allMatch(stack -> stack.isOf(Items.WHEAT_SEEDS))
                        && plan.changes().size() == 2, "Tall plant sampled more than one native seed roll");
        context.assertTrue(world.getBlockState(lower).isOf(Blocks.TALL_GRASS)
                        && world.getBlockState(lower.up()).isOf(Blocks.TALL_GRASS), "Planning mutated either half");
        Path path = journal(context, "tall-grass-partial-write");
        var before = new JsonObject(); before.addProperty("sampledSeeds", 0);
        var after = new JsonObject(); after.addProperty("sampledSeeds", seeds);
        after.addProperty("harvests", 1);
        var store = WorldTransactionStore.create(path, before);
        Map<String, BlockPos> positions = new LinkedHashMap<>();
        var changes = plan.changes().stream().map(change -> {
            String key = change.position().toShortString(); positions.put(key, change.position());
            return new WorldTransactionStore.Change(key, change.before().toString(), change.after().toString());
        }).toList();
        boolean[] fail = {true}; int[] writes = {0};
        var access = new WorldTransactionStore.WorldAccess() {
            public String read(String key) { return world.getBlockState(positions.get(key)).toString(); }
            public void write(String key, String value) throws IOException {
                if (!value.equals(Blocks.AIR.getDefaultState().toString())) throw new IOException("Unexpected test value");
                world.setBlockState(positions.get(key), Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
                writes[0]++;
                if (fail[0]) { fail[0] = false; throw new IOException("Injected interruption after first native block write"); }
            }
            // This checks real block mutation plus disk-journal replay, not a Minecraft server restart.
            public void flush() { }
        };
        try {
            store.transact(after, changes, access);
            throw new AssertionError("Expected injected interruption did not occur");
        } catch (IOException expected) {
            context.assertTrue(expected.getMessage().equals("Injected interruption after first native block write"),
                    "Unexpected failure replaced the intended partial write");
        }
        var recovered = WorldTransactionStore.open(path);
        context.assertTrue(recovered.pending().size() == 2 && recovered.state().equals(after) && writes[0] == 1,
                "Interrupted harvest did not preserve both halves and the one sampled result");
        recovered.recover(access);
        int appliedWrites = writes[0];
        WorldTransactionStore.open(path).recover(access);
        recovered.checkpoint(access);
        var checkpoint = WorldTransactionStore.open(path);
        checkpoint.recover(access);
        context.assertTrue(checkpoint.pending().isEmpty() && checkpoint.state().equals(after) && writes[0] == appliedWrites,
                "Repeated replay wrote or sampled a second harvest");
        context.assertTrue(world.getBlockState(lower).isAir() && world.getBlockState(lower.up()).isAir(),
                "Recovery left a ghost tall-grass half");
        noLooseSeeds(context, lower);
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 2600)
    public void residentHarvestsTallPairsOnceThroughTaskInterruptionAndDiskReopen(TestContext context) throws IOException {
        SettlementFixture.prepare(context);
        BlockPos anchor = context.getAbsolutePos(new BlockPos(22, 1, 24));
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        Set<BlockPos> plants = Set.of(anchor.east(17), anchor.east(20));
        plants.forEach(pos -> tall(context, pos));
        Path path = journal(context, "tall-grass-resident");
        LiveSettlement[] colony = {LiveSettlement.create(world, anchor, 1, path)};
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        boolean[] done = {false}, interrupted = {false}, cargoReopened = {false};
        try {
            colony[0].setPerformanceRuntime(runtime);
            colony[0].setPaused(true);
            colony[0].configureNeeds(LiveNeeds.Profile.NATIVE_LONG); colony[0].develop(); colony[0].setPaused(false);
        } catch (IOException | RuntimeException | Error failure) { fail(colony[0], path, failure); throw failure; }
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                var person = colony[0].snapshot().getAsJsonArray("residents").get(0).getAsJsonObject();
                if (!interrupted[0] && person.get("task").getAsString().equals("SEEDS") && person.get("work").getAsInt() > 0) {
                    reopen(context, colony, path, runtime); interrupted[0] = true;
                }
                colony[0].tick();
                var state = colony[0].snapshot();
                int produced = count(state, "produced", SEED);
                int cargo = count(state.getAsJsonArray("residents").get(0).getAsJsonObject(), "cargo", SEED);
                long harvested = plants.stream().filter(pos -> world.getBlockState(pos).isAir()
                        && world.getBlockState(pos.up()).isAir()).count();
                long events = state.getAsJsonArray("history").asList().stream()
                        .filter(value -> value.getAsString().contains(" harvested SEEDS: ")).count();
                context.assertTrue(produced >= 0 && produced <= harvested && events == harvested,
                        "Tall plant removal or native loot was accounted more than once");
                context.assertTrue(produced == cargo + stock(context, anchor) && count(state, "consumed", SEED) == 0,
                        "Unplanted native seed balance changed");
                noLooseSeeds(context, anchor);
                if (!cargoReopened[0] && harvested > 0) {
                    reopen(context, colony, path, runtime); cargoReopened[0] = true;
                }
                if (harvested != plants.size() || cargo != 0) return;
                context.assertTrue(interrupted[0] && cargoReopened[0], "Native work did not cross both planned reopen boundaries");
                reopen(context, colony, path, runtime);
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException failure) {
                done[0] = true; fail(colony[0], path, failure); throw new RuntimeException(failure);
            } catch (RuntimeException | Error failure) {
                done[0] = true; fail(colony[0], path, failure); throw failure;
            }
        });
        context.runAtTick(2500, () -> {
            if (done[0]) return;
            done[0] = true;
            try { context.assertTrue(false, "Tall-grass native fixture stalled: " + colony[0].status()); }
            catch (RuntimeException | Error failure) { fail(colony[0], path, failure); throw failure; }
        });
    }

    private static void tall(TestContext context, BlockPos lower) {
        context.getWorld().setBlockState(lower, Blocks.TALL_GRASS.getDefaultState()
                .with(TallPlantBlock.HALF, DoubleBlockHalf.LOWER), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        context.getWorld().setBlockState(lower.up(), Blocks.TALL_GRASS.getDefaultState()
                .with(TallPlantBlock.HALF, DoubleBlockHalf.UPPER), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
    }

    private static Path journal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }

    private static int count(JsonObject state, String field, String item) {
        return state.getAsJsonObject(field).has(item) ? state.getAsJsonObject(field).get(item).getAsInt() : 0;
    }

    private static int stock(TestContext context, BlockPos anchor) {
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        int seeds = 0;
        for (int slot = 0; slot < barrel.size(); slot++) {
            var stack = barrel.getStack(slot);
            if (stack.isOf(Items.WHEAT_SEEDS)) seeds += stack.getCount();
            else context.assertTrue(stack.isEmpty(), "Grass fixture invented another item");
        }
        return seeds;
    }

    private static void reopen(TestContext context, LiveSettlement[] colony, Path path, PerformanceRuntime runtime) throws IOException {
        colony[0].close();
        var disk = WorldTransactionStore.open(path);
        context.assertTrue(disk.pending().isEmpty(), "Ordinary task checkpoint retained incomplete world changes");
        JsonObject saved = disk.state(); saved.addProperty("paused", true);
        colony[0] = LiveSettlement.open(context.getWorld().getServer(), path);
        context.assertTrue(colony[0].snapshot().equals(saved), "Disk reopen changed native task, cargo or sampled loot");
        colony[0].setPerformanceRuntime(runtime); colony[0].setPaused(false);
    }

    private static void noLooseSeeds(TestContext context, BlockPos anchor) {
        context.assertTrue(context.getWorld().getEntitiesByClass(ItemEntity.class, new Box(anchor).expand(25), item -> true).isEmpty(),
                "Journaled tall grass also spawned loose item drops");
    }

    private static void fail(LiveSettlement colony, Path path, Throwable failure) {
        try {
            var evidence = new JsonObject(); evidence.addProperty("failure", failure.toString());
            evidence.addProperty("scope", "Failed controlled tall-grass native GameTest, before cleanup");
            evidence.add("state", colony.snapshot());
            Files.writeString(path.resolveSibling(path.getFileName() + "-failure-" + UUID.randomUUID() + ".json"),
                    evidence.toString(), StandardOpenOption.CREATE_NEW);
        } catch (IOException | RuntimeException recording) { failure.addSuppressed(recording); }
        finally { try { colony.close(); } catch (IOException | RuntimeException close) { failure.addSuppressed(close); } }
    }
}
