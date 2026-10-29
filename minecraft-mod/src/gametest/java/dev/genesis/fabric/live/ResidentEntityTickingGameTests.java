package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ChunkLevelType;
import net.minecraft.server.world.ChunkTicketType;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.UUID;

/** A ticking stockpile does not imply that a resident in another chunk can move. */
public final class ResidentEntityTickingGameTests implements FabricGameTest {
    private static final ChunkTicketType<ChunkPos> TICKET = ChunkTicketType.create(
            "genesis_resident_entity_tick_test", Comparator.comparingLong(ChunkPos::toLong));
    private static final String LOG = "minecraft:oak_log";

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 1200)
    public void fullOnlyResidentStopsPaidWorkEvenWhenStockpileTicksThenResumes(TestContext context) throws IOException {
        ServerWorld world = context.getWorld();
        ChunkPos stockChunk = new ChunkPos(800, 800);
        ChunkPos corridorChunk = new ChunkPos(801, 800);
        ChunkPos residentChunk = new ChunkPos(802, 800);
        BlockPos barrel = new BlockPos(stockChunk.getStartX() + 8, 80, stockChunk.getStartZ() + 8);
        BlockPos remoteFeet = new BlockPos(residentChunk.getStartX() + 2, 80, residentChunk.getStartZ() + 8);
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path file = directory.resolve("resident-entity-ticking-" + UUID.randomUUID() + ".json");
        LiveSettlement[] colony = {null};
        JsonObject[] stopped = {null};
        UUID[] workerId = {null};
        int[] phase = {0};
        long[] resumeAt = {0};
        boolean[] done = {false};
        // Radius 2 gives the stockpile chunk native entity ticks. Two chunks away
        // its propagated ticket is only FULL (33); retain that chunk explicitly.
        world.getChunkManager().addTicket(TICKET, stockChunk, 2, stockChunk);
        world.getChunkManager().addTicket(TICKET, residentChunk, 0, residentChunk);
        try {
            for (int x = stockChunk.x; x <= residentChunk.x; x++) world.getChunk(x, stockChunk.z);
            for (int x = stockChunk.getStartX(); x < residentChunk.getStartX() + 16; x++) {
                for (int z = stockChunk.getStartZ(); z < stockChunk.getStartZ() + 16; z++)
                    world.setBlockState(new BlockPos(x, 79, z), Blocks.DIRT.getDefaultState());
            }
            world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
            ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.OAK_LOG, 8));
            colony[0] = LiveSettlement.create(world, barrel, 1, file);
            colony[0].setPaused(false);
        } catch (IOException | RuntimeException | Error failure) {
            cleanup(world, stockChunk, corridorChunk, residentChunk, colony[0], failure);
            throw failure;
        }
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                context.assertTrue(world.getTickManager().shouldTick(), "Fixture stopped native world ticks");
                if (phase[0] == 0) {
                    colony[0].tick();
                    JsonObject state = colony[0].snapshot();
                    assertBalance(context, barrel, state);
                    JsonObject worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                    if (!world.shouldTickEntity(barrel) || !fullOnly(world, remoteFeet)
                            || !worker.get("task").getAsString().equals("BUILD") || count(worker, "cargo", LOG) == 0) return;
                    context.assertTrue(colony[0].residents().size() == 1, "Fixture did not project its paid worker");
                    LiveResident entity = colony[0].residents().getFirst();
                    workerId[0] = entity.getUuid();
                    // Move the actual native entity, retaining its existing paid task.
                    // Save captures the new physical position without advancing time.
                    entity.refreshPositionAndAngles(remoteFeet.getX() + 0.5, remoteFeet.getY(),
                            remoteFeet.getZ() + 0.5, 0, 0);
                    colony[0].save();
                    stopped[0] = colony[0].snapshot();
                    context.assertTrue(!stopped[0].get("paused").getAsBoolean(), "Fixture merely paused Genesis");
                    assertSplitEligibility(context, barrel, remoteFeet, entity);
                    colony[0].tick();
                    assertStopped(context, colony[0], stopped[0], barrel);
                    resumeAt[0] = context.getTick() + 30;
                    phase[0] = 1;
                } else if (phase[0] == 1) {
                    assertSplitEligibility(context, barrel, remoteFeet, colony[0].residents().getFirst());
                    colony[0].tick();
                    assertStopped(context, colony[0], stopped[0], barrel);
                    if (context.getTick() < resumeAt[0]) return;
                    // Restore native ticks along the real return route, not just at
                    // the endpoints, so entering the corridor cannot stop navigation.
                    world.getChunkManager().addTicket(TICKET, corridorChunk, 2, corridorChunk);
                    world.getChunkManager().addTicket(TICKET, residentChunk, 2, residentChunk);
                    world.getChunkManager().removeTicket(TICKET, residentChunk, 0, residentChunk);
                    phase[0] = 2;
                } else if (phase[0] == 2) {
                    colony[0].tick();
                    JsonObject resumed = colony[0].snapshot();
                    assertBalance(context, barrel, resumed);
                    if (!world.shouldTickEntity(remoteFeet)
                            || resumed.get("tick").getAsLong() <= stopped[0].get("tick").getAsLong()
                            || count(resumed, "consumed", LOG) <= count(stopped[0], "consumed", LOG)) return;
                    context.assertTrue(colony[0].residents().size() == 1
                                    && colony[0].residents().getFirst().getUuid().equals(workerId[0]),
                            "Restoring resident ticks lost or duplicated its native identity");
                    context.assertTrue(!colony[0].status().contains("waiting for entity-ticking chunks"),
                            "Restoring resident ticks retained the waiting state");
                    context.assertTrue(resumed.getAsJsonArray("built").size() == count(resumed, "consumed", LOG),
                            "Resumed paid work has no matching construction ledger");
                    for (var block : resumed.getAsJsonArray("built")) {
                        JsonObject pos = block.getAsJsonObject();
                        context.assertTrue(world.getBlockState(new BlockPos(pos.get("x").getAsInt(), pos.get("y").getAsInt(),
                                pos.get("z").getAsInt())).isOf(Blocks.OAK_LOG), "Resumed construction lacks its real paid block");
                    }
                    cleanup(world, stockChunk, corridorChunk, residentChunk, colony[0], null);
                    done[0] = true;
                    context.complete();
                }
            } catch (IOException failure) {
                done[0] = true;
                failed(context, world, stockChunk, corridorChunk, residentChunk, colony[0], file, phase[0], failure);
                throw new RuntimeException(failure);
            } catch (RuntimeException | Error failure) {
                done[0] = true;
                failed(context, world, stockChunk, corridorChunk, residentChunk, colony[0], file, phase[0], failure);
                throw failure;
            }
        });
        context.runAtTick(1150, () -> {
            if (done[0]) return;
            done[0] = true;
            try { context.assertTrue(false, "Native resident-tick transition stalled in phase " + phase[0] + ": " + colony[0].status()); }
            catch (RuntimeException | Error failure) {
                failed(context, world, stockChunk, corridorChunk, residentChunk, colony[0], file, phase[0], failure);
                throw failure;
            }
        });
    }

    private static boolean fullOnly(ServerWorld world, BlockPos position) {
        if (!world.isChunkLoaded(position) || world.shouldTickEntity(position)) return false;
        var chunk = world.getChunkManager().getWorldChunk(position.getX() >> 4, position.getZ() >> 4);
        return chunk != null && chunk.getLevelType() == ChunkLevelType.FULL;
    }

    private static void assertSplitEligibility(TestContext context, BlockPos barrel, BlockPos remoteFeet, LiveResident entity) {
        ServerWorld world = context.getWorld();
        context.assertTrue(world.shouldTickEntity(barrel), "Stockpile stopped ticking, so the resident guard was not isolated");
        context.assertTrue(fullOnly(world, remoteFeet) && fullOnly(world, entity.getBlockPos()) && entity.isAlive(),
                "The actual living paid worker is not in a retained FULL-only chunk");
        JsonObject observation = LiveBridge.observerContext(world, barrel);
        context.assertTrue(observation.get("stockpileChunkLoaded").getAsBoolean()
                        && observation.get("stockpileEntityTicking").getAsBoolean()
                        && observation.get("worldTicking").getAsBoolean(),
                "Observer context does not preserve the ticking stockpile premise");
    }

    private static void assertStopped(TestContext context, LiveSettlement colony, JsonObject before, BlockPos barrel) {
        context.assertTrue(before.equals(colony.snapshot()),
                "A FULL-only resident advanced colony time, needs, paid work, cargo, position or resources");
        context.assertTrue(colony.status().contains("waiting for entity-ticking chunks"),
                "Colony did not report the resident's native tick restriction");
        assertBalance(context, barrel, colony.snapshot());
    }

    private static void assertBalance(TestContext context, BlockPos barrel, JsonObject state) {
        var actual = new HashMap<String, Integer>();
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        context.assertTrue(inventory != null, "Ticking stockpile disappeared");
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack item = inventory.getStack(slot);
            if (!item.isEmpty()) actual.merge(Registries.ITEM.getId(item.getItem()).toString(), item.getCount(), Integer::sum);
        }
        for (var value : state.getAsJsonArray("residents")) {
            JsonObject worker = value.getAsJsonObject();
            worker.getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            worker.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        var items = new HashSet<>(actual.keySet());
        for (String field : new String[]{"initialItems", "produced", "crafted", "consumed", "imported", "exported"})
            items.addAll(state.getAsJsonObject(field).keySet());
        for (String item : items) context.assertTrue(actual.getOrDefault(item, 0) == count(state, "initialItems", item)
                        + count(state, "produced", item) + count(state, "crafted", item) + count(state, "imported", item)
                        - count(state, "consumed", item) - count(state, "exported", item),
                "Resident chunk transition changed resource balance for " + item);
    }

    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field); return values.has(item) ? values.get(item).getAsInt() : 0;
    }

    private static void failed(TestContext context, ServerWorld world, ChunkPos stock, ChunkPos corridor, ChunkPos resident,
                               LiveSettlement colony, Path file, int phase, Throwable failure) {
        try {
            var evidence = new JsonObject(); evidence.addProperty("scope", "Native resident chunk-ticket GameTest, before cleanup");
            evidence.addProperty("failure", failure.toString()); evidence.addProperty("phase", phase);
            evidence.addProperty("testTick", context.getTick()); evidence.add("state", colony.snapshot());
            evidence.add("observerContext", LiveBridge.observerContext(world, colony.stockpile()));
            Files.writeString(file.resolveSibling(file.getFileName() + ".failure-" + UUID.randomUUID() + ".json"),
                    evidence.toString(), StandardOpenOption.CREATE_NEW);
        } catch (IOException | RuntimeException | Error captureFailure) { failure.addSuppressed(captureFailure); }
        cleanup(world, stock, corridor, resident, colony, failure);
    }

    private static void cleanup(ServerWorld world, ChunkPos stock, ChunkPos corridor, ChunkPos resident,
                                LiveSettlement colony, Throwable failure) {
        try { if (colony != null) colony.close(); }
        catch (IOException | RuntimeException closeFailure) {
            if (failure != null) failure.addSuppressed(closeFailure);
            else throw new RuntimeException(closeFailure);
        } finally {
            world.getChunkManager().removeTicket(TICKET, stock, 2, stock);
            world.getChunkManager().removeTicket(TICKET, corridor, 2, corridor);
            world.getChunkManager().removeTicket(TICKET, resident, 0, resident);
            world.getChunkManager().removeTicket(TICKET, resident, 2, resident);
        }
    }
}
