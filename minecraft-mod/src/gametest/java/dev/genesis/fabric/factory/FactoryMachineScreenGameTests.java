package dev.genesis.fabric.factory;

import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerSyncHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.nio.file.Path;
import java.util.UUID;

public final class FactoryMachineScreenGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void recipeButtonsValidateMachineTechnologyAndNeverCreateOrConsumeResources(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); var player = player(context, pos);
        try {
            var entity = machine(world, pos, "assembler"); var state = entity.snapshot(); state.energy = 12345;
            state.items.set(0, named(64)); state.items.set(9, new ItemStack(Items.DIAMOND, 7)); entity.restore(state);
            try (var session = FactorySession.open(world, path(world))) {
                var menu = new FactoryMachineScreenHandler(1, player.getInventory(), entity, session);
                context.assertTrue(!menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:iron_smelting"))
                        && !menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:advanced_circuit"))
                        && !menu.onButtonClick(player, Integer.MAX_VALUE), "Machine UI accepted wrong-machine, locked or unknown recipe");
                context.assertTrue(entity.snapshot().sameAs(state), "Rejected button changed resources or configuration");
                context.assertTrue(menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:iron_plate")), "Survival player could not select an available assembler recipe");
                var after = entity.snapshot(); context.assertTrue(after.recipe.equals("genesis:iron_plate") && after.energy == state.energy
                        && FactoryNodeState.sameItems(after.items, state.items) && session.researchView().unlocked().isEmpty(), "Recipe selection performed production or granted science");
                context.assertTrue(!menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:gear")), "Button flood bypassed configuration cooldown");
            }
            context.complete();
        } finally { player.discard(); clear(world, pos); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void frozenFarAndReplacedMachinesRejectButtonsAndNativeSlotClicks(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); var player = player(context, pos); String owner = "machine-menu-test-" + UUID.randomUUID();
        try {
            var entity = machine(world, pos, "assembler"); var before = entity.snapshot(); before.items.set(0, named(64)); entity.restore(before);
            try (var session = FactorySession.open(world, path(world))) {
                var menu = new FactoryMachineScreenHandler(2, player.getInventory(), entity, session);
                ItemStack[] published = {ItemStack.EMPTY};
                menu.updateSyncHandler(new ScreenHandlerSyncHandler() {
                    @Override public void updateState(ScreenHandler handler, DefaultedList<ItemStack> stacks, ItemStack cursor, int[] properties) { published[0] = stacks.get(0).copy(); }
                    @Override public void updateSlot(ScreenHandler handler, int slot, ItemStack stack) { if (slot == 0) published[0] = stack.copy(); }
                    @Override public void updateCursorStack(ScreenHandler handler, ItemStack stack) { }
                    @Override public void updateProperty(ScreenHandler handler, int property, int value) { }
                });
                context.assertTrue(ItemStack.areEqual(published[0], before.items.get(0)), "Initial full sync lost the confirmed stack");
                LiveInventoryProtection.bind(world, pos, false); LiveInventoryProtection.setFrozen(world, pos, true); WorldMutationProtection.bind(world, pos, owner);
                context.assertTrue(!menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:iron_plate"))
                        && menu.quickMove(player, 0).isEmpty(), "Frozen menu changed configuration or transferred cargo");
                menu.onSlotClick(0, 1, SlotActionType.PICKUP, player);
                context.assertTrue(menu.getCursorStack().isEmpty() && entity.snapshot().sameAs(before), "Frozen native click extracted half a protected stack");
                var tentative = before.copy(); tentative.items.set(0, named(7)); tentative.energy = 400; entity.restore(tentative);
                menu.sendContentUpdates(); menu.syncState();
                context.assertTrue(ItemStack.areEqual(published[0], before.items.get(0))
                        && ItemStack.areEqual(menu.getStacks().get(0), before.items.get(0))
                        && menu.energy() == before.energy && menu.reason().equals("checkpoint_pending") && !menu.editable(),
                        "Frozen delta/full sync published tentative inventory or machine telemetry");
                context.assertTrue(entity.createMenu(20, player.getInventory(), player) == null, "Protected machine opened a new menu over a tentative inventory");
                LiveInventoryProtection.unbind(world, pos); WorldMutationProtection.release(world, owner);
                menu.sendContentUpdates();
                context.assertTrue(ItemStack.areEqual(published[0], tentative.items.get(0)), "Confirmed inventory did not resume publication after recovery");
                player.setPosition(Vec3d.ofCenter(pos.east(9)));
                context.assertTrue(!menu.canUse(player) && !menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:gear")), "Distant menu controlled machine");
                player.setPosition(Vec3d.ofCenter(pos.up())); clear(world, pos); var replacement = machine(world, pos, "assembler");
                var replacementBefore = replacement.snapshot();
                context.assertTrue(!menu.canUse(player) && !menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:gear"))
                        && menu.quickMove(player, 0).isEmpty() && replacement.snapshot().sameAs(replacementBefore), "Old menu hijacked replacement UUID");
            }
            context.complete();
        } finally { LiveInventoryProtection.unbind(world, pos); WorldMutationProtection.release(world, owner); player.discard(); clear(world, pos); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void fullVariantMergesAndPartialManualOutputExtractionKeepEveryComponent(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); var player = player(context, pos);
        try {
            var entity = machine(world, pos, "assembler"); var before = entity.snapshot(); before.items.set(0, named(60)); before.items.set(9, named(64));
            for (int i = 1; i < 9; i++) before.items.set(i, new ItemStack(Items.DIRT, 64)); entity.restore(before);
            player.getInventory().setStack(9, named(64));
            try (var session = FactorySession.open(world, path(world))) {
                var menu = new FactoryMachineScreenHandler(3, player.getInventory(), entity, session);
                menu.quickMove(player, 27);
                context.assertTrue(entity.getStack(0).getCount() == 64 && player.getInventory().getStack(9).getCount() == 60
                        && ItemStack.areItemsAndComponentsEqual(entity.getStack(0), player.getInventory().getStack(9)), "Partial shift merge truncated full named cargo");
                context.assertTrue(menu.quickMove(player, 27).isEmpty() && player.getInventory().getStack(9).getCount() == 60, "Full input row redirected ingredients into product slots");
                menu.onSlotClick(9, 1, SlotActionType.PICKUP, player); menu.onSlotClick(54, 0, SlotActionType.PICKUP, player);
                context.assertTrue(entity.getStack(9).getCount() == 32 && player.getInventory().getStack(0).getCount() == 32
                        && ItemStack.areItemsAndComponentsEqual(entity.getStack(9), before.items.get(9))
                        && ItemStack.areItemsAndComponentsEqual(player.getInventory().getStack(0), before.items.get(9)), "Native output click lost saved components");
                menu.quickMove(player, 9);
                context.assertTrue(entity.getStack(9).isEmpty() && player.getInventory().getStack(0).getCount() == 64, "Shift extraction failed to merge exact remaining products");
            }
            context.complete();
        } finally { player.discard(); clear(world, pos); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void laboratorySelectionStillNeedsPaidPacksAndEnergyAndSurvivesReload(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); var generator = pos.north(); var player = player(context, pos); Path path = path(world);
        try {
            var entity = machine(world, pos, "lab"); var power = machine(world, generator, "factory_generator");
            var state = entity.snapshot(); state.items.set(0, new ItemStack(FactoryContent.ITEMS.get("science_red"), 10)); entity.restore(state);
            var charged = power.snapshot(); charged.energy = 1000; power.restore(charged);
            try (var session = FactorySession.open(world, path)) {
                var menu = new FactoryMachineScreenHandler(4, player.getInventory(), entity, session);
                context.assertTrue(!menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor(ResearchCatalog.NUCLEAR_PROCESSING))
                        && menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor(ResearchCatalog.AUTOMATION)), "Research prerequisites or survival selection failed");
                context.assertTrue(session.researchView().unlocked().isEmpty() && entity.getStack(0).getCount() == 10 && power.snapshot().energy == 1000, "Lab selection spent packs or granted technology");
                for (int i = 0; i < 10; i++) {
                    var batch = session.new Batch(null); FactoryUtilities.process(batch, pos); batch.commit();
                    session.configure(pos, node -> node.readyAt = 0);
                    batch = session.new Batch(null); FactoryUtilities.process(batch, pos); batch.commit();
                }
                context.assertTrue(session.researchView().unlocked().contains(ResearchCatalog.AUTOMATION)
                        && entity.getStack(0).isEmpty() && power.snapshot().energy == 0, "UI-selected science did not pay ten packs and 1000 energy");
            }
            try (var reopened = FactorySession.open(world, path)) {
                var menu = new FactoryMachineScreenHandler(5, player.getInventory(), entity, reopened);
                context.assertTrue(menu.unlocked(ResearchCatalog.AUTOMATION) && !menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor(ResearchCatalog.AUTOMATION))
                        && entity.getStack(0).isEmpty() && power.snapshot().energy == 0, "Reload lost paid technology or granted a repeat payment");
            }
            context.complete();
        } finally { player.discard(); clear(world, pos); clear(world, generator); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void boundedPropertiesReassembleLargeEnergyAndOnlyUpdateAnOpenMenu(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); var player = player(context, pos);
        try {
            var entity = machine(world, pos, "factory_generator"); var before = entity.snapshot(); before.energy = 128000;
            before.fluids.put("genesis:water", 15000); entity.restore(before);
            try (var session = FactorySession.open(world, path(world))) {
                var menu = new FactoryMachineScreenHandler(6, player.getInventory(), entity, session);
                context.assertTrue(menu.energy() == 128000 && menu.fluid(0) == 15000 && menu.totalFluid() == 15000, "Open-machine telemetry clipped a short or read the wrong fluid");
                menu.setProperty(4, (short) (128000 & 0xffff)); menu.setProperty(5, (short) (128000 >>> 16));
                context.assertTrue(menu.energy() == 128000 && entity.snapshot().sameAs(before), "Wire signed-short conversion corrupted energy or altered machine state");
                context.assertTrue(entity.createMenu(7, player.getInventory(), player) instanceof FactoryMachineScreenHandler, "Non-belt still opened a generic chest menu");
                var spectator = context.createMockPlayer(GameMode.SPECTATOR); spectator.setPosition(Vec3d.ofCenter(pos.up()));
                try {
                    var observation = new FactoryMachineScreenHandler(8, spectator.getInventory(), entity, session);
                    context.assertTrue(observation.energy() == 128000 && observation.kind().equals("factory_generator")
                            && !observation.editable() && !observation.getSlot(0).canInsert(named(1))
                            && !observation.getSlot(0).canTakeItems(spectator), "Spectator telemetry was hidden or allowed inventory edits");
                } finally { spectator.discard(); }
            }
            context.complete();
        } finally { player.discard(); clear(world, pos); }
    }
    private static BlockPos origin(TestContext context) { return context.getAbsolutePos(new BlockPos(5, 3, 5)); }
    private static PlayerEntity player(TestContext context, BlockPos pos) { var player = context.createMockPlayer(GameMode.SURVIVAL); player.setPosition(Vec3d.ofCenter(pos.up())); return player; }
    private static FactoryNodeEntity machine(ServerWorld world, BlockPos pos, String kind) { world.setBlockState(pos, FactoryContent.block(kind).getDefaultState()); return (FactoryNodeEntity) world.getBlockEntity(pos); }
    private static ItemStack named(int count) { var item = new ItemStack(Items.IRON_INGOT, count); item.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Machine UI exact cargo")); return item; }
    private static Path path(ServerWorld world) { return world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/ui-test-" + UUID.randomUUID() + ".json"); }
    private static void clear(ServerWorld world, BlockPos pos) { if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) { var state = node.snapshot(); state.items.clear(); node.restore(state); } world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
}
