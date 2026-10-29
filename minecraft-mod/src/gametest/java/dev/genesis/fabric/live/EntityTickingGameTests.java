package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.Entity;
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
import java.util.Set;
import java.util.UUID;

/** Native ticket transitions, not a mocked loaded flag or a paused Minecraft server. */
public final class EntityTickingGameTests implements FabricGameTest {
    private static final ChunkTicketType<ChunkPos> TICKET = ChunkTicketType.create(
            "genesis_entity_tick_test", Comparator.comparingLong(ChunkPos::toLong));
    private static final String LOG = "minecraft:oak_log";

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 1200)
    public void retainedFullChunkStopsPaidWorkAndNeedsAcrossDiskReopenThenResumes(TestContext context) throws IOException {
        ServerWorld world = context.getWorld();
        // Keep this persistent test area separate from ExchangeGameTests (768,768)
        // and the split-resident ticket fixture (800..802,800).
        ChunkPos chunk = new ChunkPos(832, 832);
        BlockPos barrel = new BlockPos(chunk.getStartX() + 8, 80, chunk.getStartZ() + 8);
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path file = directory.resolve("entity-ticking-" + UUID.randomUUID() + ".json");
        LiveSettlement[] colony = {null};
        int[] phase = {0};
        long[] next = {0};
        JsonObject[] stopped = {null};
        Set<UUID> ids = new HashSet<>();
        boolean[] done = {false};
        // The native API takes a radius: FULL level 33 minus radius. Radius 0
        // retains only FULL; radius 2 makes this chunk ENTITY_TICKING.
        world.getChunkManager().addTicket(TICKET, chunk, 2, chunk);
        try {
            world.getChunk(chunk.x, chunk.z);
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                world.setBlockState(new BlockPos(chunk.getStartX() + x, 79, chunk.getStartZ() + z),
                        Blocks.DIRT.getDefaultState());
            }
            world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
            ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.OAK_LOG, 8));
            colony[0] = LiveSettlement.create(world, barrel, 10, file);
            colony[0].setPaused(false);
        } catch (IOException | RuntimeException | Error failure) {
            cleanup(world, chunk, colony[0], failure);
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
                    boolean paidBuild = state.getAsJsonArray("residents").asList().stream()
                            .map(value -> value.getAsJsonObject()).anyMatch(worker ->
                                    worker.get("task").getAsString().equals("BUILD") && count(worker, "cargo", LOG) > 0);
                    if (!world.shouldTickEntity(barrel) || !paidBuild) return;
                    context.assertTrue(colony[0].residents().size() == 10, "Active fixture did not project ten residents");
                    colony[0].residents().forEach(entity -> ids.add(entity.getUuid()));
                    world.getChunkManager().addTicket(TICKET, chunk, 0, chunk);
                    world.getChunkManager().removeTicket(TICKET, chunk, 2, chunk);
                    phase[0] = 1;
                } else if (phase[0] == 1) {
                    colony[0].tick();
                    if (!fullOnly(world, barrel)) return;
                    stopped[0] = colony[0].snapshot();
                    context.assertTrue(!stopped[0].get("paused").getAsBoolean(), "Fixture merely paused Genesis");
                    context.assertTrue(stopped[0].getAsJsonArray("residents").asList().stream()
                                    .map(value -> value.getAsJsonObject()).anyMatch(worker -> count(worker, "cargo", LOG) > 0),
                            "Ticket transition completed all paid work before the retained-FULL observation");
                    colony[0].save();
                    assertBalance(context, barrel, stopped[0]);
                    next[0] = context.getTick() + 25;
                    phase[0] = 2;
                } else if (phase[0] == 2 || phase[0] == 3) {
                    assertFullOnly(context, barrel);
                    colony[0].tick();
                    context.assertTrue(stopped[0].equals(colony[0].snapshot()),
                            "Retained FULL-only colony advanced needs, work, cargo, position or resources");
                    assertBalance(context, barrel, colony[0].snapshot());
                    if (context.getTick() < next[0]) return;
                    if (phase[0] == 2) {
                        colony[0].close();
                        WorldTransactionStore saved = WorldTransactionStore.open(file);
                        context.assertTrue(saved.pending().isEmpty() && saved.state().equals(stopped[0]),
                                "Ordinary FULL-only save lost state or left pending mutations");
                        JsonObject paused = stopped[0].deepCopy(); paused.addProperty("paused", true);
                        colony[0] = LiveSettlement.open(world.getServer(), file);
                        context.assertTrue(paused.equals(colony[0].snapshot()), "FULL-only disk reopen changed saved work or needs");
                        colony[0].setPaused(false);
                        context.assertTrue(stopped[0].equals(colony[0].snapshot()), "Unpausing FULL-only reopen changed its economy");
                        next[0] = context.getTick() + 25;
                        phase[0] = 3;
                    } else {
                        world.getChunkManager().addTicket(TICKET, chunk, 2, chunk);
                        world.getChunkManager().removeTicket(TICKET, chunk, 0, chunk);
                        phase[0] = 4;
                    }
                } else if (phase[0] == 4) {
                    colony[0].tick();
                    JsonObject resumed = colony[0].snapshot();
                    assertBalance(context, barrel, resumed);
                    if (!world.shouldTickEntity(barrel)
                            || resumed.get("tick").getAsLong() <= stopped[0].get("tick").getAsLong()
                            || count(resumed, "consumed", LOG) <= count(stopped[0], "consumed", LOG)) return;
                    context.assertTrue(!colony[0].status().contains("waiting for entity-ticking chunks"),
                            "Native tick restoration retained the old waiting state");
                    context.assertTrue(colony[0].residents().size() == 10
                                    && colony[0].residents().stream().allMatch(entity -> ids.contains(entity.getUuid()))
                                    && colony[0].residents().stream().map(Entity::getUuid).distinct().count() == 10,
                            "Native tick restoration lost or duplicated resident identity");
                    context.assertTrue(resumed.getAsJsonArray("built").size() == count(resumed, "consumed", LOG),
                            "Resumed paid building has no matching construction ledger");
                    for (var block : resumed.getAsJsonArray("built")) {
                        JsonObject pos = block.getAsJsonObject();
                        context.assertTrue(world.getBlockState(new BlockPos(pos.get("x").getAsInt(), pos.get("y").getAsInt(),
                                pos.get("z").getAsInt())).isOf(Blocks.OAK_LOG), "Resumed construction lacks its real log block");
                    }
                    cleanup(world, chunk, colony[0], null);
                    done[0] = true;
                    context.complete();
                }
            } catch (IOException failure) {
                done[0] = true; failed(context, world, chunk, colony[0], file, phase[0], failure);
                throw new RuntimeException(failure);
            } catch (RuntimeException | Error failure) {
                done[0] = true; failed(context, world, chunk, colony[0], file, phase[0], failure); throw failure;
            }
        });
        context.runAtTick(1150, () -> {
            if (done[0]) return;
            done[0] = true;
            try { context.assertTrue(false, "Native FULL-only transition stalled in phase " + phase[0] + ": " + colony[0].status()); }
            catch (RuntimeException | Error failure) {
                failed(context, world, chunk, colony[0], file, phase[0], failure); throw failure;
            }
        });
    }

    private static boolean fullOnly(ServerWorld world, BlockPos barrel) {
        if (!world.isChunkLoaded(barrel) || world.shouldTickEntity(barrel)) return false;
        var chunk = world.getChunkManager().getWorldChunk(barrel.getX() >> 4, barrel.getZ() >> 4);
        return chunk != null && chunk.getLevelType() == ChunkLevelType.FULL;
    }

    private static void assertFullOnly(TestContext context, BlockPos barrel) {
        context.assertTrue(fullOnly(context.getWorld(), barrel), "Fixture no longer holds a real FULL-only chunk");
        JsonObject observed = LiveBridge.observerContext(context.getWorld(), barrel);
        context.assertTrue(observed.get("stockpileChunkLoaded").getAsBoolean()
                        && !observed.get("stockpileEntityTicking").getAsBoolean()
                        && observed.get("worldTicking").getAsBoolean(),
                "Observer telemetry confuses block availability with native entity ticking");
    }

    private static void assertBalance(TestContext context, BlockPos barrel, JsonObject state) {
        var actual = new HashMap<String, Integer>();
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        context.assertTrue(inventory != null, "Retained FULL-only barrel disappeared");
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
                "Native chunk transition changed resource balance for " + item);
    }

    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field); return values.has(item) ? values.get(item).getAsInt() : 0;
    }

    private static void failed(TestContext context, ServerWorld world, ChunkPos chunk, LiveSettlement colony,
                               Path file, int phase, Throwable failure) {
        try {
            var evidence = new JsonObject(); evidence.addProperty("scope", "Native chunk-ticket GameTest, before cleanup");
            evidence.addProperty("failure", failure.toString()); evidence.addProperty("phase", phase);
            evidence.addProperty("testTick", context.getTick()); evidence.add("state", colony.snapshot());
            evidence.add("observerContext", LiveBridge.observerContext(world, colony.stockpile()));
            Files.writeString(file.resolveSibling(file.getFileName() + ".failure-" + UUID.randomUUID() + ".json"),
                    evidence.toString(), StandardOpenOption.CREATE_NEW);
        } catch (IOException | RuntimeException | Error captureFailure) { failure.addSuppressed(captureFailure); }
        cleanup(world, chunk, colony, failure);
    }

    private static void cleanup(ServerWorld world, ChunkPos chunk, LiveSettlement colony, Throwable failure) {
        try { if (colony != null) colony.close(); }
        catch (IOException | RuntimeException closeFailure) {
            if (failure != null) failure.addSuppressed(closeFailure);
            else throw new RuntimeException(closeFailure);
        } finally {
            world.getChunkManager().removeTicket(TICKET, chunk, 0, chunk);
            world.getChunkManager().removeTicket(TICKET, chunk, 2, chunk);
        }
    }
}
