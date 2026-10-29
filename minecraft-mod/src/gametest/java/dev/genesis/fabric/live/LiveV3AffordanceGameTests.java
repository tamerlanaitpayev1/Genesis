package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentMovementV3;
import dev.genesis.core.agent.AgentSensorV3;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.CandidatePolicyV3;
import dev.genesis.core.agent.WorldAgentProtocol;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.TallPlantBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static dev.genesis.core.agent.WorldAgentProtocol.Kind.MOVE;

/** Native interface assertions with declared fixture weights/intents; no trained-policy quality claim. */
public final class LiveV3AffordanceGameTests implements FabricGameTest {
    private static final String ID = "resident-1";
    private static final int FLAGS = Block.NOTIFY_LISTENERS | Block.FORCE_STATE;

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 100)
    public void actualRuntimeV3ObservationUsesSharedGeometryWhileV2GeometryRemainsFrozen(TestContext context) throws IOException {
        var f = new Fixture(context, "runtime-sensor");
        var captured = new AtomicReference<WorldAgentProtocol.Observation>();
        boolean[] checked = {false};
        run(context, f, 90, () -> {
            if (f.runtime == null) {
                f.runtime = new LiveLocalAgentRuntime(f.colony, f.model, view -> {
                    captured.compareAndSet(null, view);
                    return f.model.decide(view);
                }, System::nanoTime);
                return false;
            }
            if (checked[0]) return f.runtime.workerTerminated();
            f.runtime.tick();
            var actual = captured.get();
            if (actual == null || !f.runtime.computationExited()) return false;
            f.runtime.close();
            var origin = actual.position();
            var shared = AgentSensorV3.targets(origin);
            context.assertTrue(shared.size() == 64 && shared.stream().distinct().count() == 64,
                    "Interior v3 request geometry is not exactly64 unique cells");
            context.assertTrue(actual.blocks().stream().allMatch(cell -> shared.contains(cell.position())),
                    "Actual runtime v3 worker received an unrequested/global cell");
            var expected = f.colony.observeAgent(ID, shared);
            context.assertTrue(actual.blocks().equals(expected.blocks()),
                    "Actual runtime observation differs from shared geometry through native loaded/visible filters");
            var diagonal = pos(f.start.add(1, 0, 1));
            var absentDiagonal = pos(f.start.add(2, 0, 2));
            var farCardinal = pos(f.start.east(4));
            var stepHead = pos(f.start.east().up(2));
            var radiusThree = pos(f.start.east(3));
            var frozen = LiveLocalAgentRuntime.sensorTargets(f.start);
            context.assertTrue(actual.blocks().stream().anyMatch(cell -> cell.position().equals(diagonal))
                            && actual.blocks().stream().anyMatch(cell -> cell.position().equals(farCardinal))
                            && actual.blocks().stream().anyMatch(cell -> cell.position().equals(stepHead))
                            && shared.contains(radiusThree) && frozen.contains(radiusThree)
                            && actual.blocks().stream().anyMatch(cell -> cell.position().equals(radiusThree))
                            && !shared.contains(pos(f.start.east(3).down())) && !shared.contains(pos(f.start.east(3).up()))
                            && !shared.contains(absentDiagonal) && !frozen.contains(absentDiagonal)
                            && frozen.contains(diagonal) && frozen.contains(farCardinal)
                            && !frozen.contains(stepHead) && frozen.size() == 64,
                    "Native v3 did not preserve near diagonals, far cardinal reach and step columns; or frozen v2 sensor was changed");
            context.assertTrue(actual.blocks().stream().anyMatch(cell -> cell.position().equals(pos(f.barrel)) && cell.blockId().equals("minecraft:barrel"))
                            && CandidatePolicyV3.candidates(actual).stream().anyMatch(action -> action.kind() == WorldAgentProtocol.Kind.EAT
                                    && pos(f.barrel).equals(action.target()))
                            && !hasMove(CandidatePolicyV3.candidates(actual), f.start.east(3)),
                    "Actual runtime lost the three-block-away barrel or invented navigation support for a feet-only cell");
            checked[0] = true;
            return f.runtime.workerTerminated();
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 80)
    public void sharedFarCardinalResourceIsOfferedOnlyWhileActuallyVisible(TestContext context) throws IOException {
        var f = new Fixture(context, "far-cardinal-resource");
        run(context, f, 70, () -> {
            var target = f.start.east(4);
            var diagonal = f.start.add(2, 0, 2);
            var ripe = Blocks.SWEET_BERRY_BUSH.getDefaultState().with(net.minecraft.block.SweetBerryBushBlock.AGE, 3);
            f.plant(target, ripe); f.plant(diagonal, ripe);
            var requests = AgentSensorV3.targets(pos(f.body().getBlockPos()));
            context.assertTrue(requests.contains(pos(target)) && !requests.contains(pos(diagonal)),
                    "Fixed v3 geometry did not trade distance-two diagonals for distance-four cardinal cells");
            var visible = f.colony.observeAgent(ID, requests);
            context.assertTrue(visible.blocks().stream().anyMatch(cell -> cell.position().equals(pos(target))
                            && cell.blockId().equals("minecraft:sweet_berry_bush") && "3".equals(cell.properties().get("age")))
                            && visible.blocks().stream().noneMatch(cell -> cell.position().equals(pos(diagonal))),
                    "Native observation missed the visible far resource or invented an unrequested diagonal resource");
            var offered = CandidatePolicyV3.candidates(visible);
            context.assertTrue(offered.stream().anyMatch(action -> action.kind() == WorldAgentProtocol.Kind.HARVEST && pos(target).equals(action.target()))
                            && offered.stream().noneMatch(action -> pos(diagonal).equals(action.target())),
                    "V3 did not offer the actually observed ripe far resource, or acted on an unobserved diagonal");
            for (int y = 0; y <= 2; y++) for (int z = -1; z <= 1; z++)
                context.getWorld().setBlockState(f.start.east().add(0, y, z), Blocks.STONE.getDefaultState(), FLAGS);
            var hidden = f.colony.observeAgent(ID, requests);
            context.assertTrue(hidden.blocks().stream().noneMatch(cell -> cell.position().equals(pos(target)))
                            && CandidatePolicyV3.candidates(hidden).stream().noneMatch(action -> pos(target).equals(action.target())),
                    "A request-geometry cell bypassed native visibility after its resource was occluded");
            context.assertTrue(context.getWorld().getBlockState(target).equals(ripe)
                            && context.getWorld().getBlockState(diagonal).equals(ripe),
                    "Observation or candidate enumeration mutated either resource");
            return true;
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 80)
    public void nativeObservationCannotExposeHiddenDistantOrUnloadedCandidates(TestContext context) throws IOException {
        var f = new Fixture(context, "visibility");
        run(context, f, 70, () -> {
            for (int y = 0; y <= 2; y++) for (int z = -1; z <= 1; z++)
                context.getWorld().setBlockState(f.start.east().add(0, y, z), Blocks.STONE.getDefaultState(), FLAGS);
            var hidden = f.start.east(4);
            var distant = f.start.west(8);
            var unloaded = new BlockPos(29_000_000, f.start.getY(), 29_000_000);
            var visible = f.start.west(2);
            context.assertTrue(!context.getWorld().isChunkLoaded(unloaded), "Remote fixture chunk was already loaded");
            var queries = new ArrayList<>(standCells(visible));
            queries.addAll(standCells(hidden)); queries.addAll(standCells(distant)); queries.addAll(standCells(unloaded));
            var view = f.colony.observeAgent(ID, queries);
            context.assertTrue(view.blocks().stream().allMatch(cell -> standCells(visible).contains(cell.position())),
                    "Visibility, range, or unloaded boundary exposed a forbidden block");
            var candidates = CandidatePolicyV3.candidates(view);
            context.assertTrue(hasMove(candidates, visible) && !hasMove(candidates, hidden)
                            && !hasMove(candidates, distant) && !hasMove(candidates, unloaded),
                    "V3 invented a MOVE destination without observed support/body/head");
            context.assertTrue(!context.getWorld().isChunkLoaded(unloaded), "Observation or candidate generation loaded a remote chunk");
            return true;
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 420)
    public void nativeVegetationCandidatesReachTheirActualCellsAndPreserveTheWorld(TestContext context) throws IOException {
        var f = new Fixture(context, "vegetation-arrival");
        var targets = List.of(f.start.east(2), f.start.east(4), f.start.east(4).south(2));
        var plants = List.of(Blocks.SHORT_GRASS, Blocks.DANDELION, Blocks.TALL_GRASS);
        for (int i = 0; i < targets.size(); i++) f.plant(targets.get(i), plants.get(i).getDefaultState());
        int[] phase = {0}; boolean[] submitted = {false};
        run(context, f, 410, () -> {
            var target = targets.get(phase[0]);
            if (!submitted[0]) {
                var view = f.colony.observeAgent(ID, AgentSensorV3.targets(pos(f.body().getBlockPos())));
                var intent = CandidatePolicyV3.candidates(view).stream()
                        .filter(candidate -> candidate.kind() == MOVE && pos(target).equals(candidate.target())).findFirst().orElseThrow();
                context.assertTrue(!hasMove(CandidatePolicyV2.candidates(view), target),
                        "Frozen v2 candidate semantics unexpectedly changed to admit vegetation");
                context.assertTrue(f.colony.submitAgent(ID, intent).accepted(), "A genuinely observed v3 vegetation candidate was rejected");
                submitted[0] = true;
                return false;
            }
            if (!f.person().get("task").getAsString().equals("IDLE")) return false;
            context.assertTrue(f.person().get("actionResult").getAsString().equals("COMPLETED")
                            && f.body().getBlockPos().equals(target) && LiveAgentMovement.reached(f.body(), target),
                    "Candidate MOVE did not finish inside its requested native cell");
            var memory = f.colony.observeAgent(ID, List.of()).spatialMemory();
            context.assertTrue(memory.cells().stream().anyMatch(cell -> cell.position().equals(pos(target))),
                    "Native endpoint was not retained in own spatial memory");
            context.assertTrue(context.getWorld().getBlockState(target).isOf(plants.get(phase[0])),
                    "Walking erased or replaced native vegetation");
            if (++phase[0] == targets.size()) return true;
            submitted[0] = false;
            return false;
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 320)
    public void observedCardinalColumnsPermitActualStepUpAndPerpendicularStepDown(TestContext context) throws IOException {
        var f = new Fixture(context, "vertical-arrival");
        var up = f.start.east().up();
        // Descend sideways so the just-climbed support does not occlude the lower floor from the arrival pose.
        var down = up.south().down();
        context.getWorld().setBlockState(up.down(), Blocks.STONE.getDefaultState(), FLAGS);
        f.plant(up, Blocks.AIR.getDefaultState()); f.plant(down, Blocks.AIR.getDefaultState());
        var targets = List.of(up, down);
        int[] phase = {0}; boolean[] submitted = {false};
        run(context, f, 310, () -> {
            var target = targets.get(phase[0]);
            if (!submitted[0]) {
                var view = f.colony.observeAgent(ID, AgentSensorV3.targets(pos(f.body().getBlockPos())));
                var floor = phase[0] == 0 ? "minecraft:stone" : "minecraft:dirt";
                context.assertTrue(view.blocks().stream().anyMatch(cell -> cell.position().equals(pos(target.down())) && cell.blockId().equals(floor))
                                && view.blocks().stream().anyMatch(cell -> cell.position().equals(pos(target)) && cell.blockId().equals("minecraft:air"))
                                && view.blocks().stream().anyMatch(cell -> cell.position().equals(pos(target.up())) && cell.blockId().equals("minecraft:air")),
                        "Native step support, feet and head were not all positively observed through shared geometry");
                var intent = CandidatePolicyV3.candidates(view).stream()
                        .filter(candidate -> candidate.kind() == MOVE && pos(target).equals(candidate.target())).findFirst().orElseThrow();
                context.assertTrue(f.colony.submitAgent(ID, intent).accepted(), "Observed native step candidate was rejected");
                submitted[0] = true;
                return false;
            }
            if (!f.person().get("task").getAsString().equals("IDLE")) return false;
            context.assertTrue(f.person().get("actionResult").getAsString().equals("COMPLETED")
                            && f.body().getBlockPos().equals(target) && LiveAgentMovement.reached(f.body(), target),
                    "Native one-block step did not complete inside its requested cell");
            var view = f.colony.observeAgent(ID, List.of());
            var outcome = view.memory().episodes().getLast();
            context.assertTrue(outcome.after() != null && outcome.after().position().equals(pos(target))
                            && view.spatialMemory().lastProcessedSequence() == phase[0] + 1
                            && view.spatialMemory().cells().stream().anyMatch(cell -> cell.position().equals(pos(target))),
                    "Actual vertical endpoint was lost or replaced by an inferred visit");
            context.assertTrue(context.getWorld().getBlockState(up.down()).isOf(Blocks.STONE)
                            && context.getWorld().getBlockState(down.down()).isOf(Blocks.DIRT),
                    "Native stepping removed or replaced terrain instead of moving the body");
            if (++phase[0] == targets.size()) return true;
            submitted[0] = false;
            return false;
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 260)
    public void actualV3MoveFourCompletesOnceAndStaleReplayCannotDuplicateItsEndpoint(TestContext context) throws IOException {
        var f = new Fixture(context, "four-cell-arrival");
        var target = f.start.east(4);
        WorldAgentProtocol.Intent[] submitted = {null}; int[] idleChecks = {0};
        run(context, f, 250, () -> {
            if (submitted[0] == null) {
                var view = f.colony.observeAgent(ID, AgentSensorV3.targets(pos(f.body().getBlockPos())));
                context.assertTrue(view.position().equals(pos(f.start)) && !LiveAgentMovement.reached(f.body(), target),
                        "MOVE4 fixture did not start four cells from its destination");
                for (var cell : standCells(target)) context.assertTrue(view.blocks().stream().anyMatch(value -> value.position().equals(cell)),
                        "MOVE4 floor, feet or head was not actually observed through R2 geometry");
                var intent = CandidatePolicyV3.candidates(view).stream().filter(value -> value.kind() == MOVE && pos(target).equals(value.target()))
                        .findFirst().orElseThrow();
                context.assertTrue(hasMove(CandidatePolicyV2.candidates(view), target), "Same safe-air R2 view lost its V2 MOVE4 candidate");
                context.assertTrue(f.colony.submitAgent(ID, intent).accepted(), "Actually offered V3 MOVE4 was rejected");
                submitted[0] = intent; return false;
            }
            if (!f.person().get("task").getAsString().equals("IDLE")) return false;
            var view = f.colony.observeAgent(ID, List.of());
            context.assertTrue(f.person().get("actionResult").getAsString().equals("COMPLETED")
                            && f.body().getBlockPos().equals(target) && LiveAgentMovement.reached(f.body(), target),
                    "MOVE4 failed to arrive inside the actual requested cell");
            context.assertTrue(view.memory().episodes().size() == 1 && view.memory().episodes().getFirst().sequence() == 1
                            && view.memory().episodes().getFirst().result().equals("COMPLETED")
                            && view.memory().episodes().getFirst().before().body().position().equals(pos(f.start))
                            && view.memory().episodes().getFirst().after().position().equals(pos(target))
                            && view.spatialMemory().lastProcessedSequence() == 1 && view.spatialMemory().cells().size() == 1
                            && view.spatialMemory().cells().getFirst().position().equals(pos(target))
                            && view.spatialMemory().cells().getFirst().visitCount() == 1,
                    "MOVE4 fabricated a route visit, duplicate outcome or duplicate endpoint count");
            if (idleChecks[0]++ == 0) {
                var beforeReplay = f.colony.snapshot();
                context.assertTrue(!f.colony.submitAgent(ID, submitted[0]).accepted() && beforeReplay.equals(f.colony.snapshot()),
                        "Stale MOVE4 replay changed accepted state or scheduled another completion");
            }
            return idleChecks[0] >= 20;
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 100)
    public void distantMoveStillRejectsBlockedHeadAndCancelsIfItsAcceptedCellChanges(TestContext context) throws IOException {
        var f = new Fixture(context, "four-cell-invalidated"); var target = f.start.east(4); boolean[] submitted = {false};
        run(context, f, 90, () -> {
            if (!submitted[0]) {
                context.getWorld().setBlockState(target.up(), Blocks.STONE.getDefaultState(), FLAGS);
                var blocked = f.colony.observeAgent(ID, AgentSensorV3.targets(pos(f.body().getBlockPos())));
                context.assertTrue(!hasMove(CandidatePolicyV3.candidates(blocked), target), "Blocked head admitted a distant MOVE candidate");
                var beforeRejected = f.colony.snapshot();
                var denied = f.colony.submitAgent(ID, new WorldAgentProtocol.Intent(blocked.token(), blocked.nextSequence(), MOVE, pos(target)));
                context.assertTrue(!denied.accepted() && beforeRejected.equals(f.colony.snapshot()), "Blocked MOVE4 changed state on rejection");
                context.getWorld().setBlockState(target.up(), Blocks.AIR.getDefaultState(), FLAGS);
                var clear = f.colony.observeAgent(ID, AgentSensorV3.targets(pos(f.body().getBlockPos())));
                var intent = CandidatePolicyV3.candidates(clear).stream().filter(value -> value.kind() == MOVE && pos(target).equals(value.target()))
                        .findFirst().orElseThrow();
                context.assertTrue(f.colony.submitAgent(ID, intent).accepted(), "Restored observed MOVE4 was rejected");
                context.getWorld().setBlockState(target, Blocks.STONE.getDefaultState(), FLAGS);
                submitted[0] = true; return false;
            }
            if (!f.person().get("task").getAsString().equals("IDLE")) return false;
            var view = f.colony.observeAgent(ID, List.of()); var episode = view.memory().episodes().getLast();
            context.assertTrue(f.person().get("actionResult").getAsString().equals("CANCELLED")
                            && episode.result().equals("CANCELLED") && !f.body().getBlockPos().equals(target)
                            && episode.after().position().equals(pos(f.body().getBlockPos()))
                            && view.spatialMemory().lastProcessedSequence() == 1
                            && view.spatialMemory().cells().stream().noneMatch(cell -> cell.position().equals(pos(target)))
                            && context.getWorld().getBlockState(target).isOf(Blocks.STONE),
                    "Invalidated MOVE4 claimed a completed destination, fabricated memory or removed its obstruction");
            return true;
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 130)
    public void everyV3SafeNativePlantAndFullSupportIsPhysicallyStandable(TestContext context) throws IOException {
        var f = new Fixture(context, "safe-catalog");
        var support = AgentMovementV3.FULL_SUPPORT.stream().sorted().toList();
        var vegetation = AgentMovementV3.SAFE_VEGETATION.stream().sorted().toList();
        int[] index = {0};
        run(context, f, 120, () -> {
            var target = f.start.east(2);
            var floor = index[0] < support.size() ? block(support.get(index[0])) : Blocks.DIRT.getDefaultState();
            var body = index[0] < support.size() ? Blocks.AIR.getDefaultState() : block(vegetation.get(index[0] - support.size()));
            context.getWorld().setBlockState(target.down(), floor, FLAGS); f.plant(target, body);
            f.assertStandable(target, true, floor + " / " + body);
            return ++index[0] == support.size() + vegetation.size();
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 90)
    public void nativeHazardsPartialSupportAndBlockedHeadsStayOutsideV3Candidates(TestContext context) throws IOException {
        var f = new Fixture(context, "hazards");
        var floors = List.of(Blocks.MAGMA_BLOCK, Blocks.FARMLAND, Blocks.OAK_SLAB);
        var bodies = List.of(Blocks.FIRE, Blocks.SWEET_BERRY_BUSH, Blocks.WITHER_ROSE, Blocks.POWDER_SNOW,
                Blocks.WATER, Blocks.LAVA, Blocks.STONE);
        int[] index = {0};
        run(context, f, 80, () -> {
            var target = f.start.east(2);
            var floor = index[0] < floors.size() ? floors.get(index[0]).getDefaultState() : Blocks.DIRT.getDefaultState();
            int bodyIndex = index[0] - floors.size();
            var body = bodyIndex >= 0 && bodyIndex < bodies.size() ? bodies.get(bodyIndex).getDefaultState() : Blocks.AIR.getDefaultState();
            context.getWorld().setBlockState(target.down(), floor, FLAGS); f.plant(target, body);
            if (bodyIndex == bodies.size()) context.getWorld().setBlockState(target.up(), Blocks.STONE.getDefaultState(), FLAGS);
            f.assertStandable(target, false, floor + " / " + body + " / " + bodyIndex);
            return ++index[0] == floors.size() + bodies.size() + 1;
        });
    }

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_v3_affordance", tickLimit = 60)
    public void berryHarvestMaskMatchesNativeMaturityWithoutChangingTheWorld(TestContext context) throws IOException {
        var f = new Fixture(context, "berry-maturity");
        int[] age = {0};
        run(context, f, 50, () -> {
            var target = f.start.east(2);
            var state = Blocks.SWEET_BERRY_BUSH.getDefaultState().with(net.minecraft.block.SweetBerryBushBlock.AGE, age[0]);
            f.plant(target, state);
            var view = f.colony.observeAgent(ID, AgentSensorV3.targets(pos(f.body().getBlockPos())));
            context.assertTrue(view.blocks().stream().anyMatch(cell -> cell.position().equals(pos(target))
                    && Integer.toString(age[0]).equals(cell.properties().get("age"))), "Native berry maturity was not actually observed");
            boolean offered = CandidatePolicyV3.candidates(view).stream().anyMatch(action -> action.kind() == WorldAgentProtocol.Kind.HARVEST
                    && action.target().equals(pos(target)));
            context.assertTrue(offered == (age[0] == 3) && offered == LiveEcology.planBerries(context.getWorld(), target).isPresent(),
                    "V3 harvest mask disagrees with native berry plan at age " + age[0]);
            if (age[0] == 2) context.assertTrue(CandidatePolicyV2.candidates(view).stream().anyMatch(action -> action.kind() == WorldAgentProtocol.Kind.HARVEST
                    && action.target().equals(pos(target))), "Frozen V2 semantics unexpectedly changed");
            context.assertTrue(context.getWorld().getBlockState(target).equals(state), "Planning mutated the berry bush");
            return ++age[0] == 4;
        });
    }

    private static boolean hasMove(List<WorldAgentProtocol.Intent> values, BlockPos target) {
        return values.stream().anyMatch(value -> value.kind() == MOVE && pos(target).equals(value.target()));
    }
    private static BlockState block(String id) { return Registries.BLOCK.get(Identifier.of(id)).getDefaultState(); }
    private static WorldAgentProtocol.Position pos(BlockPos point) { return LiveAgentView.position(point); }
    private static List<WorldAgentProtocol.Position> standCells(BlockPos point) { return List.of(pos(point.down()), pos(point), pos(point.up())); }
    @FunctionalInterface private interface Step { boolean tick() throws Exception; }
    private static void run(TestContext context, Fixture fixture, int timeout, Step step) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                if (!fixture.advance()) return;
                if (step.tick()) { fixture.assertEconomy(); fixture.close(); done[0] = true; context.complete(); }
            } catch (Exception failure) { done[0] = true; fixture.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; fixture.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return;
            done[0] = true;
            var failure = new IllegalStateException("V3 native affordance timed out: " + fixture.colony.status());
            fixture.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context;
        final BlockPos barrel, start;
        final Path file;
        final CandidatePolicyV3 model = CandidatePolicyV3.fromWeights(new double[CandidatePolicyV3.FEATURES.size()]);
        final LiveSettlement colony;
        final JsonObject initialEconomy;
        LiveLocalAgentRuntime runtime;
        boolean ready, closed;

        Fixture(TestContext context, String name) throws IOException {
            this.context = context;
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
            barrel = context.getAbsolutePos(new BlockPos(24, 1, 24)); start = barrel.south(3);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-v3-affordance");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 1, file);
            colony.setPaused(true); colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
            initialEconomy = economy();
        }
        boolean advance() throws IOException {
            colony.tick();
            if (ready) return true;
            if (colony.residents().isEmpty()) return false;
            body().refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0);
            colony.setPaused(false); ready = true; return false;
        }
        LiveResident body() { return colony.residents().getFirst(); }
        JsonObject person() { return colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject(); }
        void plant(BlockPos target, BlockState state) {
            context.getWorld().setBlockState(target, state, FLAGS);
            context.getWorld().setBlockState(target.up(), state.contains(TallPlantBlock.HALF)
                    ? state.with(TallPlantBlock.HALF, DoubleBlockHalf.UPPER) : Blocks.AIR.getDefaultState(), FLAGS);
        }
        void assertStandable(BlockPos target, boolean expected, String name) {
            var view = colony.observeAgent(ID, standCells(target));
            context.assertTrue(LiveAgentMovement.walkableCell(context.getWorld(), target) == expected,
                    "Native standability differs for " + name);
            context.assertTrue(hasMove(CandidatePolicyV3.candidates(view), target) == expected,
                    "Observed v3 mask differs for " + name);
        }
        JsonObject economy() {
            var state = colony.snapshot(); var result = new JsonObject();
            for (String key : List.of("initialItems", "produced", "consumed", "crafted", "imported", "exported")) result.add(key, state.get(key).deepCopy());
            result.add("cargo", person().get("cargo").deepCopy()); result.add("tools", person().get("tools").deepCopy());
            return result;
        }
        void assertEconomy() {
            var inventory = (net.minecraft.block.entity.BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
            context.assertTrue(initialEconomy.equals(economy()) && inventory != null && inventory.isEmpty(),
                    "Affordance checks changed resource accounting, carried items, or the declared empty barrel");
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException {
            if (closed) return; closed = true;
            if (runtime != null) runtime.close();
            colony.close();
        }
    }
}
