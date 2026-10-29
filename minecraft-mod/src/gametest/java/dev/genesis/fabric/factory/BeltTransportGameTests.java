package dev.genesis.fabric.factory;

import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerSyncHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.GameMode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** Two physical lanes share exact native inventories and the normal checked transaction path. */
public final class BeltTransportGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void oneJammedLaneDoesNotStopTheOtherOrOverrideItsEightItemCellLimit(TestContext context) throws Exception {
        var world = context.getWorld(); var source = origin(context); var target = source.east();
        var named = named(Items.IRON_INGOT, 8, "right lane"); named.set(DataComponentTypes.MAX_STACK_SIZE, 99);
        try {
            belt(world, source, "express_belt", Direction.EAST); belt(world, target, "transport_belt", Direction.EAST);
            edit(world, source, state -> { state.items.set(0, new ItemStack(Items.COPPER_INGOT, 8)); state.items.set(1, named.copy()); });
            edit(world, target, state -> { for (int slot = 0; slot < 8; slot += 2) state.items.set(slot, new ItemStack(Items.STONE, 8)); });
            try (var session = FactorySession.open(world, path(context, "independent"))) {
                session.track(source); cycle(session);
                context.assertTrue(state(world, source).items.get(0).getCount() == 8
                        && state(world, source).items.get(1).getCount() == 4 && state(world, target).items.get(7).getCount() == 4,
                        "An obstructed left lane stopped the right lane or changed the per-lane express speed");
                cycle(session);
                context.assertTrue(state(world, source).items.get(1).isEmpty() && state(world, target).items.get(7).getCount() == 8
                        && ItemStack.areItemsAndComponentsEqual(named, state(world, target).items.get(7)),
                        "Right-lane transfer lost item components or exceeded its eight-item cell");
                var before = state(world, source); cycle(session);
                context.assertTrue(state(world, source).sameAs(before) && count(world, Items.COPPER_INGOT, source, target) == 8
                        && count(world, Items.IRON_INGOT, source, target) == 8, "A jammed pair consumed or duplicated cargo");
            }
            context.complete();
        } finally { clear(world, source, target); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void cargoAdvancesOnlyOnePhysicalCellPerBatchInEitherQueueOrder(TestContext context) throws Exception {
        var world = context.getWorld(); var base = origin(context);
        for (int reverse = 0; reverse < 2; reverse++) {
            var first = base.south(reverse * 4); var second = first.east(); var third = second.east();
            try {
                for (var pos : List.of(first, second, third)) belt(world, pos, "express_belt", Direction.EAST);
                edit(world, first, state -> { state.items.set(0, named(Items.COPPER_INGOT, 4, "lane zero")); state.items.set(1, named(Items.IRON_INGOT, 4, "lane one")); });
                try (var session = FactorySession.open(world, path(context, "cell-credit-" + reverse))) {
                    for (var pos : reverse == 0 ? List.of(first, second, third) : List.of(third, second, first)) session.track(pos);
                    for (int expectedSlot : new int[]{6, 4, 2, 0}) {
                        cycle(session);
                        var middle = state(world, second);
                        context.assertTrue(middle.items.get(expectedSlot).isOf(Items.COPPER_INGOT)
                                && middle.items.get(expectedSlot).getCount() == 4 && middle.items.get(expectedSlot + 1).isOf(Items.IRON_INGOT)
                                && middle.items.get(expectedSlot + 1).getCount() == 4 && total(state(world, third)) == 0,
                                "New or shifted cargo received another movement credit in this batch; expected cell " + expectedSlot + ", reverse=" + reverse);
                        context.assertTrue(total(middle) == 8 && total(state(world, first)) == 0, "Physical movement changed the two-lane balance");
                    }
                    cycle(session);
                    context.assertTrue(state(world, third).items.get(6).getCount() == 4 && state(world, third).items.get(7).getCount() == 4
                            && total(state(world, second)) == 0, "Head cargo did not move to the next block's corresponding tail");
                }
            } finally { clear(world, first, second, third); }
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void soleUpstreamTurnsRetainLanesButSideFeedsUseOnlyTheNearestLane(TestContext context) throws Exception {
        var world = context.getWorld(); var target = origin(context); var south = target.south(); var north = target.north(); var rear = target.west();
        try {
            belt(world, target, "express_belt", Direction.EAST); belt(world, south, "express_belt", Direction.NORTH);
            edit(world, south, state -> { state.items.set(0, new ItemStack(Items.COPPER_INGOT, 4)); state.items.set(1, new ItemStack(Items.IRON_INGOT, 4)); });
            try (var session = FactorySession.open(world, path(context, "turn"))) {
                session.track(south); cycle(session);
                context.assertTrue(state(world, target).items.get(6).isOf(Items.COPPER_INGOT)
                        && state(world, target).items.get(7).isOf(Items.IRON_INGOT), "A sole 90-degree upstream mixed its lanes");
            }
            empty(world, target); empty(world, south); belt(world, rear, "transport_belt", Direction.EAST);
            edit(world, south, state -> { state.items.set(0, new ItemStack(Items.COPPER_INGOT, 4)); state.items.set(1, new ItemStack(Items.COPPER_INGOT, 4)); });
            edit(world, target, state -> state.items.set(7, new ItemStack(Items.STONE, 8)));
            try (var session = FactorySession.open(world, path(context, "side-south"))) {
                session.track(south); cycle(session);
                context.assertTrue(total(state(world, south)) == 8 && state(world, target).items.get(6).isEmpty(),
                        "A blocked southern side feed spilled into the farther northern lane");
                edit(world, target, state -> state.items.set(7, ItemStack.EMPTY)); cycle(session);
                context.assertTrue(state(world, target).items.get(7).isOf(Items.COPPER_INGOT)
                        && state(world, target).items.get(7).getCount() == 8 && state(world, target).items.get(6).isEmpty()
                        && total(state(world, south)) == 0, "Southern side feed did not use only the nearest right lane");
            }
            belt(world, north, "express_belt", Direction.SOUTH);
            edit(world, north, state -> { state.items.set(0, new ItemStack(Items.IRON_INGOT, 4)); state.items.set(1, new ItemStack(Items.IRON_INGOT, 4)); });
            try (var session = FactorySession.open(world, path(context, "side-north"))) {
                session.track(north); cycle(session);
                context.assertTrue(state(world, target).items.get(6).isOf(Items.IRON_INGOT)
                        && state(world, target).items.get(6).getCount() == 8 && state(world, target).items.get(7).isOf(Items.COPPER_INGOT),
                        "Northern side feed used the wrong physical lane");
            }
            empty(world, target); empty(world, rear);
            world.setBlockState(target, world.getBlockState(target).with(FactoryNodeBlock.FACING, Direction.WEST));
            edit(world, rear, state -> { state.items.set(0, new ItemStack(Items.GOLD_INGOT, 2)); state.items.set(1, new ItemStack(Items.IRON_INGOT, 2)); });
            try (var session = FactorySession.open(world, path(context, "opposed"))) {
                session.track(rear); cycle(session);
                context.assertTrue(total(state(world, rear)) == 4 && total(state(world, target)) == 0, "Opposed belts accepted head-on cargo");
            }
            context.complete();
        } finally { clear(world, target, south, north, rear); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void splitterAlternatesEachLaneIndependentlyAndUndergroundKeepsLaneIdentity(TestContext context) throws Exception {
        var world = context.getWorld(); var split = origin(context); var left = split.north(); var right = split.south();
        var entrance = split.south(5); var exit = entrance.east(4);
        try {
            belt(world, split, "splitter", Direction.EAST); belt(world, left, "transport_belt", Direction.NORTH); belt(world, right, "transport_belt", Direction.SOUTH);
            edit(world, split, state -> { state.items.set(0, new ItemStack(Items.COPPER_INGOT, 2)); state.items.set(1, new ItemStack(Items.IRON_INGOT, 2)); });
            edit(world, left, state -> state.items.set(6, new ItemStack(Items.STONE, 8)));
            edit(world, right, state -> state.items.set(7, new ItemStack(Items.STONE, 8)));
            try (var session = FactorySession.open(world, path(context, "split-lanes"))) {
                session.track(split); cycle(session);
                context.assertTrue(state(world, left).items.get(7).isOf(Items.IRON_INGOT) && state(world, right).items.get(6).isOf(Items.COPPER_INGOT)
                        && state(world, split).turn == 3, "Splitter fallback mixed lanes or failed to persist independent turn bits");
                cycle(session);
                context.assertTrue(state(world, left).items.get(7).getCount() == 2 && state(world, right).items.get(6).getCount() == 2
                        && total(state(world, split)) == 0 && state(world, split).turn == 0,
                        "Splitter did not alternate each successfully delivered lane independently");
            }
            belt(world, entrance, "underground_belt", Direction.EAST); belt(world, exit, "underground_belt", Direction.EAST);
            edit(world, entrance, state -> { state.items.set(0, new ItemStack(Items.COPPER_INGOT, 2)); state.items.set(1, new ItemStack(Items.IRON_INGOT, 2)); });
            edit(world, exit, state -> state.items.set(6, new ItemStack(Items.STONE, 8)));
            try (var session = FactorySession.open(world, path(context, "underground-lanes"))) {
                session.track(entrance); cycle(session);
                context.assertTrue(state(world, entrance).items.get(0).getCount() == 2 && state(world, entrance).items.get(1).getCount() == 1
                        && state(world, exit).items.get(7).isOf(Items.IRON_INGOT), "One underground lane's jam blocked or rerouted its other lane");
                edit(world, exit, state -> state.items.set(6, ItemStack.EMPTY)); cycle(session);
                context.assertTrue(state(world, exit).items.get(6).isOf(Items.COPPER_INGOT) && state(world, exit).items.get(7).getCount() == 2
                        && count(world, Items.COPPER_INGOT, entrance, exit) == 2 && count(world, Items.IRON_INGOT, entrance, exit) == 2,
                        "Underground endpoints lost lane identity or exact resource conservation");
            }
            context.complete();
        } finally { clear(world, split, left, right, entrance, exit); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void legacyTwentySevenSlotInventoriesKeepLargeStacksAndDrainWithoutSchemaChanges(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); var sparse = pos.south(4);
        Path saved = path(context, "legacy-full");
        try {
            var entity = belt(world, pos, "express_belt", Direction.EAST);
            edit(world, pos, state -> { for (int slot = 0; slot < 27; slot++) state.items.set(slot, named(Items.COPPER_INGOT, 64, "legacy-" + slot)); });
            var original = state(world, pos);
            int comparator = world.getBlockState(pos).getComparatorOutput(world, pos);
            context.assertTrue(comparator >= 0 && comparator <= 15, "Saved overfull belt inventory produced out-of-range comparator power");
            var tag = entity.createNbtWithIdentifyingData(world.getRegistryManager());
            var restored = BlockEntity.createFromNbt(pos, world.getBlockState(pos), tag, world.getRegistryManager());
            context.assertTrue(restored instanceof FactoryNodeEntity && ((FactoryNodeEntity) restored).snapshot().sameAs(original),
                    "Lane migration changed old slot order, components or 64-item native stacks");
            for (int reopen = 0; reopen < 2; reopen++) try (var session = FactorySession.open(world, saved)) {
                session.track(pos); cycle(session);
                context.assertTrue(state(world, pos).sameAs(original), "A blocked legacy inventory was normalized or truncated on reload");
            }
            belt(world, sparse, "express_belt", Direction.EAST);
            edit(world, sparse, state -> { state.items.set(8, named(Items.IRON_INGOT, 64, "legacy-eight"));
                state.items.set(9, named(Items.GOLD_INGOT, 64, "legacy-nine")); state.items.set(26, named(Items.COPPER_INGOT, 64, "legacy-twenty-six")); });
            Path sparsePath = path(context, "legacy-drain");
            try (var session = FactorySession.open(world, sparsePath)) {
                session.track(sparse); cycle(session);
                var state = state(world, sparse);
                context.assertTrue(state.items.get(6).getCount() == 4 && state.items.get(7).getCount() == 4
                        && state.items.get(8).getCount() == 56 && total(state) == 192,
                        "Legacy overflow did not drain at the per-lane rate or destroyed overfull stacks");
            }
            var beforeReopen = state(world, sparse);
            try (var session = FactorySession.open(world, sparsePath)) {
                session.recover();
                context.assertTrue(state(world, sparse).sameAs(beforeReopen), "Reload replayed legacy migration a second time");
                session.track(sparse); cycle(session);
                context.assertTrue(total(state(world, sparse)) == 192 && state(world, sparse).items.get(4).getCount() == 4
                        && state(world, sparse).items.get(5).getCount() == 4, "Resumed legacy cargo skipped a cell or changed resource balance");
            }
            context.complete();
        } finally { clear(world, pos, sparse); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void nativeHoppersAndMenusCannotRefillLegacyOverflowAndInsertersTakeOnlyHeads(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); var target = pos.east();
        String owner = "belt-native-port-" + UUID.randomUUID();
        try {
            var entity = belt(world, pos, "transport_belt", Direction.EAST); var output = barrel(world, target);
            var sample = named(Items.IRON_INGOT, 64, "native automation"); sample.set(DataComponentTypes.MAX_STACK_SIZE, 99);
            ItemStack remainder = HopperBlockEntity.transfer(null, entity, sample.copy(), Direction.UP);
            context.assertTrue(remainder.getCount() == 48 && state(world, pos).items.get(6).getCount() == 8
                    && state(world, pos).items.get(7).getCount() == 8 && total(state(world, pos)) == 16,
                    "Native hopper bypassed tail-only input or the eight-item cell cap");
            var retry = sample.copyWithCount(1);
            context.assertTrue(HopperBlockEntity.transfer(null, entity, retry, Direction.UP).getCount() == 1
                    && total(state(world, pos)) == 16, "Native hopper merge overfilled an existing eight-item cell");
            output.setStack(0, entity.removeStack(6, 1));
            LiveInventoryProtection.bind(world, target, false); LiveInventoryProtection.setFrozen(world, target, true);
            context.assertTrue(HopperBlockEntity.transfer(output, entity, output.getStack(0).copy(), null).getCount() == 1
                    && total(state(world, pos)) == 15, "Neutral native insertion bypassed source inventory protection");
            LiveInventoryProtection.unbind(world, target);
            WorldMutationProtection.bind(world, pos, owner);
            context.assertTrue(HopperBlockEntity.transfer(null, entity, output.getStack(0).copy(), null).getCount() == 1
                    && total(state(world, pos)) == 15, "Neutral native insertion bypassed pending block protection");
            WorldMutationProtection.release(world, owner);
            context.assertTrue(HopperBlockEntity.transfer(output, entity, output.removeStack(0, 1), null).isEmpty()
                    && state(world, pos).items.get(6).getCount() == 8 && total(state(world, pos)) == 16,
                    "Neutral native insertion did not resume its exact partial cell merge");
            context.assertTrue(!entity.canInsert(8, sample, Direction.UP) && !entity.canInsert(26, sample, Direction.UP)
                    && entity.canExtract(8, sample, Direction.DOWN) && entity.canExtract(26, sample, Direction.DOWN),
                    "Legacy slots cannot be recovered or still accept new native cargo");
            var player = context.createMockPlayer(GameMode.SURVIVAL);
            var menu = entity.createMenu(1, player.getInventory(), player);
            for (int slot = 0; slot < 27; slot++) context.assertTrue(menu.getSlot(slot).canInsert(sample) == (slot < 8 && entity.getStack(slot).getCount() < 8),
                    "Player menu insertion rule is wrong for belt slot " + slot);
            context.assertTrue(menu.getSlot(6).getMaxItemCount(sample) == 8, "Player menu exceeds the belt cell capacity");
            try (var session = FactorySession.open(world, path(context, "heads-only"))) {
                var batch = session.new Batch(null);
                context.assertTrue(batch.previewMove(pos, target, 4, "") == 0 && batch.move(pos, target, 4, "") == 0,
                        "Inserter transfer bypassed the physical cells by taking tail cargo");
                batch.commit();
                edit(world, pos, state -> state.items.set(0, new ItemStack(Items.COPPER_INGOT, 2)));
                batch = session.new Batch(null);
                context.assertTrue(batch.previewMove(pos, target, 4, "") == 2 && batch.move(pos, target, 4, "") == 2,
                        "Head-only preflight disagreed with the paid actual transfer");
                batch.commit();
                context.assertTrue(output.getStack(0).isOf(Items.COPPER_INGOT) && output.getStack(0).getCount() == 2
                        && total(state(world, pos)) == 16, "Head transfer stole waiting tail cargo");
            }
            context.complete();
        } finally {
            LiveInventoryProtection.unbind(world, target); WorldMutationProtection.release(world, owner);
            clear(world, pos, target);
        }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void legacyGuiExtractionAndBlockedHopperRollbackNeverClampSavedStacks(TestContext context) {
        var world = context.getWorld(); var pos = origin(context); var hopperPos = pos.down();
        String owner = "belt-menu-test-" + java.util.UUID.randomUUID();
        try {
            var entity = belt(world, pos, "transport_belt", Direction.EAST);
            edit(world, pos, state -> {
                for (int cell = 0; cell < 8; cell++) state.items.set(cell, new ItemStack(Items.STONE, 8));
                state.items.set(8, named(Items.IRON_INGOT, 64, "saved iron"));
                state.items.set(25, named(Items.GOLD_INGOT, 64, "saved gold"));
                state.items.set(26, named(Items.COPPER_INGOT, 64, "saved copper"));
            });
            var player = context.createMockPlayer(GameMode.SURVIVAL);
            var menu = entity.createMenu(2, player.getInventory(), player);
            // Use native right-click extraction and a native click into an empty player hotbar slot.
            for (int index = 0; index < 2; index++) {
                int savedSlot = index == 0 ? 8 : 26;
                var original = entity.getStack(savedSlot).copy();
                menu.onSlotClick(savedSlot, 1, SlotActionType.PICKUP, player);
                context.assertTrue(entity.getStack(savedSlot).getCount() == 32 && menu.getCursorStack().getCount() == 32
                        && ItemStack.areItemsAndComponentsEqual(original, menu.getCursorStack()),
                        "Partial GUI extraction clamped a saved 64-item stack at slot " + savedSlot);
                menu.onSlotClick(54 + index, 0, SlotActionType.PICKUP, player);
                context.assertTrue(menu.getCursorStack().isEmpty() && player.getInventory().getStack(index).getCount() == 32,
                        "Native GUI transfer lost extracted legacy cargo");
            }
            var offered = named(Items.COPPER_INGOT, 16, "saved copper"); player.getInventory().setStack(2, offered.copy());
            menu.quickMove(player, 56);
            context.assertTrue(player.getInventory().getStack(2).getCount() == 16 && entity.getStack(26).getCount() == 32
                    && entity.getStack(9).isEmpty(), "Shift-click merged new cargo into read-only legacy overflow");
            menu.quickMove(player, 25);
            int recoveredGold = 0;
            for (int slot = 0; slot < player.getInventory().size(); slot++)
                if (player.getInventory().getStack(slot).isOf(Items.GOLD_INGOT)) recoveredGold += player.getInventory().getStack(slot).getCount();
            context.assertTrue(entity.getStack(25).isEmpty() && recoveredGold == 64, "Shift extraction truncated a complete saved stack");

            ItemStack[] published = {ItemStack.EMPTY};
            menu.updateSyncHandler(new ScreenHandlerSyncHandler() {
                @Override public void updateState(ScreenHandler handler, DefaultedList<ItemStack> stacks, ItemStack cursor, int[] properties) { published[0] = stacks.get(8).copy(); }
                @Override public void updateSlot(ScreenHandler handler, int slot, ItemStack stack) { if (slot == 8) published[0] = stack.copy(); }
                @Override public void updateCursorStack(ScreenHandler handler, ItemStack stack) { }
                @Override public void updateProperty(ScreenHandler handler, int property, int value) { }
            });
            LiveInventoryProtection.bind(world, pos, false); LiveInventoryProtection.setFrozen(world, pos, true);
            WorldMutationProtection.bind(world, pos, owner);
            var frozen = state(world, pos);
            menu.onSlotClick(8, 1, SlotActionType.PICKUP, player); menu.quickMove(player, 26); menu.quickMove(player, 56);
            context.assertTrue(state(world, pos).sameAs(frozen) && menu.getCursorStack().isEmpty()
                    && !menu.getSlot(0).canInsert(new ItemStack(Items.STONE)) && !menu.getSlot(8).canTakeItems(player),
                    "An already open native menu changed frozen cargo");
            var tentative = frozen.copy(); tentative.items.set(8, named(Items.IRON_INGOT, 7, "saved iron")); entity.restore(tentative);
            menu.sendContentUpdates(); menu.syncState();
            context.assertTrue(ItemStack.areEqual(published[0], frozen.items.get(8))
                    && ItemStack.areEqual(menu.getStacks().get(8), frozen.items.get(8)), "Belt full/delta sync exposed a tentative saved overflow stack");
            context.assertTrue(entity.createMenu(21, player.getInventory(), player) == null, "A protected belt opened a new inventory menu");
            LiveInventoryProtection.unbind(world, pos);
            menu.onSlotClick(8, 1, SlotActionType.PICKUP, player); menu.quickMove(player, 8); menu.sendContentUpdates();
            context.assertTrue(state(world, pos).sameAs(tentative) && menu.getCursorStack().isEmpty()
                    && ItemStack.areEqual(published[0], frozen.items.get(8)), "Block-only WAL protection allowed tentative belt display or extraction");
            WorldMutationProtection.release(world, owner); menu.sendContentUpdates();
            context.assertTrue(ItemStack.areEqual(published[0], tentative.items.get(8)), "Recovered belt never published its confirmed stack");

            var legacyActive = named(Items.DIAMOND, 64, "legacy active cell"); entity.setStack(0, legacyActive.copy());
            var directOffer = legacyActive.copy();
            context.assertTrue(menu.getSlot(0).insertStack(directOffer).getCount() == 64 && entity.getStack(0).getCount() == 64,
                    "Direct native slot insertion computed negative room for an overfull saved cell");
            menu.setCursorStack(legacyActive.copy()); menu.onSlotClick(0, 0, SlotActionType.PICKUP, player);
            context.assertTrue(menu.getCursorStack().getCount() == 64 && entity.getStack(0).getCount() == 64,
                    "Normal pickup overfilled the cursor while inserting into a saved 64-item active cell");
            menu.setCursorStack(ItemStack.EMPTY);
            player.getInventory().setStack(4, new ItemStack(Items.EMERALD, 64));
            menu.onSlotClick(0, 4, SlotActionType.SWAP, player);
            context.assertTrue(entity.getStack(0).getCount() == 64 && entity.getStack(0).isOf(Items.DIAMOND)
                    && player.getInventory().getStack(4).getCount() == 64 && player.getInventory().getStack(4).isOf(Items.EMERALD),
                    "Hotbar swap changed an overfull cell despite its insertion guard");
            menu.onSlotClick(0, 5, SlotActionType.SWAP, player);
            context.assertTrue(entity.getStack(0).isEmpty() && player.getInventory().getStack(5).getCount() == 64,
                    "Extraction into an empty hotbar slot truncated a legacy stack");
            menu.onSlotClick(0, 5, SlotActionType.SWAP, player);
            context.assertTrue(entity.getStack(0).getCount() == 8 && player.getInventory().getStack(5).getCount() == 56,
                    "Hotbar insertion failed to leave the exact remainder outside an eight-item cell");
            menu.onSlotClick(59, 1, SlotActionType.PICKUP, player);
            menu.onSlotClick(9, 0, SlotActionType.PICKUP_ALL, player);
            context.assertTrue(menu.getCursorStack().getCount() == 64 && ItemStack.areItemsAndComponentsEqual(menu.getCursorStack(), legacyActive)
                    && entity.getStack(0).isEmpty() && player.getInventory().getStack(5).isEmpty(),
                    "Pickup-all overflowed, lost or changed components of the split legacy stack");
            menu.setCursorStack(ItemStack.EMPTY);

            empty(world, pos); entity.setStack(0, named(Items.COPPER_INGOT, 9, "rollback head"));
            world.setBlockState(hopperPos, Blocks.HOPPER.getDefaultState());
            var hopper = (HopperBlockEntity) world.getBlockEntity(hopperPos);
            for (int slot = 0; slot < hopper.size(); slot++) hopper.setStack(slot, new ItemStack(Items.DIRT, 64));
            var beforeRollback = state(world, pos);
            context.assertTrue(!HopperBlockEntity.extract(world, hopper) && state(world, pos).sameAs(beforeRollback),
                    "Native blocked-hopper extraction lost a saved overfull head stack");
            var rollbackCopy = entity.getStack(0).copy();
            context.assertTrue(entity.removeStack(0, 1).getCount() == 1 && entity.getStack(0).getCount() == 8,
                    "Rollback fixture did not cross the new eight-item cap");
            entity.setStack(0, rollbackCopy);
            context.assertTrue(entity.getStack(0).getCount() == 9 && rollbackCopy.getCount() == 9
                    && entity.getMaxCountPerStack() == 8 && state(world, pos).sameAs(beforeRollback),
                    "Restoring a rejected native transfer clamped its stack or leaked the temporary legacy limit");
            context.complete();
        } finally { LiveInventoryProtection.unbind(world, pos); WorldMutationProtection.release(world, owner); clear(world, pos, hopperPos); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void interruptedTwoLaneSplitRecoversTurnAndBothOutputsExactlyOnce(TestContext context) throws Exception {
        var world = context.getWorld(); var source = origin(context); var left = source.north(); var right = source.south();
        var positions = List.of(source, left, right); Path path = path(context, "split-recovery"); FactorySession session = null;
        try {
            belt(world, source, "splitter", Direction.EAST); belt(world, left, "transport_belt", Direction.NORTH); belt(world, right, "transport_belt", Direction.SOUTH);
            edit(world, source, state -> { state.items.set(0, named(Items.COPPER_INGOT, 3, "left copper")); state.items.set(1, named(Items.IRON_INGOT, 3, "right iron")); state.turn = 2; });
            List<FactoryNodeState> before = positions.stream().map(pos -> state(world, pos)).toList();
            session = FactorySession.open(world, path); session.track(source); cycle(session); session.close();
            List<FactoryNodeState> after = positions.stream().map(pos -> state(world, pos)).toList();
            context.assertTrue(total(after.get(1)) == 1 && total(after.get(2)) == 1 && after.get(0).turn == 1,
                    "Recovery fixture did not produce two independent lane outputs");
            // Replay the actual planner's changes with an interruption after one destination write.
            for (int i = 0; i < positions.size(); i++) ((FactoryNodeEntity) world.getBlockEntity(positions.get(i))).restore(before.get(i));
            var changes = new ArrayList<WorldTransactionStore.Change>();
            for (int i = 0; i < positions.size(); i++) changes.add(new WorldTransactionStore.Change(FactorySession.key("node", positions.get(i)),
                    before.get(i).encode(world.getRegistryManager()), after.get(i).encode(world.getRegistryManager())));
            var journal = WorldTransactionStore.open(path);
            try {
                journal.transact(journal.state(), changes, new WorldTransactionStore.WorldAccess() {
                    private int index(String key) { for (int i = 0; i < positions.size(); i++) if (FactorySession.key("node", positions.get(i)).equals(key)) return i; throw new IllegalArgumentException(key); }
                    public String read(String key) { return state(world, positions.get(index(key))).encode(world.getRegistryManager()); }
                    public void write(String key, String value) throws IOException {
                        int i = index(key); if (i == 2) throw new IOException("Injected second lane output failure");
                        ((FactoryNodeEntity) world.getBlockEntity(positions.get(i))).restore(FactoryNodeState.decode(value, world.getRegistryManager()));
                    }
                    public void flush() { }
                });
                throw new AssertionError("Split failure injection not reached");
            } catch (IOException expected) { context.assertTrue(expected.getMessage().contains("Injected"), "Unexpected split fixture failure"); }
            session = FactorySession.open(world, path);
            context.assertTrue(session.pending() && positions.stream().allMatch(pos -> WorldMutationProtection.isProtected(world, pos)),
                    "Interrupted split did not protect every lane endpoint");
            session.recover(); session.close();
            for (int reopen = 0; reopen < 2; reopen++) {
                session = FactorySession.open(world, path); session.recover();
                for (int i = 0; i < positions.size(); i++) context.assertTrue(state(world, positions.get(i)).sameAs(after.get(i)),
                        "Lane WAL replay changed cargo, components or splitter turn at endpoint " + i);
                context.assertTrue(count(world, Items.COPPER_INGOT, source, left, right) == 3
                        && count(world, Items.IRON_INGOT, source, left, right) == 3 && !session.pending(), "Lane recovery duplicated a split output");
                session.close();
            }
            context.complete();
        } finally {
            if (session != null) session.close();
            WorldMutationProtection.release(world, path.toAbsolutePath().normalize().toString());
            for (var pos : positions) LiveInventoryProtection.unbind(world, pos);
            clear(world, source, left, right);
        }
    }

    private static BlockPos origin(TestContext context) { return context.getAbsolutePos(new BlockPos(24, 2, 24)); }
    private static FactoryNodeEntity belt(ServerWorld world, BlockPos pos, String kind, Direction facing) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, facing));
        return (FactoryNodeEntity) world.getBlockEntity(pos);
    }
    private static BarrelBlockEntity barrel(ServerWorld world, BlockPos pos) {
        world.setBlockState(pos, Blocks.BARREL.getDefaultState()); return (BarrelBlockEntity) world.getBlockEntity(pos);
    }
    private static FactoryNodeState state(ServerWorld world, BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
    private static void edit(ServerWorld world, BlockPos pos, Consumer<FactoryNodeState> change) {
        var state = state(world, pos); change.accept(state); ((FactoryNodeEntity) world.getBlockEntity(pos)).restore(state);
    }
    private static void empty(ServerWorld world, BlockPos pos) { edit(world, pos, state -> { for (int i = 0; i < 27; i++) state.items.set(i, ItemStack.EMPTY); }); }
    private static ItemStack named(Item item, int amount, String name) { var result = new ItemStack(item, amount); result.set(DataComponentTypes.CUSTOM_NAME, Text.literal(name)); return result; }
    private static int total(FactoryNodeState state) { return state.items.stream().mapToInt(ItemStack::getCount).sum(); }
    private static int count(ServerWorld world, Item item, BlockPos... positions) {
        int count = 0;
        for (var pos : positions) if (world.getBlockEntity(pos) instanceof Inventory inventory)
            for (int slot = 0; slot < inventory.size(); slot++) if (inventory.getStack(slot).isOf(item)) count += inventory.getStack(slot).getCount();
        return count;
    }
    private static void cycle(FactorySession session) throws IOException { var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1); session.cycle(runtime); }
    private static Path path(TestContext context, String name) { return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-tests/belt-" + name + "-" + UUID.randomUUID() + ".json"); }
    private static void clear(ServerWorld world, BlockPos... positions) {
        for (var pos : positions) { if (world.getBlockEntity(pos) instanceof Inventory inventory) inventory.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }
}
