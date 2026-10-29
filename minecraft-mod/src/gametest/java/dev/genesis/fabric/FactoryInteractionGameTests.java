package dev.genesis.fabric;

import dev.genesis.fabric.factory.*;
import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.util.Arrays;

public final class FactoryInteractionGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void survivalGesturesSelectRecipeFluidFilterBlueprintAndCircuitWithoutCommands(TestContext context) {
        var world = context.getWorld(); var pos = SettlementFixture.prepare(context);
        var player = context.createMockPlayer(GameMode.SURVIVAL); player.setSneaking(true);
        var hit = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);
        try {
            var assembler = place(context, pos, "assembler");
            player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            context.assertTrue(UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit) == ActionResult.SUCCESS
                    && FactoryRuntime.choices("assembler").contains(assembler.snapshot().recipe), "Survival gesture did not select an actual assembler recipe");
            String identity = assembler.identity();
            var wrench = new ItemStack(IndustryContent.WRENCH); player.setStackInHand(Hand.MAIN_HAND, wrench);
            context.assertTrue(IndustryContent.WRENCH.useOnBlock(new ItemUsageContext(world, player, Hand.MAIN_HAND, wrench, hit)) == ActionResult.CONSUME
                    && assembler.identity().equals(identity) && world.getBlockState(pos).get(FactoryNodeBlock.FACING) == Direction.EAST
                    && wrench.getDamage() == 1, "Wrench did not rotate the same factory machine with exact durability");
            var pipe = place(context, pos, "pipe"); player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit);
            context.assertTrue(pipe.snapshot().filter.equals("genesis:water"), "Survival gesture could not select a typed fluid filter");
            var builder = place(context, pos, "blueprint_builder"); player.setStackInHand(Hand.MAIN_HAND, new ItemStack(Items.STONE));
            UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit);
            context.assertTrue(builder.snapshot().recipe.equals("minecraft:stone"), "Builder required an operator command to select its material");
            var controller = place(context, pos, "circuit_controller"); player.setStackInHand(Hand.MAIN_HAND, new ItemStack(Items.IRON_INGOT, 23));
            UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit);
            context.assertTrue(controller.snapshot().conditionItem.equals("minecraft:iron_ingot") && controller.snapshot().conditionBelow == 23
                    && player.getStackInHand(Hand.MAIN_HAND).getCount() == 23, "Circuit gesture changed held items or set the wrong threshold");
            WorldMutationProtection.bind(world, pos, "factory-interaction-test");
            var before = controller.snapshot(); player.setStackInHand(Hand.MAIN_HAND, new ItemStack(Items.COAL));
            context.assertTrue(UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit) == ActionResult.FAIL
                    && controller.snapshot().sameAs(before), "Pending factory machine could be reconfigured by a player");
            context.complete();
        } finally { WorldMutationProtection.release(world, "factory-interaction-test"); clear(context, pos); }
    }
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void offhandSamplesConfigureBlockFiltersWithoutConsumingOrBreakingSneakPlacement(TestContext context) {
        var world = context.getWorld(); var pos = SettlementFixture.prepare(context);
        var player = context.createMockPlayer(GameMode.SURVIVAL); player.setSneaking(true);
        var hit = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);
        try {
            var requester = place(context, pos, "requester_chest");
            player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            for (var item : new net.minecraft.item.Item[]{Items.STONE, Items.OAK_LOG}) {
                player.setStackInHand(Hand.OFF_HAND, new ItemStack(item, 23));
                context.assertTrue(UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit) == ActionResult.SUCCESS
                        && requester.snapshot().filter.equals(net.minecraft.registry.Registries.ITEM.getId(item).toString())
                        && player.getOffHandStack().getCount() == 23 && player.getMainHandStack().isEmpty(),
                        "Empty-main-hand gesture failed to select a block item without consuming it");
                var before = requester.snapshot();
                context.assertTrue(UseBlockCallback.EVENT.invoker().interact(player, world, Hand.OFF_HAND, hit) == ActionResult.PASS
                        && requester.snapshot().sameAs(before) && player.getOffHandStack().getCount() == 23,
                        "Off-hand callback applied the sample gesture twice");
            }
            var controller = place(context, pos, "circuit_controller");
            player.setStackInHand(Hand.OFF_HAND, new ItemStack(Items.STONE, 37));
            UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit);
            context.assertTrue(controller.snapshot().conditionItem.equals("minecraft:stone")
                    && controller.snapshot().conditionBelow == 37 && player.getOffHandStack().getCount() == 37,
                    "Off-hand block sample could not set a circuit threshold in survival");
            var builder = place(context, pos, "blueprint_builder");
            player.setStackInHand(Hand.OFF_HAND, new ItemStack(Items.OAK_LOG, 7));
            UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit);
            context.assertTrue(builder.snapshot().recipe.equals("minecraft:oak_log") && player.getOffHandStack().getCount() == 7,
                    "Builder did not accept the same off-hand material gesture");

            var assembler = place(context, pos, "assembler");
            player.setStackInHand(Hand.OFF_HAND, ItemStack.EMPTY);
            var stone = new ItemStack(Items.STONE, 3); player.setStackInHand(Hand.MAIN_HAND, stone);
            var before = assembler.snapshot();
            context.assertTrue(UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit) == ActionResult.PASS
                    && assembler.snapshot().sameAs(before), "Held block was intercepted instead of passing through to placement");
            var placed = Items.STONE.useOnBlock(new ItemUsageContext(world, player, Hand.MAIN_HAND, stone, hit));
            context.assertTrue(placed.isAccepted() && world.getBlockState(pos.up()).isOf(Blocks.STONE)
                    && stone.getCount() == 2 && assembler.snapshot().sameAs(before),
                    "Ordinary sneak-placement failed or reconfigured the supporting machine");
            player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            UseBlockCallback.EVENT.invoker().interact(player, world, Hand.MAIN_HAND, hit);
            context.assertTrue(FactoryRuntime.choices("assembler").contains(assembler.snapshot().recipe),
                    "Two empty hands no longer cycle the recipe");
            context.complete();
        } finally { clear(context, pos); world.setBlockState(pos.up(), Blocks.AIR.getDefaultState()); }
    }
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void nativeAutomationUsesSeparateRowsAndThinBeltsHaveMatchingCollision(TestContext context) {
        var pos = SettlementFixture.prepare(context);
        try {
            var machine = place(context, pos, "assembler");
            context.assertTrue(Arrays.equals(machine.getAvailableSlots(Direction.NORTH), FactorySession.range(9,18))
                    && Arrays.equals(machine.getAvailableSlots(Direction.DOWN), FactorySession.range(9,18))
                    && Arrays.equals(machine.getAvailableSlots(Direction.SOUTH), FactorySession.range(0,9))
                    && Arrays.equals(machine.getAvailableSlots(Direction.UP), FactorySession.range(18,27)), "Automation mixed input, product and auxiliary rows");
            place(context, pos, "transport_belt");
            var shape = context.getWorld().getBlockState(pos).getOutlineShape(context.getWorld(), pos);
            context.assertTrue(Math.abs(shape.getMax(Direction.Axis.Y) - 0.25) < 0.0001, "Belt geometry still uses a full block collision");
            context.complete();
        } finally { clear(context, pos); }
    }
    private static FactoryNodeEntity place(TestContext context, BlockPos pos, String name) {
        clear(context, pos); context.getWorld().setBlockState(pos, FactoryContent.block(name).getDefaultState());
        return (FactoryNodeEntity) context.getWorld().getBlockEntity(pos);
    }
    private static void clear(TestContext context, BlockPos pos) {
        if (context.getWorld().getBlockEntity(pos) instanceof FactoryNodeEntity entity) entity.clear();
        context.getWorld().setBlockState(pos, Blocks.AIR.getDefaultState());
    }
}
