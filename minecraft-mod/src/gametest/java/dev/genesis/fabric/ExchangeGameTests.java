package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.production.ToolCatalog;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.LiveItemExchange;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.fabricmc.fabric.api.transfer.v1.item.InventoryStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.StorageUtil;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.minecraft.block.Blocks;
import net.minecraft.block.HopperBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.Inventories;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.WorldSavePath;
import net.minecraft.world.GameMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Real inventory boundaries: vanilla hoppers, Fabric wrappers and an already-open barrel screen. */
public final class ExchangeGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 220)
    public void damagedStoneAndIronToolsRoundTripWithoutFlatteningComponents(TestContext context) throws IOException {
        BlockPos stock = SettlementFixture.prepare(context);
        var inventory = barrel(context, stock);
        var input = barrel(context, stock.add(-4, 0, 4));
        var output = barrel(context, stock.add(0, 0, 4));
        List<ItemStack> accepted = new ArrayList<>();
        for (Item item : List.of(Items.STONE_PICKAXE, Items.STONE_AXE, Items.STONE_HOE,
                Items.IRON_PICKAXE, Items.IRON_AXE, Items.IRON_HOE)) {
            var damaged = new ItemStack(item);
            damaged.setDamage(damaged.getMaxDamage() - 1);
            input.setStack(accepted.size(), damaged.copy());
            accepted.add(damaged);
        }
        for (var tool : ToolCatalog.tools().values()) {
            var damaged = new ItemStack(Registries.ITEM.get(net.minecraft.util.Identifier.of(tool.itemId())));
            context.assertTrue(damaged.getMaxDamage() == tool.maxUses(), "Tool catalog differs from actual Minecraft durability");
            damaged.setDamage(tool.maxUses() - 1);
            context.assertTrue(LiveItemExchange.acceptableImport(damaged), "Supported one-use tool was rejected: " + tool.itemId());
        }
        var named = new ItemStack(Items.STONE_AXE);
        named.setDamage(23);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Retain the original named tool"));
        var enchanted = new ItemStack(Items.IRON_PICKAXE);
        enchanted.setDamage(71);
        enchanted.addEnchantment(context.getWorld().getRegistryManager().get(net.minecraft.registry.RegistryKeys.ENCHANTMENT)
                .getEntry(net.minecraft.enchantment.Enchantments.UNBREAKING).orElseThrow(), 1);
        var modified = new ItemStack(Items.STONE_HOE);
        modified.set(DataComponentTypes.MAX_DAMAGE, 999);
        modified.setDamage(20);
        var exhausted = new ItemStack(Items.IRON_HOE);
        exhausted.setDamage(exhausted.getMaxDamage());
        List<ItemStack> rejected = List.of(named, enchanted, modified, exhausted);
        for (int index = 0; index < rejected.size(); index++) {
            var original = rejected.get(index);
            context.assertTrue(!LiveItemExchange.acceptableImport(original), "Special or exhausted tool was accepted");
            input.setStack(accepted.size() + index, original.copy());
        }
        Path journal = freshJournal(context, "advanced-tool-exchange");
        var colony = LiveSettlement.create(context.getWorld(), stock, 1, journal);
        colony.configureInput(input.getPos());
        colony.configureOutput(output.getPos());
        for (ItemStack expected : accepted) colony.setExportReserve(Registries.ITEM.getId(expected.getItem()).toString(), 0);
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                assertConserved(context, colony);
                if (context.getTick() < 160) return;
                for (int index = 0; index < accepted.size(); index++) {
                    ItemStack expected = accepted.get(index);
                    String id = Registries.ITEM.getId(expected.getItem()).getPath();
                    context.assertTrue(input.getStack(index).isEmpty() && findExact(output, expected)
                                    && count(output, expected.getItem()) == 1 && count(inventory, expected.getItem()) == 0,
                            "Damaged tool did not complete an exact import/export round trip: " + id);
                    context.assertTrue(counter(colony.snapshot(), "imported", id) == 1
                                    && counter(colony.snapshot(), "exported", id) == 1,
                            "Tool import/export ledger does not match the physical inventories: " + id);
                }
                for (int index = 0; index < rejected.size(); index++) context.assertTrue(
                        ItemStack.areEqual(input.getStack(accepted.size() + index), rejected.get(index)),
                        "Rejected tool lost its original name, enchantment, components or damage");
                colony.close();
                try (var reopened = LiveSettlement.open(context.getWorld().getServer(), journal)) {
                    assertConserved(context, reopened);
                    for (ItemStack expected : accepted) context.assertTrue(findExact(output, expected)
                            && count(output, expected.getItem()) == 1, "Reload duplicated or repaired a transferred tool");
                    for (int index = 0; index < rejected.size(); index++) context.assertTrue(
                            ItemStack.areEqual(input.getStack(accepted.size() + index), rejected.get(index)),
                            "Reload changed a rejected component-bearing tool");
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 160)
    public void failedBaselineFlushMovesNothingAndFullStockpileKeepsUnacceptedInput(TestContext context) throws Exception {
        BlockPos stock = SettlementFixture.prepare(context);
        var inventory = barrel(context, stock);
        inventory.setStack(0, new ItemStack(Items.OAK_PLANKS, 62));
        for (int slot = 1; slot < inventory.size(); slot++) inventory.setStack(slot, new ItemStack(Items.STONE, 64));
        var input = barrel(context, stock.add(-4, 0, 4));
        input.setStack(0, new ItemStack(Items.OAK_PLANKS, 8));
        Path file = freshJournal(context, "exchange-before-flush");
        var initial = LiveSettlement.create(context.getWorld(), stock, 1, file);
        initial.configureInput(input.getPos());
        initial.setPaused(false);
        LiveSettlement[] colonies = {initial};
        var field = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var failures = (java.util.concurrent.atomic.AtomicReference<IOException>) field.get(context.getWorld().getServer());
        boolean[] injected = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            var colony = colonies[0];
            try {
                if (!injected[0] && colony.snapshot().get("tick").getAsLong() == 19) {
                    IOException prior = failures.get();
                    context.assertTrue(prior == null, "Server already has a real save failure");
                    boolean rejected = false;
                    failures.set(new IOException("Injected failure saving the external BEFORE baseline"));
                    try { colony.tick(); }
                    catch (IOException expected) { rejected = true; }
                    finally { failures.set(prior); }
                    context.assertTrue(rejected && count(inventory, Items.OAK_PLANKS) == 62
                            && count(input, Items.OAK_PLANKS) == 8 && counter(colony.snapshot(), "imported", "oak_planks") == 0
                            && WorldTransactionStore.open(file).pending().isEmpty(),
                            "Failed BEFORE flush transferred items or persisted an ungrounded journal");
                    context.assertTrue(colony.snapshot().get("paused").getAsBoolean()
                            && LiveInventoryProtection.isFrozen(context.getWorld(), input.getPos()),
                            "Failed baseline save did not pause and protect the exchange port");
                    injected[0] = true;
                    colony.close();
                    colonies[0] = LiveSettlement.open(context.getWorld().getServer(), file);
                    colonies[0].setPaused(false);
                    return;
                } else colony.tick();
                assertConserved(context, colony);
                if (context.getTick() < 100) return;
                context.assertTrue(injected[0] && count(inventory, Items.OAK_PLANKS) == 64
                        && count(input, Items.OAK_PLANKS) == 6 && counter(colony.snapshot(), "imported", "oak_planks") == 2,
                        "Import did not honor real partial/full stockpile capacity");
                colony.close();
                try (var restored = LiveSettlement.open(context.getWorld().getServer(), file)) {
                    assertConserved(context, restored);
                    context.assertTrue(count(input, Items.OAK_PLANKS) == 6, "Reopen duplicated or lost the unaccepted input remainder");
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 140)
    public void pairedInventoryRecoveryHandlesEveryPartialWriteAndRejectsComponentConflicts(TestContext context) throws IOException {
        BlockPos stock = SettlementFixture.prepare(context);
        var inventory = barrel(context, stock);
        var input = barrel(context, stock.add(-4, 0, 4));
        var tool = new ItemStack(Items.WOODEN_AXE);
        tool.setDamage(17);
        input.setStack(0, tool.copy());
        Path file = freshJournal(context, "exchange-baseline");
        var colony = LiveSettlement.create(context.getWorld(), stock, 1, file);
        colony.configureInput(input.getPos());
        colony.setPaused(false);
        JsonObject beforeState = colony.snapshot();
        String beforeStock = inventoryNbt(context, inventory);
        String beforePort = inventoryNbt(context, input);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                if (counter(colony.snapshot(), "imported", "wooden_axe") == 0) return;
                colony.close();
                JsonObject afterState = WorldTransactionStore.open(file).state();
                String afterStock = inventoryNbt(context, inventory);
                String afterPort = inventoryNbt(context, input);
                String portKey = "exchange/" + input.getPos().getX() + "/" + input.getPos().getY() + "/" + input.getPos().getZ();
                List<WorldTransactionStore.Change> changes = List.of(
                        new WorldTransactionStore.Change("inventory", beforeStock, afterStock),
                        new WorldTransactionStore.Change(portKey, beforePort, afterPort));
                // The pair and logical after-state come from the successful production transfer above.
                // Reconstruct each possible interrupted physical write, then use production open/read/write/flush.
                for (int mask = 0; mask < 4; mask++) {
                    restoreNbt(context, inventory, beforeStock);
                    restoreNbt(context, input, beforePort);
                    Path replay = freshJournal(context, "exchange-partial-" + mask);
                    preparePending(replay, beforeState, afterState, changes);
                    if ((mask & 1) != 0) restoreNbt(context, inventory, afterStock);
                    if ((mask & 2) != 0) restoreNbt(context, input, afterPort);
                    for (int attempt = 0; attempt < 2; attempt++) {
                        try (var restored = LiveSettlement.open(context.getWorld().getServer(), replay)) {
                            context.assertTrue(inventoryNbt(context, inventory).equals(afterStock)
                                    && inventoryNbt(context, input).equals(afterPort), "Partial paired WAL replay lost exact stacks");
                            context.assertTrue(counter(restored.snapshot(), "imported", "wooden_axe") == 1
                                    && WorldTransactionStore.open(replay).pending().isEmpty(), "Paired replay duplicated its ledger or retained pending entries");
                            context.assertTrue(!LiveInventoryProtection.isFrozen(context.getWorld(), input.getPos()),
                                    "Successful recovery left the ordinary port frozen");
                            assertConserved(context, restored);
                        }
                    }
                }
                restoreNbt(context, inventory, beforeStock);
                restoreNbt(context, input, beforePort);
                Path conflict = freshJournal(context, "exchange-component-conflict");
                preparePending(conflict, beforeState, afterState, changes);
                ItemStack foreign = tool.copy();
                foreign.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Concurrent variant, same item and count"));
                input.setStack(0, foreign);
                input.markDirty();
                String foreignNbt = inventoryNbt(context, input);
                byte[] pendingBytes = Files.readAllBytes(conflict);
                boolean rejected = false;
                try { LiveSettlement.open(context.getWorld().getServer(), conflict); }
                catch (IOException expected) { rejected = true; }
                context.assertTrue(rejected && inventoryNbt(context, inventory).equals(beforeStock)
                        && inventoryNbt(context, input).equals(foreignNbt), "Recovery overwrote a component conflict or wrote the other endpoint first");
                context.assertTrue(java.util.Arrays.equals(pendingBytes, Files.readAllBytes(conflict))
                        && LiveInventoryProtection.isFrozen(context.getWorld(), input.getPos()),
                        "Conflicting recovery discarded WAL or exposed its frozen port");
                var cached = InventoryStorage.of(input, null).getSlot(0);
                try (var transaction = Transaction.openOuter()) {
                    context.assertTrue(cached.extract(ItemVariant.of(foreign), 1, transaction) == 0,
                            "Failed production recovery left the port mutable through Fabric");
                    transaction.commit();
                }
                // Resolve only the fixture's deliberately injected foreign mutation, then retry the real recovery.
                restoreNbt(context, input, beforePort);
                try (var restored = LiveSettlement.open(context.getWorld().getServer(), conflict)) {
                    assertConserved(context, restored);
                    context.assertTrue(findExact(inventory, tool) && input.isEmpty(), "Conflict retry did not restore the exact damaged tool");
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void invalidExchangeConfigurationIsAtomicAndVersionTwoMigratesWithPortsOff(TestContext context) throws IOException {
        BlockPos stock = SettlementFixture.prepare(context);
        barrel(context, stock).setStack(0, new ItemStack(Items.STICK, 9));
        var input = barrel(context, stock.add(-4, 0, 4));
        var output = barrel(context, stock.add(0, 0, 4));
        Path file = freshJournal(context, "exchange-config");
        var colony = LiveSettlement.create(context.getWorld(), stock, 1, file);
        colony.configureInput(input.getPos());
        colony.configureOutput(output.getPos());
        colony.setExportReserve("minecraft:stick", 4);
        for (ThrowingAction invalid : List.<ThrowingAction>of(
                () -> colony.configureInput(stock),
                () -> colony.configureInput(output.getPos()),
                () -> colony.configureOutput(stock.add(0, 0, -2)),
                () -> colony.configureInput(stock.add(30, 0, 0)),
                () -> colony.setExportReserve("minecraft:diamond", 0),
                () -> colony.setExportReserve("minecraft:stick", -1))) {
            JsonObject before = colony.snapshot();
            byte[] bytes = Files.readAllBytes(file);
            boolean rejected = false;
            try { invalid.run(); }
            catch (IllegalArgumentException expected) { rejected = true; }
            context.assertTrue(rejected && colony.snapshot().equals(before) && java.util.Arrays.equals(bytes, Files.readAllBytes(file)),
                    "Invalid exchange configuration mutated the live colony or save");
        }
        colony.removeExportRule("minecraft:stick");
        colony.configureInput(null);
        colony.configureOutput(null);
        context.assertTrue(colony.snapshot().getAsJsonObject("exportReserves").isEmpty()
                && colony.snapshot().get("exchangeInput").isJsonNull() && colony.snapshot().get("exchangeOutput").isJsonNull(),
                "Disabling exchange left active configuration");
        int currentVersion = colony.snapshot().get("version").getAsInt();
        colony.close();
        JsonObject legacy = RelocationGameTests.preRelocationProjection(WorldTransactionStore.open(file).state());
        legacy.addProperty("version", 2);
        legacy.addProperty("tick", 413);
        for (String field : Set.of("imported", "exported", "exchangeInput", "exchangeOutput", "exportReserves")) legacy.remove(field);
        Path oldFile = freshJournal(context, "exchange-version-two");
        WorldTransactionStore.create(oldFile, legacy);
        try (var restored = LiveSettlement.open(context.getWorld().getServer(), oldFile)) {
            JsonObject state = restored.snapshot();
            context.assertTrue(state.get("version").getAsInt() == currentVersion && state.get("exchangeInput").isJsonNull()
                    && state.get("exchangeOutput").isJsonNull() && state.getAsJsonObject("imported").isEmpty()
                    && state.getAsJsonObject("exported").isEmpty() && state.getAsJsonObject("exportReserves").isEmpty()
                    && state.get("smelter").isJsonNull(),
                    "Version two migration activated exchange, smelting or invented resources");
            DevelopmentGameTests.assertNewlyInitializedBiographies(context, state, legacy.get("tick").getAsLong());
            state = RelocationGameTests.preRelocationProjection(state);
            for (String field : Set.of("imported", "exported", "exchangeInput", "exchangeOutput", "exportReserves")) state.remove(field);
            state.addProperty("version", 2);
            legacy.addProperty("paused", true);
            context.assertTrue(state.equals(legacy), "Version two migration changed existing development or inventory state");
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 650)
    public void unloadedAndMissingPortsNeverRecreateOrDuplicateInventories(TestContext context) throws IOException {
        var world = context.getWorld();
        BlockPos stock = new BlockPos(12288, 80, 12288);
        BlockPos portPos = stock.add(-4, 0, 4);
        Path file = freshJournal(context, "unloaded-exchange");
        LiveSettlement[] colony = {null};
        try {
            forceArea(context, stock, true);
            for (int x = -10; x <= 10; x++) for (int z = -10; z <= 10; z++) {
                world.setBlockState(stock.add(x, -1, z), Blocks.DIRT.getDefaultState());
                for (int y = 0; y < 4; y++) world.setBlockState(stock.add(x, y, z), Blocks.AIR.getDefaultState());
            }
            barrel(context, stock);
            barrel(context, portPos).setStack(0, new ItemStack(Items.OAK_PLANKS, 8));
            colony[0] = LiveSettlement.create(world, stock, 1, file);
            colony[0].configureInput(portPos);
            colony[0].setPaused(true);
            colony[0].save();
            forceArea(context, stock, false);
        } catch (IOException | RuntimeException | Error failure) {
            finishExchangeFixture(context, stock, colony[0], file, -1, -1, -1, failure);
            throw failure;
        }
        int[] phase = {0};
        long[] deadline = {0};
        long[] reloadedAt = {-1};
        long[] entityReadyAt = {-1};
        JsonObject[] frozen = {null};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                if (phase[0] == 0 && !world.isChunkLoaded(stock) && !world.isChunkLoaded(portPos)) {
                    frozen[0] = colony[0].snapshot();
                    deadline[0] = context.getTick() + 30;
                    phase[0] = 1;
                } else if (phase[0] == 1 && context.getTick() >= deadline[0]) {
                    context.assertTrue(colony[0].snapshot().equals(frozen[0]) && !world.isChunkLoaded(stock)
                            && !world.isChunkLoaded(portPos), "Exchange loaded its own chunks or advanced while unloaded");
                    forceArea(context, stock, true);
                    reloadedAt[0] = context.getTick();
                    context.assertTrue(count((Inventory) world.getBlockEntity(portPos), Items.OAK_PLANKS) == 8,
                            "Chunk reload lost the external inventory baseline");
                    // Remove an empty output barrel to check that the exchange never recreates one.
                    var output = barrel(context, stock.add(0, 0, 4));
                    colony[0].configureOutput(output.getPos());
                    colony[0].setExportReserve("minecraft:oak_planks", 3);
                    world.setBlockState(output.getPos(), Blocks.AIR.getDefaultState());
                    phase[0] = 2;
                } else if (phase[0] == 2 && exchangeEntityTicksReady(context, colony[0])) {
                    // getChunk makes blocks available synchronously, but native entity
                    // loading is asynchronous. Keep the original 50-tick work window,
                    // starting only when the forced colony can actually move and work.
                    context.assertTrue(colony[0].snapshot().get("paused").getAsBoolean()
                                    && counter(colony[0].snapshot(), "imported", "oak_planks") == 0,
                            "Waiting for native entity ticks advanced the paused exchange");
                    colony[0].setPaused(false);
                    entityReadyAt[0] = context.getTick();
                    deadline[0] = context.getTick() + 50;
                    phase[0] = 3;
                } else if (phase[0] == 3 && context.getTick() >= deadline[0]) {
                    context.assertTrue(exchangeEntityTicksReady(context, colony[0]),
                            "Forced colony lost native entity ticking during the import window");
                    context.assertTrue(world.getBlockState(stock.add(0, 0, 4)).isAir()
                            && counter(colony[0].snapshot(), "exported", "oak_planks") == 0,
                            "A missing output barrel was recreated or exported nonexistent inventory");
                    context.assertTrue(counter(colony[0].snapshot(), "imported", "oak_planks") == 8, "Reload did not resume real imports");
                    assertConserved(context, colony[0]);
                    finishExchangeFixture(context, stock, colony[0], file, phase[0], reloadedAt[0], entityReadyAt[0], null);
                    done[0] = true;
                    context.complete();
                }
            } catch (IOException failure) {
                done[0] = true;
                finishExchangeFixture(context, stock, colony[0], file, phase[0], reloadedAt[0], entityReadyAt[0], failure);
                throw new RuntimeException(failure);
            } catch (RuntimeException | Error failure) {
                done[0] = true;
                finishExchangeFixture(context, stock, colony[0], file, phase[0], reloadedAt[0], entityReadyAt[0], failure);
                throw failure;
            }
        });
        context.runAtTick(625, () -> {
            if (done[0]) return;
            done[0] = true;
            try { context.assertTrue(false, "Exchange chunk transition stalled in phase " + phase[0] + ": " + colony[0].status()); }
            catch (RuntimeException | Error failure) {
                finishExchangeFixture(context, stock, colony[0], file, phase[0], reloadedAt[0], entityReadyAt[0], failure);
                throw failure;
            }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 500)
    public void realHopperInputAndOutputRespectPauseReserveAndConservation(TestContext context) throws IOException {
        BlockPos stock = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BarrelBlockEntity inventory = barrel(context, stock);
        inventory.setStack(0, new ItemStack(Items.STICK, 32));
        BarrelBlockEntity input = barrel(context, stock.add(-4, 0, 4));
        BarrelBlockEntity output = barrel(context, stock.add(0, 0, 4));
        HopperBlockEntity feeder = hopper(context, input.getPos().up(), Direction.DOWN);
        HopperBlockEntity drainer = hopper(context, output.getPos().down(), Direction.EAST);
        BarrelBlockEntity destination = barrel(context, drainer.getPos().east());
        feeder.setStack(0, new ItemStack(Items.OAK_PLANKS, 12));
        var journal = freshJournal(context, "hopper-exchange");
        LiveSettlement[] colony = {LiveSettlement.create(world, stock, 1, journal)};
        colony[0].configureInput(input.getPos());
        colony[0].configureOutput(output.getPos());
        colony[0].setExportReserve("minecraft:stick", 5);
        colony[0].setPaused(true);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                assertConserved(context, colony[0]);
                int planks = count(feeder, Items.OAK_PLANKS) + count(input, Items.OAK_PLANKS) + count(inventory, Items.OAK_PLANKS);
                int sticks = count(inventory, Items.STICK) + count(output, Items.STICK) + count(drainer, Items.STICK)
                        + count(destination, Items.STICK);
                context.assertTrue(planks == 12 && sticks == 32, "Hopper/colony boundary duplicated or lost physical items");
                if (context.getTick() == 40) {
                    context.assertTrue(counter(colony[0].snapshot(), "imported", "oak_planks") == 0
                            && counter(colony[0].snapshot(), "exported", "stick") == 0,
                            "Paused colony transferred port items");
                    colony[0].setPaused(false);
                }
                if (context.getTick() < 350) return;
                context.assertTrue(count(inventory, Items.OAK_PLANKS) == 12 && feeder.isEmpty() && input.isEmpty(),
                        "Real feeder hopper did not supply the settlement");
                context.assertTrue(count(inventory, Items.STICK) == 5 && count(destination, Items.STICK) == 27
                        && output.isEmpty() && drainer.isEmpty(), "Export did not keep the exact configured reserve");
                context.assertTrue(counter(colony[0].snapshot(), "imported", "oak_planks") == 12
                        && counter(colony[0].snapshot(), "exported", "stick") == 27, "Exchange ledger does not match physical transfer");
                colony[0].close();
                var saved = WorldTransactionStore.open(journal).state();
                saved.addProperty("paused", true);
                colony[0] = LiveSettlement.open(world.getServer(), journal);
                context.assertTrue(saved.equals(colony[0].snapshot()), "Reopen changed exchange settings or counters");
                assertConserved(context, colony[0]);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 180)
    public void exchangePreservesComponentsAndAcceptsOnlyRepresentableImports(TestContext context) throws IOException {
        BlockPos stock = SettlementFixture.prepare(context);
        var inventory = barrel(context, stock);
        ItemStack namedPlanks = new ItemStack(Items.OAK_PLANKS, 4);
        namedPlanks.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Keep this name"));
        inventory.setStack(0, namedPlanks.copy());
        inventory.setStack(1, new ItemStack(Items.OAK_PLANKS, 8));
        var input = barrel(context, stock.add(-4, 0, 4));
        var output = barrel(context, stock.add(0, 0, 4));
        ItemStack damaged = new ItemStack(Items.WOODEN_AXE);
        damaged.setDamage(17);
        ItemStack named = new ItemStack(Items.WOODEN_AXE);
        named.setDamage(23);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Do not flatten"));
        ItemStack unusual = new ItemStack(Items.OAK_LOG, 3);
        unusual.set(DataComponentTypes.MAX_STACK_SIZE, 3);
        input.setStack(0, damaged.copy());
        input.setStack(1, named.copy());
        input.setStack(2, unusual.copy());
        input.setStack(3, new ItemStack(Items.DIAMOND, 2));
        output.setStack(0, new ItemStack(Items.OAK_PLANKS, 62));
        for (int slot = 1; slot < output.size(); slot++) output.setStack(slot, new ItemStack(Items.STONE, 64));
        var colony = LiveSettlement.create(context.getWorld(), stock, 1, freshJournal(context, "component-exchange"));
        colony.configureInput(input.getPos());
        colony.configureOutput(output.getPos());
        colony.setExportReserve("minecraft:oak_planks", 3);
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                assertConserved(context, colony);
                if (context.getTick() == 45) {
                    context.assertTrue(counter(colony.snapshot(), "exported", "oak_planks") == 2
                            && output.getStack(0).getCount() == 64, "Partial capacity was not respected");
                    context.assertTrue(ItemStack.areEqual(inventory.getStack(0), namedPlanks), "Export merged incompatible stack components");
                    context.assertTrue(input.getStack(0).isEmpty() && findExact(inventory, damaged), "Damaged wooden tool was not imported intact");
                    context.assertTrue(ItemStack.areEqual(input.getStack(1), named) && ItemStack.areEqual(input.getStack(2), unusual)
                            && count(input, Items.DIAMOND) == 2, "Unsupported import components/items were changed");
                    // Free two real slots. The external inventory is outside the colony ledger.
                    output.setStack(1, ItemStack.EMPTY);
                    output.setStack(2, ItemStack.EMPTY);
                    output.markDirty();
                }
                if (context.getTick() < 100) return;
                context.assertTrue(counter(colony.snapshot(), "exported", "oak_planks") == 9
                        && count(inventory, Items.OAK_PLANKS) == 3, "Export exceeded or undershot the reserve");
                context.assertTrue(findExact(output, namedPlanks), "Export lost custom stack components");
                context.assertTrue(counter(colony.snapshot(), "imported", "wooden_axe") == 1, "Rejected imports entered the ledger");
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 350)
    public void nativeHoppersRespectPrivateStockpileAndFrozenPorts(TestContext context) {
        SettlementFixture.prepare(context);
        var world = context.getWorld();
        Chain privateStock = chain(context, new BlockPos(8, 3, 8));
        Chain frozenPort = chain(context, new BlockPos(20, 3, 8));
        Chain ordinaryPort = chain(context, new BlockPos(32, 3, 8));
        LiveInventoryProtection.bind(world, privateStock.port.getPos(), true);
        LiveInventoryProtection.bind(world, frozenPort.port.getPos(), false);
        LiveInventoryProtection.bind(world, ordinaryPort.port.getPos(), false);
        LiveInventoryProtection.setFrozen(world, frozenPort.port.getPos(), true);
        context.runAtTick(160, () -> {
            assertBlockedChain(context, privateStock);
            assertBlockedChain(context, frozenPort);
            assertDrainedChain(context, ordinaryPort);
            LiveInventoryProtection.setFrozen(world, frozenPort.port.getPos(), false);
        });
        context.runAtTick(320, () -> {
            try {
                assertBlockedChain(context, privateStock);
                assertDrainedChain(context, frozenPort);
                assertDrainedChain(context, ordinaryPort);
                context.complete();
            } finally {
                for (var fixture : new Chain[]{privateStock, frozenPort, ordinaryPort}) {
                    LiveInventoryProtection.unbind(world, fixture.port.getPos());
                }
            }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void cachedFabricSlotsAndOpenScreensRespectInventoryFreeze(TestContext context) {
        BlockPos portPos = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(portPos, Blocks.BARREL.getDefaultState());
        var port = (BarrelBlockEntity) world.getBlockEntity(portPos);
        ItemStack named = new ItemStack(Items.OAK_LOG, 8);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Exact component payload"));
        port.setStack(0, named.copy());
        var storage = InventoryStorage.of(port, null);
        var cachedSlot = storage.getSlot(0);
        var source = new SimpleInventory(new ItemStack(Items.OAK_PLANKS, 4));
        var destination = new SimpleInventory(2);
        // The mock is not registered in PlayerManager: it cannot enable random chunk ticking.
        var player = context.createMockPlayer(GameMode.SURVIVAL);
        var screen = GenericContainerScreenHandler.createGeneric9x3(7, player.getInventory(), port);
        player.getInventory().setStack(0, new ItemStack(Items.STICK, 3));
        LiveInventoryProtection.bind(world, portPos, false);
        try {
            LiveInventoryProtection.setFrozen(world, portPos, true);
            try (var transaction = Transaction.openOuter()) {
                context.assertTrue(cachedSlot.extract(ItemVariant.of(named), 3, transaction) == 0,
                        "A cached slot extracted from a frozen port");
                context.assertTrue(storage.insert(ItemVariant.of(Items.OAK_PLANKS), 4, transaction) == 0,
                        "Fabric inserted into a frozen port");
                transaction.commit();
            }
            context.assertTrue(StorageUtil.move(storage, InventoryStorage.of(destination, null), value -> true, 8, null) == 0,
                    "StorageUtil extracted from a frozen port");
            context.assertTrue(StorageUtil.move(InventoryStorage.of(source, null), storage, value -> true, 4, null) == 0,
                    "StorageUtil inserted into a frozen port");
            screen.onSlotClick(0, 0, SlotActionType.PICKUP, player);
            screen.onSlotClick(0, 0, SlotActionType.QUICK_MOVE, player);
            screen.onSlotClick(54, 0, SlotActionType.QUICK_MOVE, player);
            context.assertTrue(screen.getCursorStack().isEmpty() && ItemStack.areEqual(port.getStack(0), named)
                            && count(player.getInventory(), Items.STICK) == 3 && count(port, Items.STICK) == 0,
                    "An already-open frozen barrel screen changed inventory or cursor");
            context.assertTrue(count(source, Items.OAK_PLANKS) == 4 && destination.isEmpty(),
                    "A rejected transfer decremented its unprotected source");
            LiveInventoryProtection.setFrozen(world, portPos, false);
            try (var transaction = Transaction.openOuter()) {
                context.assertTrue(cachedSlot.extract(ItemVariant.of(named), 3, transaction) == 3,
                        "Unfrozen cached slot remained unusable");
                // Deliberate abort must restore the entire component-bearing stack.
            }
            context.assertTrue(ItemStack.areEqual(port.getStack(0), named), "Aborted Fabric transaction changed stack components");
            context.assertTrue(StorageUtil.move(storage, InventoryStorage.of(destination, null), value -> true, 3, null) == 3,
                    "Unfrozen port did not resume Fabric transfers");
            context.assertTrue(ItemStack.areEqual(destination.getStack(0), named.copyWithCount(3))
                            && ItemStack.areEqual(port.getStack(0), named.copyWithCount(5)),
                    "Successful Fabric transfer lost stack components");
            screen.onSlotClick(0, 0, SlotActionType.PICKUP, player);
            context.assertTrue(ItemStack.areEqual(screen.getCursorStack(), named.copyWithCount(5)) && port.getStack(0).isEmpty(),
                    "Unfrozen barrel screen did not resume normal clicks");
            screen.onSlotClick(0, 0, SlotActionType.PICKUP, player);
            LiveInventoryProtection.bind(world, portPos, true);
            context.assertTrue(StorageUtil.move(storage, InventoryStorage.of(destination, null), value -> true, 5, null) == 0,
                    "Private stockpile was accessible through a previously cached Fabric wrapper");
            context.complete();
        } finally {
            LiveInventoryProtection.unbind(world, portPos);
            screen.onClosed(player);
            player.discard();
        }
    }

    private static Chain chain(TestContext context, BlockPos relative) {
        var world = context.getWorld();
        BlockPos portPos = context.getAbsolutePos(relative);
        world.setBlockState(portPos, Blocks.BARREL.getDefaultState());
        world.setBlockState(portPos.up(), Blocks.HOPPER.getDefaultState().with(HopperBlock.FACING, Direction.DOWN));
        world.setBlockState(portPos.down(), Blocks.HOPPER.getDefaultState().with(HopperBlock.FACING, Direction.EAST));
        world.setBlockState(portPos.down().east(), Blocks.BARREL.getDefaultState());
        var feeder = (HopperBlockEntity) world.getBlockEntity(portPos.up());
        var port = (BarrelBlockEntity) world.getBlockEntity(portPos);
        var drainer = (HopperBlockEntity) world.getBlockEntity(portPos.down());
        var destination = (BarrelBlockEntity) world.getBlockEntity(portPos.down().east());
        feeder.setStack(0, new ItemStack(Items.OAK_LOG, 8));
        port.setStack(0, new ItemStack(Items.OAK_PLANKS, 8));
        feeder.markDirty();
        port.markDirty();
        return new Chain(feeder, port, drainer, destination);
    }

    private static void assertBlockedChain(TestContext context, Chain chain) {
        context.assertTrue(count(chain.feeder, Items.OAK_LOG) == 8 && count(chain.port, Items.OAK_PLANKS) == 8
                        && count(chain.port, Items.OAK_LOG) == 0 && chain.drainer.isEmpty() && chain.destination.isEmpty(),
                "Native hopper mutated a protected inventory or decremented its source");
    }

    private static void assertDrainedChain(TestContext context, Chain chain) {
        context.assertTrue(chain.feeder.isEmpty() && chain.port.isEmpty() && chain.drainer.isEmpty()
                        && count(chain.destination, Items.OAK_LOG) == 8 && count(chain.destination, Items.OAK_PLANKS) == 8,
                "An ordinary port failed to transport all real hopper items");
    }

    private static int count(Inventory inventory, Item item) {
        int total = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (stack.isOf(item)) total += stack.getCount();
        }
        return total;
    }

    private static BarrelBlockEntity barrel(TestContext context, BlockPos position) {
        context.getWorld().setBlockState(position, Blocks.BARREL.getDefaultState());
        return (BarrelBlockEntity) context.getWorld().getBlockEntity(position);
    }

    private static HopperBlockEntity hopper(TestContext context, BlockPos position, Direction direction) {
        context.getWorld().setBlockState(position, Blocks.HOPPER.getDefaultState().with(HopperBlock.FACING, direction));
        return (HopperBlockEntity) context.getWorld().getBlockEntity(position);
    }

    private static boolean findExact(Inventory inventory, ItemStack expected) {
        for (int slot = 0; slot < inventory.size(); slot++) if (ItemStack.areEqual(inventory.getStack(slot), expected)) return true;
        return false;
    }

    private static int counter(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values == null || !values.has("minecraft:" + item) ? 0 : values.get("minecraft:" + item).getAsInt();
    }

    private static void assertConserved(TestContext context, LiveSettlement colony) {
        JsonObject state = colony.snapshot();
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(colony.stockpile());
        Set<String> items = new HashSet<>();
        for (String category : Set.of("initialItems", "produced", "crafted", "consumed", "imported", "exported")) {
            items.addAll(state.getAsJsonObject(category).keySet());
        }
        for (int slot = 0; slot < inventory.size(); slot++) if (!inventory.getStack(slot).isEmpty()) {
            items.add(Registries.ITEM.getId(inventory.getStack(slot).getItem()).toString());
        }
        for (String item : items) {
            String path = item.substring("minecraft:".length());
            int expected = counter(state, "initialItems", path) + counter(state, "produced", path)
                    + counter(state, "crafted", path) + counter(state, "imported", path)
                    - counter(state, "consumed", path) - counter(state, "exported", path);
            int actual = count(inventory, Registries.ITEM.get(net.minecraft.util.Identifier.of(item)));
            for (var entry : state.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                actual += counter(resident, "cargo", path);
                if (resident.getAsJsonObject("tools").has(item)) actual++;
            }
            context.assertTrue(actual == expected, "Exchange conservation failed for " + item);
        }
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        return root.resolve(name + "-" + java.util.UUID.randomUUID() + ".json");
    }

    private static String inventoryNbt(TestContext context, Inventory inventory) {
        var stacks = DefaultedList.ofSize(inventory.size(), ItemStack.EMPTY);
        for (int slot = 0; slot < inventory.size(); slot++) stacks.set(slot, inventory.getStack(slot).copy());
        var nbt = new NbtCompound();
        Inventories.writeNbt(nbt, stacks, context.getWorld().getRegistryManager());
        return nbt.toString();
    }

    private static void restoreNbt(TestContext context, Inventory inventory, String value) throws IOException {
        try {
            var stacks = DefaultedList.ofSize(inventory.size(), ItemStack.EMPTY);
            Inventories.readNbt(StringNbtReader.parse(value), stacks, context.getWorld().getRegistryManager());
            for (int slot = 0; slot < inventory.size(); slot++) inventory.setStack(slot, stacks.get(slot));
            inventory.markDirty();
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) { throw new IOException(exception); }
    }

    private static void preparePending(Path file, JsonObject before, JsonObject after,
                                       List<WorldTransactionStore.Change> changes) throws IOException {
        var store = WorldTransactionStore.create(file, before);
        try {
            store.transact(after, changes, new WorldTransactionStore.WorldAccess() {
                @Override public String read(String key) {
                    return changes.stream().filter(change -> change.key().equals(key)).findFirst().orElseThrow().before();
                }
                @Override public void write(String key, String value) throws IOException {
                    throw new IOException("Fixture interruption after durable WAL, before physical writes");
                }
                @Override public void flush() { throw new AssertionError("Preparation must not checkpoint the pending pair"); }
            });
            throw new AssertionError("Fixture did not interrupt pending transaction");
        } catch (IOException expected) {
            if (WorldTransactionStore.open(file).pending().size() != changes.size()) throw expected;
        }
    }

    private static boolean exchangeEntityTicksReady(TestContext context, LiveSettlement colony) {
        var world = context.getWorld();
        if (!world.shouldTickEntity(colony.stockpile())) return false;
        for (var value : colony.snapshot().getAsJsonArray("residents")) {
            JsonObject resident = value.getAsJsonObject();
            if (resident.get("health").getAsDouble() > 0 && !world.shouldTickEntity(BlockPos.ofFloored(
                    resident.get("x").getAsDouble(), resident.get("y").getAsDouble(), resident.get("z").getAsDouble()))) return false;
        }
        return true;
    }

    private static JsonObject exchangeChunkObservation(TestContext context, BlockPos position) {
        var world = context.getWorld();
        var observed = new JsonObject();
        observed.addProperty("position", position.toShortString());
        observed.addProperty("chunkLoaded", world.isChunkLoaded(position));
        observed.addProperty("entityTicking", world.shouldTickEntity(position));
        var chunk = world.getChunkManager().getWorldChunk(position.getX() >> 4, position.getZ() >> 4);
        observed.addProperty("nativeChunkLevel", chunk == null ? "UNAVAILABLE" : chunk.getLevelType().name());
        if (world.isChunkLoaded(position) && world.getBlockEntity(position) instanceof Inventory inventory)
            observed.addProperty("oakPlanks", count(inventory, Items.OAK_PLANKS));
        return observed;
    }

    /** Retain the actual native readiness and failure state before removing this fixture's forced area. */
    private static void finishExchangeFixture(TestContext context, BlockPos stock, LiveSettlement colony,
                                               Path file, int phase, long reloadedAt, long readyAt, Throwable failure) {
        try {
            var evidence = new JsonObject();
            evidence.addProperty("scope", "Physical exchange unload/reload GameTest before cleanup");
            evidence.addProperty("result", failure == null ? "ASSERTIONS_PASSED_BEFORE_CLEANUP" : "FAILED");
            if (failure != null) evidence.addProperty("failure", failure.toString());
            evidence.addProperty("phase", phase); evidence.addProperty("testTick", context.getTick());
            evidence.addProperty("fullReloadAtTestTick", reloadedAt);
            evidence.addProperty("nativeEntityReadyAtTestTick", readyAt);
            if (readyAt >= 0) evidence.addProperty("nativeReadinessWaitTicks", readyAt - reloadedAt);
            evidence.addProperty("worldTicking", context.getWorld().getTickManager().shouldTick());
            evidence.add("stockpile", exchangeChunkObservation(context, stock));
            evidence.add("input", exchangeChunkObservation(context, stock.add(-4, 0, 4)));
            evidence.add("missingOutput", exchangeChunkObservation(context, stock.add(0, 0, 4)));
            if (colony != null) {
                evidence.addProperty("status", colony.status());
                JsonObject state = colony.snapshot(); evidence.add("state", state);
                var positions = new com.google.gson.JsonArray();
                for (var value : state.getAsJsonArray("residents")) {
                    JsonObject resident = value.getAsJsonObject();
                    var observed = exchangeChunkObservation(context, BlockPos.ofFloored(resident.get("x").getAsDouble(),
                            resident.get("y").getAsDouble(), resident.get("z").getAsDouble()));
                    observed.addProperty("id", resident.get("id").getAsString()); positions.add(observed);
                }
                evidence.add("residents", positions);
            }
            Files.writeString(file.resolveSibling(file.getFileName() + ".observation-" + java.util.UUID.randomUUID() + ".json"),
                    evidence.toString(), StandardOpenOption.CREATE_NEW);
        } catch (IOException | RuntimeException | Error captureFailure) {
            if (failure != null) failure.addSuppressed(captureFailure);
            else throw new RuntimeException(captureFailure);
        } finally {
            try { if (colony != null) colony.close(); }
            catch (IOException | RuntimeException closeFailure) {
                if (failure != null) failure.addSuppressed(closeFailure);
                else throw new RuntimeException(closeFailure);
            } finally { forceArea(context, stock, false); }
        }
    }

    private static void forceArea(TestContext context, BlockPos center, boolean force) {
        var world = context.getWorld();
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            int chunkX = (center.getX() >> 4) + x;
            int chunkZ = (center.getZ() >> 4) + z;
            world.setChunkForced(chunkX, chunkZ, force);
            if (force) world.getChunk(chunkX, chunkZ);
        }
    }

    @FunctionalInterface private interface ThrowingAction { void run() throws IOException; }

    private record Chain(HopperBlockEntity feeder, BarrelBlockEntity port,
                         HopperBlockEntity drainer, BarrelBlockEntity destination) { }
}
