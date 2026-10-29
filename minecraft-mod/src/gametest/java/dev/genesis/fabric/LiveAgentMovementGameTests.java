package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.WorldAgentProtocol.Intent;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveAgentMovement;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveSettlement;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.TallPlantBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.UUID;

/** Explicit physical intentions and declared fixture positions, not learned-policy quality evidence. */
public final class LiveAgentMovementGameTests implements FabricGameTest {
    private static final String ID = "resident-1";
    private static final int FLAGS = Block.NOTIFY_LISTENERS | Block.FORCE_STATE;

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 180)
    public void cardinalNearBoundaryDoesNotCountAsArrivalBeforeEnteringSelectedCell(TestContext context) throws Exception {
        exactBoundary(context, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 180)
    public void diagonalNearBoundaryDoesNotCountAsArrivalBeforeEnteringSelectedCell(TestContext context) throws Exception {
        exactBoundary(context, true);
    }

    private static void exactBoundary(TestContext context, boolean diagonal) throws Exception {
        var f = new Fixture(context, diagonal ? "move-diagonal-boundary" : "move-cardinal-boundary");
        // Explicit initial fractional pose is inside the old 0.9 arrival radius while still
        // occupying the neighbouring native cell. No movement is injected after setup.
        f.initialX = diagonal ? .99 : .95; f.initialZ = diagonal ? .99 : .5;
        BlockPos target = diagonal ? f.start.east().south() : f.start.east();
        boolean[] accepted = {false};
        run(context, f, 170, () -> {
            var body = f.body();
            if (!accepted[0]) {
                context.assertTrue(body.near(target, .9) && !body.getBlockPos().equals(target),
                        "Boundary fixture did not reproduce the old neighbouring-cell success radius");
                context.assertTrue(!LiveAgentMovement.reached(body, target), "Neighbouring cell was already called reached");
                f.accept(target); accepted[0] = true; return false;
            }
            if (!body.getBlockPos().equals(target)) {
                context.assertTrue(f.person().get("work").getAsInt() == 0
                                && f.person().get("actionResult").getAsString().equals("ACCEPTED"),
                        "MOVE accumulated completion work while its body remained outside the requested cell");
            }
            if (!f.person().get("task").getAsString().equals("IDLE")) return false;
            f.assertCompletedAt(target);
            f.assertEconomy();
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 340)
    public void actualMovementTraversesGrassFlowersAndTallGrassWithoutHarvestingThem(TestContext context) throws Exception {
        var f = new Fixture(context, "move-native-vegetation");
        BlockPos[] targets = {f.start.east(2), f.start.east(4), f.start.east(4).south(2)};
        BlockState[] plants = {Blocks.SHORT_GRASS.getDefaultState(), Blocks.DANDELION.getDefaultState(),
                Blocks.TALL_GRASS.getDefaultState().with(TallPlantBlock.HALF, DoubleBlockHalf.LOWER)};
        for (int i = 0; i < targets.length; i++) context.getWorld().setBlockState(targets[i], plants[i], FLAGS);
        BlockState upper = Blocks.TALL_GRASS.getDefaultState().with(TallPlantBlock.HALF, DoubleBlockHalf.UPPER);
        context.getWorld().setBlockState(targets[2].up(), upper, FLAGS);
        int[] next = {0}; boolean[] active = {false};
        run(context, f, 330, () -> {
            if (!active[0]) {
                context.assertTrue(LiveAgentMovement.walkableCell(context.getWorld(), targets[next[0]]),
                        "Harmless collision-free vegetation was excluded from native movement");
                f.accept(targets[next[0]]); active[0] = true; return false;
            }
            if (!f.person().get("task").getAsString().equals("IDLE")) return false;
            f.assertCompletedAt(targets[next[0]]);
            for (int i = 0; i < targets.length; i++) context.assertTrue(
                    context.getWorld().getBlockState(targets[i]).equals(plants[i]), "Walking replaced or harvested a plant");
            context.assertTrue(context.getWorld().getBlockState(targets[2].up()).equals(upper),
                    "Walking through tall grass removed its head cell");
            f.assertEconomy();
            if (++next[0] == targets.length) return true;
            active[0] = false; return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 100)
    public void unsafeFluidsHeadroomSupportAndUnloadedCellsStayUnavailable(TestContext context) throws Exception {
        var f = new Fixture(context, "move-unsafe-cells");
        BlockPos target = f.start.east(2);
        run(context, f, 90, () -> {
            var world = context.getWorld();
            for (BlockState hazard : new BlockState[]{Blocks.STONE.getDefaultState(), Blocks.WATER.getDefaultState(),
                    Blocks.LAVA.getDefaultState(), Blocks.FIRE.getDefaultState(), Blocks.WITHER_ROSE.getDefaultState(),
                    Blocks.SWEET_BERRY_BUSH.getDefaultState(), Blocks.POWDER_SNOW.getDefaultState()}) {
                world.setBlockState(target, hazard, FLAGS);
                context.assertTrue(!LiveAgentMovement.walkableCell(world, target), "Unsafe body cell admitted: " + hazard);
            }
            world.setBlockState(target, Blocks.AIR.getDefaultState(), FLAGS);
            world.setBlockState(target.up(), Blocks.STONE.getDefaultState(), FLAGS);
            context.assertTrue(!LiveAgentMovement.walkableCell(world, target), "Solid headroom was admitted");
            world.setBlockState(target.up(), Blocks.AIR.getDefaultState(), FLAGS);
            for (BlockState support : new BlockState[]{Blocks.AIR.getDefaultState(), Blocks.MAGMA_BLOCK.getDefaultState(),
                    Blocks.FARMLAND.getDefaultState(), Blocks.OAK_SLAB.getDefaultState()}) {
                world.setBlockState(target.down(), support, FLAGS);
                context.assertTrue(!LiveAgentMovement.walkableCell(world, target), "Unsafe/partial support admitted: " + support);
            }
            world.setBlockState(target.down(), Blocks.DIRT.getDefaultState(), FLAGS);
            world.setBlockState(target, Blocks.STONE.getDefaultState(), FLAGS);
            JsonObject before = f.colony.snapshot();
            var view = f.colony.observeAgent(ID, List.of(position(target)));
            var denied = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.MOVE, position(target)));
            context.assertTrue(!denied.accepted() && before.equals(f.colony.snapshot()),
                    "Blocked selected-cell request changed accepted history/resources");
            BlockPos remote = new BlockPos(29_000_000, target.getY(), 29_000_000);
            context.assertTrue(!world.isChunkLoaded(remote), "Remote fixture is unexpectedly loaded");
            context.assertTrue(!LiveAgentMovement.walkableCell(world, remote) && !f.body().moveToCell(remote, .6),
                    "Unloaded destination was treated as walkable or scheduled navigation");
            context.assertTrue(!world.isChunkLoaded(remote), "Movement eligibility loaded a remote chunk");
            f.assertEconomy(); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 120)
    public void acceptedMoveCancelsWhenSelectedCellBecomesBlockedWithoutClaimingArrival(TestContext context) throws Exception {
        var f = new Fixture(context, "move-changed-cell");
        BlockPos target = f.start.east(3);
        int[] phase = {0};
        run(context, f, 110, () -> {
            if (phase[0]++ == 0) {
                f.accept(target);
                // Explicit world intervention after acceptance, before the first movement step.
                context.getWorld().setBlockState(target, Blocks.STONE.getDefaultState(), FLAGS);
                return false;
            }
            context.assertTrue(f.person().get("task").getAsString().equals("IDLE")
                            && f.person().get("actionResult").getAsString().equals("CANCELLED")
                            && !f.body().getBlockPos().equals(target),
                    "A changed destination was reached, left running, or reported successful");
            var observation = f.colony.observeAgent(ID, List.of());
            var episode = observation.memory().episodes().getLast();
            context.assertTrue(episode.result().equals("CANCELLED"), "Memory recorded a fabricated successful arrival");
            context.assertTrue(observation.spatialMemory().lastProcessedSequence() == episode.sequence()
                            && observation.spatialMemory().cells().stream().noneMatch(cell -> cell.position().equals(position(target)))
                            && observation.spatialMemory().cells().stream().anyMatch(cell -> cell.position().equals(episode.after().position())),
                    "Cancelled MOVE remembered its blocked target instead of its actual native after-position");
            f.assertEconomy(); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 100)
    public void walkableVegetationBehindSolidOcclusionDoesNotGainMovementAuthority(TestContext context) throws Exception {
        var f = new Fixture(context, "move-hidden-vegetation");
        BlockPos target = f.start.east(3);
        run(context, f, 90, () -> {
            var world = context.getWorld();
            world.setBlockState(target, Blocks.SHORT_GRASS.getDefaultState(), FLAGS);
            for (int y = 0; y <= 2; y++) for (int z = -1; z <= 1; z++)
                world.setBlockState(f.start.east().add(0, y, z), Blocks.STONE.getDefaultState(), FLAGS);
            context.assertTrue(LiveAgentMovement.walkableCell(world, target),
                    "Hidden-cell fixture was not independently safe native vegetation");
            var before = f.colony.snapshot();
            var view = f.colony.observeAgent(ID, List.of(position(target)));
            context.assertTrue(view.blocks().stream().noneMatch(cell -> cell.position().equals(position(target))),
                    "Solid occlusion disclosed the target to the resident");
            var result = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.MOVE, position(target)));
            context.assertTrue(!result.accepted() && before.equals(f.colony.snapshot()),
                    "Native walkability bypassed the actual local observation capability");
            f.assertEconomy(); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 260)
    public void pendingMovePreservesExactTargetAcrossPauseAndDiskReopenThenActuallyArrives(TestContext context) throws Exception {
        var f = new Fixture(context, "move-pause-reopen");
        BlockPos target = f.start.east(4);
        int[] phase = {0};
        run(context, f, 250, () -> {
            if (phase[0] == 0) { f.accept(target); phase[0] = 1; return false; }
            if (phase[0] == 1) {
                context.assertTrue(f.person().get("task").getAsString().equals("AGENT_MOVE"),
                        "Four-block move unexpectedly finished before pause fixture");
                f.colony.setPaused(true);
                var pending = f.person().getAsJsonObject("agentExperience").deepCopy();
                long sequence = f.person().get("agentSequence").getAsLong();
                long tick = f.colony.snapshot().get("tick").getAsLong();
                f.colony.close();
                f.colony = LiveSettlement.open(context.getWorld().getServer(), f.file);
                f.colony.tick(); // Only paused projection refresh; no action progression.
                context.assertTrue(f.colony.snapshot().get("paused").getAsBoolean()
                                && f.colony.snapshot().get("tick").getAsLong() == tick
                                && f.person().get("agentSequence").getAsLong() == sequence
                                && f.person().getAsJsonObject("agentExperience").equals(pending)
                                && position(target).x() == f.person().getAsJsonObject("target").get("x").getAsInt()
                                && position(target).y() == f.person().getAsJsonObject("target").get("y").getAsInt()
                                && position(target).z() == f.person().getAsJsonObject("target").get("z").getAsInt(),
                        "Pause/disk reopen replaced the selected target or completed its pending evidence");
                f.assertEconomy(); f.colony.setPaused(false); phase[0] = 2; return false;
            }
            if (!f.person().get("task").getAsString().equals("IDLE")) return false;
            f.assertCompletedAt(target);
            context.assertTrue(f.person().get("agentSequence").getAsLong() == 1,
                    "Disk reopen or arrival created another intention");
            f.assertEconomy(); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_movement", tickLimit = 100)
    public void selectedCellNavigationKeepsTheExistingPathProbeBudget(TestContext context) throws Exception {
        var f = new Fixture(context, "move-path-budget");
        run(context, f, 90, () -> {
            var limits = new EnumMap<TickBudget.Kind, Integer>(TickBudget.Kind.class);
            for (var kind : TickBudget.Kind.values()) limits.put(kind, 1);
            var budget = new TickBudget(limits);
            budget.tryAcquire(TickBudget.Kind.PATH_PROBE);
            f.body().setPathBudget(budget);
            try {
                context.assertTrue(!f.body().moveToCell(f.start.east(2), .6) && f.body().pathDeferred()
                                && budget.used().get(TickBudget.Kind.PATH_PROBE) == 1,
                        "Selected-cell movement bypassed an exhausted path budget");
                budget.reset();
                context.assertTrue(f.body().moveToCell(f.start.east(2), .6)
                                && budget.used().get(TickBudget.Kind.PATH_PROBE) == 1,
                        "Valid loaded route did not use exactly one available path probe");
            } finally { f.body().freeze(); f.body().setPathBudget(null); }
            f.assertEconomy(); return true;
        });
    }

    private static Position position(BlockPos p) { return new Position(p.getX(), p.getY(), p.getZ()); }
    @FunctionalInterface private interface Step { boolean tick() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Step step) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                if (!f.advance()) return;
                if (step.tick()) { done[0] = true; f.close(); context.complete(); }
            } catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return;
            done[0] = true;
            var failure = new IllegalStateException("Explicit movement test timed out: " + f.colony.status() + " | " + f.person());
            f.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context;
        final BlockPos barrel, start;
        final Path file;
        final JsonObject initialEconomy;
        LiveSettlement colony;
        boolean ready, closed;
        double initialX = .5, initialZ = .5;

        Fixture(TestContext context, String name) throws IOException {
            this.context = context; barrel = SettlementFixture.prepare(context); start = barrel.south(3);
            var world = context.getWorld(); world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
            // Declared supplied inventory for conservation checks; none is earned by walking.
            inventory.setStack(0, new ItemStack(Items.SWEET_BERRIES, 3));
            inventory.setStack(1, new ItemStack(Items.OAK_LOG, 2));
            var directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(world, barrel, 1, file);
            try { colony.setPaused(true); colony.configureController("AGENT", "gametest-movement"); }
            catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
            initialEconomy = economy();
        }

        boolean advance() throws IOException {
            colony.tick();
            if (ready) return true;
            if (colony.residents().isEmpty()) return false;
            body().refreshPositionAndAngles(start.getX() + initialX, start.getY(), start.getZ() + initialZ, 0, 0);
            colony.setPaused(false); ready = true; return false;
        }
        LiveResident body() { return colony.residents().getFirst(); }
        JsonObject person() { return colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject(); }
        void accept(BlockPos target) throws IOException {
            var view = colony.observeAgent(ID, List.of(position(target)));
            context.assertTrue(view.blocks().stream().anyMatch(cell -> cell.position().equals(position(target))),
                    "Selected native cell was not actually observed");
            var result = colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.MOVE, position(target)));
            context.assertTrue(result.accepted(), "Explicit observed MOVE was rejected: " + result);
        }
        void assertCompletedAt(BlockPos target) throws IOException {
            context.assertTrue(person().get("actionResult").getAsString().equals("COMPLETED")
                            && body().getBlockPos().equals(target) && LiveAgentMovement.reached(body(), target),
                    "Successful movement did not place the native body inside its exact requested cell");
            var observation = colony.observeAgent(ID, List.of());
            var episode = observation.memory().episodes().getLast();
            context.assertTrue(episode.result().equals("COMPLETED") && episode.action().target().equals(position(target))
                            && episode.after() != null && episode.after().position().equals(position(target)),
                    "Completed personal memory differs from actual arrival/action target");
            context.assertTrue(!observation.spatialMemory().dead()
                            && observation.spatialMemory().ownerId().equals(ID)
                            && observation.spatialMemory().lastProcessedSequence() == episode.sequence()
                            && observation.spatialMemory().cells().stream().anyMatch(cell -> cell.position().equals(position(target))
                            && cell.lastSeenTick() == episode.after().tick() && cell.visitCount() == 1),
                    "Native arrival or disk reopen lost, duplicated, or invented its own spatial visit");
        }
        JsonObject economy() {
            var state = colony.snapshot(); var result = new JsonObject();
            for (String key : List.of("initialItems", "produced", "consumed", "crafted", "imported", "exported"))
                result.add(key, state.get(key).deepCopy());
            result.add("cargo", person().get("cargo").deepCopy()); result.add("tools", person().get("tools").deepCopy());
            return result;
        }
        void assertEconomy() {
            var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
            context.assertTrue(initialEconomy.equals(economy())
                            && inventory.getStack(0).isOf(Items.SWEET_BERRIES) && inventory.getStack(0).getCount() == 3
                            && inventory.getStack(1).isOf(Items.OAK_LOG) && inventory.getStack(1).getCount() == 2,
                    "Movement changed carried tools/items, the resource ledger or supplied barrel stacks");
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (!closed) { closed = true; colony.close(); } }
    }
}
