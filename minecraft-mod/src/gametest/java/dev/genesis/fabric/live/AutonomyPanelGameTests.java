package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import dev.genesis.fabric.ui.ColonyPanelPayloads;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Actual panel endpoint on isolated bridge sessions; no operator-list changes or network packet sends. */
public final class AutonomyPanelGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void pausedPanelToggleNeedsNoBlockTargetAndPreservesResourcesAcrossReopen(TestContext context) throws IOException {
        BlockPos barrel = prepare(context); Path journal = journal(context); var world = context.getWorld();
        try (var colony = LiveSettlement.create(world, barrel, 2, journal)) {
            colony.develop(); colony.setPaused(true);
            long[] clock = {100};
            var bridge = new LiveBridge(world.getServer(), journal, colony, () -> clock[0]);
            var player = new PanelPlayer(world, 2, false);
            BlockPos irrelevantTarget = new BlockPos(20_000_000, 64, -20_000_000);
            context.assertTrue(!world.isChunkLoaded(irrelevantTarget), "Fixture remote target already loaded");
            JsonObject before = colony.snapshot();
            JsonObject enabled = bridge.handlePanel(player, request(1, irrelevantTarget));
            context.assertTrue(enabled != null && enabled.get("message").getAsString().equals("genesis.guide.action.done")
                            && enabled.get("autonomousDevelopment").getAsBoolean() && colony.autonomousDevelopment()
                            && !world.isChunkLoaded(irrelevantTarget),
                    "Paused engineering toggle required a target, loaded a chunk or failed to enable");
            context.assertTrue(!enabled.get("experimentRunning").getAsBoolean()
                            && enabled.getAsJsonArray("residents").get(0).getAsJsonObject().get("resourceMemories").getAsInt() == 0,
                    "Panel omitted bounded memory count or reported a nonexistent recording");
            unchangedResources(context, before, colony.snapshot());
            context.assertTrue(WorldTransactionStore.open(journal).state().get("autonomousDevelopment").getAsBoolean(),
                    "Panel toggle was not durably saved");
            context.assertTrue(bridge.handlePanel(player, request(1, irrelevantTarget)) == null
                            && bridge.handlePanel(player, request(2, irrelevantTarget)) == null && colony.autonomousDevelopment(),
                    "Replayed or rate-limited toggle changed the setting");
            clock[0] += 10;
            context.assertTrue(bridge.handlePanel(player, request(2, irrelevantTarget)) == null,
                    "Consumed rate-limited sequence became an action later");
            JsonObject disabled = bridge.handlePanel(player, request(3, irrelevantTarget));
            context.assertTrue(disabled != null && !disabled.get("autonomousDevelopment").getAsBoolean(),
                    "Fresh paused toggle failed to disable engineering");
            unchangedResources(context, before, colony.snapshot());
        }
        try (var restored = LiveSettlement.open(world.getServer(), journal)) {
            context.assertTrue(!restored.autonomousDevelopment(), "Disk reopening changed the panel's selected setting");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void spectatorObserverRunningAndFrozenRequestsCannotMutateAutonomy(TestContext context) throws IOException {
        BlockPos barrel = prepare(context); Path journal = journal(context); var world = context.getWorld();
        try (var colony = LiveSettlement.create(world, barrel, 1, journal)) {
            colony.develop(); colony.setPaused(true);
            var bridge = new LiveBridge(world.getServer(), journal, colony, () -> 100);
            JsonObject before = colony.snapshot(); byte[] disk = Files.readAllBytes(journal);
            var denied = List.of(new PanelPlayer(world, 0, false), new PanelPlayer(world, 2, true));
            var reasons = List.of("genesis.guide.error.permission", "genesis.guide.error.spectator");
            for (int i = 0; i < denied.size(); i++) {
                var response = bridge.handlePanel(denied.get(i), request(1, barrel));
                context.assertTrue(response.get("message").getAsString().equals(reasons.get(i))
                                && before.equals(colony.snapshot()) && Arrays.equals(disk, Files.readAllBytes(journal)),
                        "Unauthorized autonomy request changed state or durable bytes");
            }
            LiveInventoryProtection.setFrozen(world, barrel, true);
            try {
                var response = bridge.handlePanel(new PanelPlayer(world, 2, false), request(1, barrel));
                context.assertTrue(response.get("message").getAsString().equals("genesis.guide.error.autonomy_frozen")
                                && response.get("stockFrozen").getAsBoolean()
                                && before.equals(colony.snapshot()) && Arrays.equals(disk, Files.readAllBytes(journal)),
                        "Frozen colony accepted an autonomy mutation or was unfrozen by reading");
            } finally { LiveInventoryProtection.setFrozen(world, barrel, false); }
            colony.setPaused(false); before = colony.snapshot(); disk = Files.readAllBytes(journal);
            var running = bridge.handlePanel(new PanelPlayer(world, 2, false), request(1, barrel));
            context.assertTrue(running.get("message").getAsString().equals("genesis.guide.error.action")
                            && before.equals(colony.snapshot()) && Arrays.equals(disk, Files.readAllBytes(journal)),
                    "Running colony allowed its experimental setting to change");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void pausedActiveRecordingRejectsPanelAutonomyChangeWithoutPartialSave(TestContext context) throws IOException {
        BlockPos barrel = prepare(context); Path journal = journal(context); var world = context.getWorld();
        try (var colony = LiveSettlement.create(world, barrel, 1, journal)) {
            colony.develop(); colony.setPaused(true);
            long[] clock = {100};
            var bridge = new LiveBridge(world.getServer(), journal, colony, () -> clock[0]);
            var source = world.getServer().getCommandSource().withWorld(world);
            var player = new PanelPlayer(world, 2, false);
            context.assertTrue(bridge.experimentStart(source, "autonomy-panel-" + UUID.randomUUID().toString().substring(0, 8), 1) == 1,
                    "Controlled recorder fixture failed to start");
            try {
                colony.setPaused(true);
                JsonObject before = colony.snapshot(); byte[] disk = Files.readAllBytes(journal);
                var response = bridge.handlePanel(player, request(1, barrel));
                context.assertTrue(response.get("experimentRunning").getAsBoolean()
                                && response.get("message").getAsString().equals("genesis.guide.error.action")
                                && before.equals(colony.snapshot()) && Arrays.equals(disk, Files.readAllBytes(journal)),
                        "Active paused trial accepted or partially saved an autonomy change");
            } finally {
                context.assertTrue(bridge.experimentStop(source) == 1, "Controlled recording failed to finish");
            }
            clock[0] += 10;
            var enabled = bridge.handlePanel(player, request(2, barrel));
            context.assertTrue(enabled.get("autonomousDevelopment").getAsBoolean() && !enabled.get("experimentRunning").getAsBoolean(),
                    "Stopping the recording did not permit a valid paused change");
        }
        context.complete();
    }

    private static void unchangedResources(TestContext context, JsonObject before, JsonObject after) {
        for (String key : List.of("residents", "initialItems", "produced", "crafted", "consumed", "imported", "exported",
                "developmentPlan", "developmentBuilt", "shelterBlocks", "built", "farmPlots"))
            context.assertTrue(before.get(key).equals(after.get(key)), "Autonomy toggle changed paid work or resources: " + key);
    }
    private static ColonyPanelPayloads.Request request(int sequence, BlockPos target) {
        return new ColonyPanelPayloads.Request(sequence, ColonyPanelPayloads.AUTONOMY, target);
    }
    private static BlockPos prepare(TestContext context) {
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
        context.getWorld().setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        return barrel;
    }
    private static Path journal(TestContext context) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/autonomy-panel-tests");
        Files.createDirectories(root); return root.resolve(UUID.randomUUID() + ".json");
    }
    private static final class PanelPlayer extends ServerPlayerEntity {
        private final int level; private final boolean spectator;
        PanelPlayer(ServerWorld world, int level, boolean spectator) {
            super(world.getServer(), world, new GameProfile(UUID.randomUUID(), "AutonomyPanel"), SyncedClientOptions.createDefault());
            this.level = level; this.spectator = spectator;
        }
        @Override public ServerCommandSource getCommandSource() { return super.getCommandSource().withLevel(level); }
        @Override public boolean isSpectator() { return spectator; }
        @Override public void sendMessage(Text text, boolean overlay) { }
        @Override public void sendMessage(Text text) { }
    }
}
