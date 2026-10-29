package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Native world damage must update the durable colony, even while its task clock is paused. */
public final class ResidentMortalityGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 2600)
    public void survivorWalksToEstateAndResumesInterruptedRecoveryWithoutDuplicatingWood(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.BREAD, 16));
        SettlementFixture.oak(context, 20, 20);
        Path journal = freshJournal(context, "estate-recovery");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 2, journal)};
        colony[0].setPaused(false);
        int[] deadIndex = {-1};
        boolean[] resumed = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                if (deadIndex[0] < 0) {
                    for (int index = 0; index < 2; index++) {
                        if (!person(state, index).getAsJsonObject("cargo").has("minecraft:oak_log")) continue;
                        deadIndex[0] = index;
                        String id = person(state, index).get("id").getAsString();
                        colony[0].residents().stream().filter(entity -> entity.residentId().equals(id)).findFirst().orElseThrow()
                                .damage(world.getDamageSources().generic(), 1000);
                        return;
                    }
                    return;
                }
                int survivor = 1 - deadIndex[0];
                if (!resumed[0] && person(state, survivor).get("task").getAsString().equals("TAKE_ESTATE")) {
                    colony[0].close();
                    colony[0] = LiveSettlement.open(world.getServer(), journal);
                    context.assertTrue(person(colony[0].snapshot(), survivor).get("task").getAsString().equals("TAKE_ESTATE"),
                            "Saving lost the selected estate recovery task");
                    colony[0].setPaused(false);
                    resumed[0] = true;
                    return;
                }
                if (!resumed[0] || !person(state, deadIndex[0]).getAsJsonObject("cargo").isEmpty()) return;
                context.assertTrue(person(state, survivor).getAsJsonObject("cargo").get("minecraft:oak_log").getAsInt() == 4,
                        "Survivor failed to receive the deceased worker's exact four harvested logs");
                colony[0].close();
                try (var restored = LiveSettlement.open(world.getServer(), journal)) {
                    restored.tick();
                    context.assertTrue(person(restored.snapshot(), deadIndex[0]).getAsJsonObject("cargo").isEmpty()
                                    && person(restored.snapshot(), survivor).getAsJsonObject("cargo").get("minecraft:oak_log").getAsInt() == 4,
                            "Reload duplicated or lost estate cargo after the ownership transfer");
                    context.assertTrue(restored.residents().size() == 1, "Estate recovery revived its deceased owner");
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(2590, () -> context.assertTrue(done[0], "Estate recovery stalled: " + colony[0].status()
                + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 8000)
    public void survivingHaulerRecoversExactEstateStackAndFinishesRelocation(TestContext context) throws IOException {
        var origin = SettlementFixture.prepare(context);
        var destination = origin.south(16);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(origin, Blocks.BARREL.getDefaultState());
        world.setBlockState(origin.add(0, -1, -8), Blocks.WATER.getDefaultState());
        world.setBlockState(origin.add(0, -1, 22), Blocks.WATER.getDefaultState());
        var barrel = (BarrelBlockEntity) world.getBlockEntity(origin);
        var heirlooms = new ItemStack(Items.DIAMOND, 17);
        heirlooms.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Recover the exact family heirlooms"));
        barrel.setStack(0, heirlooms.copy());
        barrel.setStack(1, new ItemStack(Items.OAK_LOG, 64));
        barrel.setStack(2, new ItemStack(Items.OAK_LOG, 64));
        barrel.setStack(3, new ItemStack(Items.BREAD, 64));
        Path journal = freshJournal(context, "haul-estate-recovery");
        LiveSettlement[] colony = {LiveSettlement.create(world, origin, 2, journal)};
        colony[0].setPaused(true);
        context.runAtTick(5, () -> {
            try { colony[0].relocate(destination); colony[0].setPaused(false); }
            catch (IOException exception) { throw new RuntimeException(exception); }
        });
        String[] deceased = {null};
        String[] exactHaul = {null};
        boolean[] resumedTransfer = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                if (deceased[0] == null) {
                    for (var entry : state.getAsJsonArray("residents")) {
                        JsonObject person = entry.getAsJsonObject();
                        if (person.get("haul").isJsonNull() || !person.get("haul").getAsString().contains("minecraft:diamond")) continue;
                        deceased[0] = person.get("id").getAsString();
                        exactHaul[0] = person.get("haul").getAsString();
                        colony[0].residents().stream().filter(entity -> entity.residentId().equals(deceased[0])).findFirst().orElseThrow()
                                .damage(world.getDamageSources().generic(), 1000);
                        return;
                    }
                    return;
                }
                if (!resumedTransfer[0]) {
                    for (var entry : state.getAsJsonArray("residents")) {
                        JsonObject person = entry.getAsJsonObject();
                        if (person.get("health").getAsDouble() <= 0 || person.get("haul").isJsonNull()) continue;
                        if (!person.get("haul").getAsString().equals(exactHaul[0])) continue;
                        colony[0].close();
                        colony[0] = LiveSettlement.open(world.getServer(), journal);
                        colony[0].setPaused(false);
                        resumedTransfer[0] = true;
                        return;
                    }
                }
                if (!colony[0].stockpile().equals(destination) || !state.get("relocation").isJsonNull()) return;
                context.assertTrue(resumedTransfer[0], "Move completed without testing recovered exact cargo across reload");
                var moved = (BarrelBlockEntity) world.getBlockEntity(destination);
                int diamonds = 0;
                for (int slot = 0; slot < moved.size(); slot++) {
                    var stack = moved.getStack(slot);
                    if (!stack.isOf(Items.DIAMOND)) continue;
                    context.assertTrue(ItemStack.areItemsAndComponentsEqual(stack, heirlooms), "Estate recovery flattened custom item components");
                    diamonds += stack.getCount();
                }
                context.assertTrue(diamonds == 17, "Estate hauling duplicated or lost heirlooms");
                context.assertTrue(colony[0].residents().size() == 1, "Relocation resurrected a deceased hauler");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(7990, () -> context.assertTrue(done[0], "Relocation halted after hauler death: " + colony[0].status()
                + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void rejectedAndLethalHitsDoNotDuplicateInjuryNotifications(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        try (var colony = LiveSettlement.create(world, barrel, 1, freshJournal(context, "injury-listener"))) {
            colony.setPaused(true);
            var resident = colony.residents().getFirst();
            int[] notifications = {0};
            resident.setDamageListener((victim, source) -> {
                notifications[0]++;
                // A nested, stronger hit causes additional native damage but must not recurse.
                victim.damage(source, 6);
            });
            resident.damage(world.getDamageSources().generic(), 4);
            context.assertTrue(notifications[0] == 1, "Injury listener recursed on a nested hit");
            resident.damage(world.getDamageSources().generic(), 4);
            context.assertTrue(notifications[0] == 1, "Rejected invulnerability-window hit emitted another injury");
            resident.damage(world.getDamageSources().generic(), 1000);
            context.assertTrue(notifications[0] == 1, "Lethal hit emitted both injury and death callbacks");
            context.assertTrue(person(colony.snapshot(), 0).get("health").getAsDouble() == 0,
                    "Lethal hit failed to report durable death");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void pausedDeathIsDurableImmediatelyAndDoesNotResurrect(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        Path journal = freshJournal(context, "paused-death");
        try (var colony = LiveSettlement.create(world, barrel, 2, journal)) {
            colony.setPaused(true);
            var victim = colony.residents().getFirst();
            context.assertTrue(victim.damage(world.getDamageSources().generic(), 1000), "Resident ignored native lethal damage");
            context.assertTrue(person(WorldTransactionStore.open(journal).state(), 0).get("health").getAsDouble() == 0,
                    "Death was not persisted inside the native callback before the next controller tick");
            context.assertTrue(colony.status().contains("alive=1/2"), "Paused colony still counts the victim as alive");
            for (int i = 0; i < 5; i++) colony.tick();
            context.assertTrue(colony.residents().size() == 1, "Paused tick resurrected or retained the dead projection");
            context.assertTrue(colony.snapshot().get("tick").getAsLong() == 0, "Death reconciliation advanced paused time");
            long events = java.util.stream.StreamSupport.stream(colony.snapshot().getAsJsonArray("history").spliterator(), false)
                    .filter(event -> event.getAsString().contains("resident-1 died")).count();
            context.assertTrue(events == 1, "One death was recorded more than once");
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try (var restored = LiveSettlement.open(world.getServer(), journal)) {
                restored.tick();
                context.assertTrue(restored.status().contains("alive=1/2") && restored.residents().size() == 1,
                        "Reload resurrected the killed resident");
                context.assertTrue(restored.residents().getFirst().residentId().equals("resident-2"), "Wrong identity survived");
            }
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void pausedNativeInjurySurvivesSaveAndProjectionRecreation(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        Path journal = freshJournal(context, "paused-injury");
        double health;
        try (var colony = LiveSettlement.create(world, barrel, 1, journal)) {
            colony.setPaused(true);
            var resident = colony.residents().getFirst();
            context.assertTrue(resident.damage(world.getDamageSources().generic(), 4), "Resident ignored physical injury");
            float nativeHealth = resident.getHealth();
            colony.tick();
            health = person(colony.snapshot(), 0).get("health").getAsDouble();
            context.assertTrue(health > 0 && health < 100 && Math.abs(health - nativeHealth * 5) < 0.001,
                    "Physical health and ledger health use inconsistent scales");
            // Chunk unload and a normal close discard a projection; they are not biological death.
            resident.discard();
            colony.tick();
            context.assertTrue(colony.residents().size() == 1 && colony.residents().getFirst() != resident,
                    "A harmless projection discard was mistaken for death");
            context.assertTrue(Math.abs(colony.residents().getFirst().getHealth() * 5 - health) < 0.001,
                    "Recreated projection healed the physical injury");
        }
        try (var restored = LiveSettlement.open(world.getServer(), journal)) {
            restored.tick();
            context.assertTrue(Math.abs(person(restored.snapshot(), 0).get("health").getAsDouble() - health) < 0.001,
                    "Saved injury disappeared on reload");
            context.assertTrue(Math.abs(restored.residents().getFirst().getHealth() * 5 - health) < 0.001,
                    "Reloaded entity has different health from its journal");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1600)
    public void killedHarvesterKeepsExactCargoWithoutDropsAcrossReload(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        SettlementFixture.oak(context, 20, 20);
        Path journal = freshJournal(context, "harvester-death");
        var colony = LiveSettlement.create(world, barrel, 1, journal);
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject worker = person(colony.snapshot(), 0);
                if (!worker.getAsJsonObject("cargo").has("minecraft:oak_log")) return;
                JsonObject cargo = worker.getAsJsonObject("cargo").deepCopy();
                JsonObject produced = colony.snapshot().getAsJsonObject("produced").deepCopy();
                var victim = colony.residents().getFirst();
                var area = victim.getBoundingBox().expand(4);
                int drops = world.getEntitiesByClass(ItemEntity.class, area, Entity::isAlive).size();
                colony.setPaused(true);
                victim.damage(world.getDamageSources().generic(), 1000);
                colony.tick();
                context.assertTrue(person(colony.snapshot(), 0).getAsJsonObject("cargo").equals(cargo),
                        "Killing a worker erased or transformed carried items");
                context.assertTrue(world.getEntitiesByClass(ItemEntity.class, area, Entity::isAlive).size() == drops,
                        "Death dropped a duplicate of ledger-owned cargo");
                colony.close();
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (var restored = LiveSettlement.open(world.getServer(), journal)) {
                        restored.tick(); // Includes a real physical barrel + retained estate balance check.
                        context.assertTrue(restored.residents().isEmpty(), "Dead harvester was respawned after reload");
                        context.assertTrue(person(restored.snapshot(), 0).getAsJsonObject("cargo").equals(cargo)
                                && restored.snapshot().getAsJsonObject("produced").equals(produced),
                                "Reload duplicated or lost harvested resources");
                    }
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(1590, () -> context.assertTrue(done[0], "Harvester never acquired cargo: " + colony.status()));
    }

    private static JsonObject person(JsonObject state, int index) {
        return state.getAsJsonArray("residents").get(index).getAsJsonObject();
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        return root.resolve(name + "-" + java.util.UUID.randomUUID() + ".json");
    }
}
