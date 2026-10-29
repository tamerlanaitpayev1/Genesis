package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.production.Blueprint;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.live.LiveStructuralSupport;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Real blocks exercise support observations; the settlement test also checks resource retention. */
public final class StructuralSupportGameTests implements FabricGameTest {
    private static final String LOG = "minecraft:oak_log";

    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void actualBlueprintsBuildOnlyFromExistingSupports(TestContext context) {
        BlockPos center = SettlementFixture.prepare(context);
        Map<BlockPos, String> shelter = new LinkedHashMap<>();
        LiveEcology.shelter(center.add(-10, 0, -8)).forEach(position -> shelter.put(position, LOG));
        Map<BlockPos, String> workshop = blueprint(Blueprint.workshop(), center);
        Map<BlockPos, String> granary = blueprint(Blueprint.granary(), center.add(10, 0, 8));
        // The granary really surrounds a stockpile. It is not a beam in the blueprint graph.
        context.getWorld().setBlockState(center.add(10, 0, 8), Blocks.BARREL.getDefaultState());
        for (Map<BlockPos, String> plan : List.of(shelter, workshop, granary)) {
            BlockPos roof = plan.keySet().stream().filter(position -> position.getY() == center.getY() + 2)
                    .findFirst().orElseThrow();
            context.assertTrue(!LiveStructuralSupport.canPlace(context.getWorld(), plan, roof, state(plan.get(roof))),
                    "A roof accepted future planned posts as real supports");
            context.assertTrue(context.getWorld().getBlockState(roof).isAir(), "Read-only support check placed a block");
            buildSupported(context, plan);
            context.assertTrue(!LiveStructuralSupport.canPlace(context.getWorld(), plan, roof, state(plan.get(roof))),
                    "Placement must not overwrite an already occupied cell");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void missingRootsAndForeignPlannedBlocksCannotSupportTheRoof(TestContext context) {
        BlockPos origin = SettlementFixture.prepare(context);
        Map<BlockPos, String> plan = blueprint(Blueprint.workshop(), origin);
        buildSupported(context, plan);
        Set<BlockPos> roots = new HashSet<>();
        plan.forEach((position, block) -> {
            if (position.getY() == origin.getY() && block.equals(LOG)) roots.add(position);
        });
        context.assertTrue(roots.size() == 2, "Expected both real workshop support columns");
        roots.forEach(position -> context.getWorld().setBlockState(position, Blocks.AIR.getDefaultState()));
        var floating = LiveStructuralSupport.assess(context.getWorld(), plan);
        Set<BlockPos> upper = new HashSet<>();
        plan.keySet().stream().filter(position -> position.getY() > origin.getY()).forEach(upper::add);
        context.assertTrue(floating.missing().equals(roots) && floating.unsupported().equals(upper),
                "Removing all roots must invalidate every upper post and roof block");
        context.assertTrue(floating.supported().equals(Set.of(origin)), "Only the grounded workbench should remain supported");

        // A stone occupying a planned wooden post is foreign, even though its top is solid.
        roots.forEach(position -> context.getWorld().setBlockState(position, Blocks.STONE.getDefaultState()));
        var foreign = LiveStructuralSupport.assess(context.getWorld(), plan);
        context.assertTrue(foreign.equals(floating), "Foreign blocks inside the plan became anchors for the floating roof");
        for (BlockPos root : roots) {
            context.assertTrue(!LiveStructuralSupport.canPlace(context.getWorld(), plan, root, Blocks.OAK_LOG.getDefaultState()),
                    "Support check allowed construction over a foreign occupied block");
        }

        roots.forEach(position -> context.getWorld().setBlockState(position, Blocks.OAK_LOG.getDefaultState()));
        context.assertTrue(LiveStructuralSupport.assess(context.getWorld(), plan).stable(), "Restoring the true roots did not restore support");
        roots.forEach(position -> context.getWorld().setBlockState(position.down(), Blocks.AIR.getDefaultState()));
        var undermined = LiveStructuralSupport.assess(context.getWorld(), plan);
        context.assertTrue(undermined.missing().isEmpty() && undermined.unsupported().size() == plan.size() - 1,
                "A physically complete building without ground anchors was still accepted as stable");
        context.assertTrue(undermined.supported().equals(Set.of(origin)), "The isolated workbench transmitted support to the roof");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 6100)
    public void repairLosingSupportRetainsCargoAcrossReloadAndConsumesOnlyOnce(TestContext context) throws IOException {
        BlockPos barrel = SettlementFixture.prepare(context);
        context.getWorld().setTimeOfDay(6000);
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
        context.getWorld().setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, 13));
        inventory.setStack(1, new ItemStack(Items.BREAD, 64));
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        Path journal = root.resolve("structural-repair-" + java.util.UUID.randomUUID() + ".json");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].setPaused(false);
        Map<BlockPos, String> plan = new LinkedHashMap<>();
        colony[0].snapshot().getAsJsonArray("shelterBlocks").forEach(entry -> plan.put(position(entry.getAsJsonObject()), LOG));
        BlockPos roof = plan.keySet().stream().max(java.util.Comparator.comparingInt(BlockPos::getY)).orElseThrow();
        int floor = plan.keySet().stream().mapToInt(BlockPos::getY).min().orElseThrow();
        Map<BlockPos, BlockState> foundations = new LinkedHashMap<>();
        plan.keySet().stream().filter(position -> position.getY() == floor).forEach(position ->
                foundations.put(position.down(), context.getWorld().getBlockState(position.down())));
        int[] stage = {0};
        long[] repairedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject saved = colony[0].snapshot();
                JsonObject worker = saved.getAsJsonArray("residents").get(0).getAsJsonObject();
                assertBalance(context, barrel, saved);
                if (stage[0] == 0) {
                    if (!LiveStructuralSupport.assess(context.getWorld(), plan).stable()) return;
                    context.assertTrue(count(saved, "consumed", LOG) == 12, "Initial shelter did not consume twelve real logs");
                    context.getWorld().setBlockState(roof, Blocks.AIR.getDefaultState());
                    stage[0] = 1;
                    return;
                }
                if (stage[0] == 1) {
                    if (!worker.get("task").getAsString().equals("BUILD") || count(worker, "cargo", LOG) != 1) return;
                    context.assertTrue(position(worker.getAsJsonObject("target")).equals(roof), "Unexpected repair target");
                    foundations.keySet().forEach(position -> context.getWorld().setBlockState(position, Blocks.AIR.getDefaultState()));
                    context.assertTrue(!LiveStructuralSupport.canPlace(context.getWorld(), plan, roof, Blocks.OAK_LOG.getDefaultState()),
                            "Repair still had support after all foundation anchors were removed");
                    stage[0] = 2;
                    return;
                }
                if (stage[0] == 2) {
                    context.assertTrue(context.getWorld().getBlockState(roof).isAir() && count(saved, "consumed", LOG) == 12,
                            "Unsupported repair placed a block or consumed its cargo");
                    if (!worker.get("task").getAsString().equals("IDLE")) return;
                    context.assertTrue(count(worker, "cargo", LOG) == 1, "Cancelled unsupported repair lost its log");
                    context.assertTrue(worker.get("lastDecision").getAsString().equals("Building site obstructed; material retained"),
                            "Fixture did not reach the construction support guard: " + worker.get("lastDecision"));
                    colony[0].close();
                    JsonObject expected = WorldTransactionStore.open(journal).state();
                    expected.addProperty("paused", true);
                    for (int attempt = 0; attempt < 2; attempt++) {
                        colony[0] = LiveSettlement.open(context.getWorld().getServer(), journal);
                        context.assertTrue(colony[0].snapshot().equals(expected), "Reload changed cancelled repair cargo or ledger");
                        assertBalance(context, barrel, colony[0].snapshot());
                        context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Cancelled repair left a pending world mutation");
                        if (attempt == 0) colony[0].close();
                    }
                    foundations.forEach((position, block) -> context.getWorld().setBlockState(position, block));
                    colony[0].setPaused(false);
                    stage[0] = 3;
                    return;
                }
                if (stage[0] == 3) {
                    if (!LiveStructuralSupport.assess(context.getWorld(), plan).stable()) return;
                    context.assertTrue(count(saved, "consumed", LOG) == 13, "Restored support did not permit one paid repair");
                    repairedAt[0] = context.getTick();
                    stage[0] = 4;
                }
                if (stage[0] == 4) {
                    context.assertTrue(count(saved, "consumed", LOG) == 13 && saved.getAsJsonArray("built").size() == 12,
                            "Repair consumed twice or duplicated its completion marker");
                    if (context.getTick() < repairedAt[0] + 40) return;
                    colony[0].close();
                    done[0] = true;
                    context.complete();
                }
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(6000, () -> context.assertTrue(done[0], "Support-aware repair stalled at stage " + stage[0]
                + ": " + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    private static Map<BlockPos, String> blueprint(Blueprint blueprint, BlockPos origin) {
        Map<BlockPos, String> result = new LinkedHashMap<>();
        blueprint.placements().forEach(part -> result.put(origin.add(part.x(), part.y(), part.z()), part.blockId()));
        return result;
    }

    private static void buildSupported(TestContext context, Map<BlockPos, String> plan) {
        int placed = 0;
        while (placed < plan.size()) {
            boolean progressed = false;
            for (var entry : plan.entrySet()) {
                if (!context.getWorld().getBlockState(entry.getKey()).isAir()) continue;
                BlockState after = state(entry.getValue());
                if (!LiveStructuralSupport.canPlace(context.getWorld(), plan, entry.getKey(), after)) continue;
                context.getWorld().setBlockState(entry.getKey(), after);
                placed++;
                progressed = true;
                var report = LiveStructuralSupport.assess(context.getWorld(), plan);
                context.assertTrue(report.supported().size() == placed && report.unsupported().isEmpty()
                                && report.missing().size() == plan.size() - placed && report.unloaded().isEmpty(),
                        "A placement produced an unsupported real block at " + entry.getKey());
            }
            context.assertTrue(progressed, "Actual blueprint cannot complete using existing support: "
                    + LiveStructuralSupport.assess(context.getWorld(), plan));
        }
        context.assertTrue(LiveStructuralSupport.assess(context.getWorld(), plan).stable(), "Completed blueprint lacks support");
    }

    private static BlockState state(String block) { return Registries.BLOCK.get(Identifier.of(block)).getDefaultState(); }

    private static BlockPos position(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }

    private static int count(JsonObject value, String category, String item) {
        JsonObject items = value.getAsJsonObject(category);
        return items.has(item) ? items.get(item).getAsInt() : 0;
    }

    private static void assertBalance(TestContext context, BlockPos barrel, JsonObject saved) {
        Map<String, Integer> actual = new HashMap<>();
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (!stack.isEmpty()) actual.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        for (var entry : saved.getAsJsonArray("residents")) {
            JsonObject worker = entry.getAsJsonObject();
            worker.getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            worker.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        Set<String> all = new HashSet<>(actual.keySet());
        for (String ledger : List.of("initialItems", "produced", "crafted", "consumed", "imported", "exported")) {
            all.addAll(saved.getAsJsonObject(ledger).keySet());
        }
        for (String item : all) {
            int expected = count(saved, "initialItems", item) + count(saved, "produced", item) + count(saved, "crafted", item)
                    + count(saved, "imported", item) - count(saved, "consumed", item) - count(saved, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Support-aware repair resource imbalance for " + item);
        }
    }
}
