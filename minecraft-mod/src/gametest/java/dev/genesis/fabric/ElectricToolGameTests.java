package dev.genesis.fabric;

import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import dev.genesis.fabric.factory.FactorySession;
import dev.genesis.fabric.factory.equipment.ElectricToolData;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Actual vanilla breaking and real charger WAL; no simulated ore counter or manually issued loot. */
public final class ElectricToolGameTests implements FabricGameTest {
    private static final AtomicReference<UUID> DENIED_PLAYER = new AtomicReference<>();
    private static final AtomicInteger DENIAL_CALLS = new AtomicInteger();
    private static boolean denialRegistered;

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void nativeDiamondOreBreakSpendsLastChargeAndEmptyToolCannotBreakAgainAfterNbtReload(TestContext context) {
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context); var player = player(context, pos);
        try {
            ItemStack drill = tool("powered_drill", ElectricToolData.BLOCK_COST);
            drill.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Last paid block")); player.setStackInHand(Hand.MAIN_HAND, drill);
            world.setBlockState(pos, Blocks.DIAMOND_ORE.getDefaultState());
            context.assertTrue(drill.isSuitableFor(Blocks.DIAMOND_ORE.getDefaultState()), "Charged iron-tier drill rejected iron-tier ore");
            context.assertTrue(player.interactionManager.tryBreakBlock(pos) && world.getBlockState(pos).isAir(), "Native charged ore break failed");
            context.assertTrue(ElectricToolData.charge(drill) == 0 && countDrops(world, pos, Items.DIAMOND) == 1,
                    "Native ore break did not exchange exactly 100 energy for one vanilla diamond drop");
            ItemStack restored = ItemStack.fromNbt(world.getRegistryManager(), drill.encode(world.getRegistryManager())).orElseThrow();
            context.assertTrue(ItemStack.areEqual(restored, drill) && ElectricToolData.charge(restored) == 0,
                    "Item NBT restored spent energy or changed the named tool");
            player.setStackInHand(Hand.MAIN_HAND, restored); world.setBlockState(pos, Blocks.DIAMOND_ORE.getDefaultState());
            context.assertTrue(!restored.isSuitableFor(Blocks.DIAMOND_ORE.getDefaultState())
                            && restored.getMiningSpeedMultiplier(Blocks.DIAMOND_ORE.getDefaultState()) == 0
                            && !player.interactionManager.tryBreakBlock(pos) && world.getBlockState(pos).isOf(Blocks.DIAMOND_ORE)
                            && countDrops(world, pos, Items.DIAMOND) == 1,
                    "Empty reloaded drill broke ore, retained drop suitability or generated another drop");
            context.complete();
        } finally { player.discard(); clearDrops(world, pos); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void chainsawUsesNativeWoodLootAndTouchesOnlyTheSelectedBlock(TestContext context) {
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context); var player = player(context, pos);
        try {
            ItemStack saw = tool("powered_chainsaw", 200); player.setStackInHand(Hand.MAIN_HAND, saw);
            world.setBlockState(pos, Blocks.OAK_LOG.getDefaultState()); world.setBlockState(pos.up(), Blocks.OAK_LOG.getDefaultState());
            context.assertTrue(player.interactionManager.tryBreakBlock(pos) && ElectricToolData.charge(saw) == 100
                            && world.getBlockState(pos).isAir() && world.getBlockState(pos.up()).isOf(Blocks.OAK_LOG)
                            && countDrops(world, pos, Items.OAK_LOG) == 1,
                    "Chainsaw did not perform exactly one paid native wood break");
            world.setBlockState(pos, Blocks.IRON_ORE.getDefaultState());
            context.assertTrue(!saw.isSuitableFor(Blocks.IRON_ORE.getDefaultState()) && !player.interactionManager.tryBreakBlock(pos)
                            && ElectricToolData.charge(saw) == 100 && world.getBlockState(pos).isOf(Blocks.IRON_ORE),
                    "Axe-mode electric tool bypassed pickaxe requirements or billed refused work");
            context.complete();
        } finally { player.discard(); clearDrops(world, pos); world.setBlockState(pos, Blocks.AIR.getDefaultState()); world.setBlockState(pos.up(), Blocks.AIR.getDefaultState()); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void nativeFabricCancellationPreservesWorldToolChargeAndLoot(TestContext context) {
        if (!denialRegistered) {
            PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
                if (!player.getUuid().equals(DENIED_PLAYER.get())) return true;
                DENIAL_CALLS.incrementAndGet(); return false;
            });
            denialRegistered = true;
        }
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context); var player = player(context, pos);
        try {
            ItemStack drill = tool("powered_drill", 300); player.setStackInHand(Hand.MAIN_HAND, drill);
            world.setBlockState(pos, Blocks.STONE.getDefaultState()); DENIAL_CALLS.set(0); DENIED_PLAYER.set(player.getUuid());
            context.assertTrue(!player.interactionManager.tryBreakBlock(pos) && DENIAL_CALLS.get() > 0
                            && world.getBlockState(pos).isOf(Blocks.STONE) && ElectricToolData.charge(drill) == 300
                            && countDrops(world, pos, Items.COBBLESTONE) == 0,
                    "Electric tool bypassed a native Fabric protection callback or charged cancelled work");
            context.complete();
        } finally { DENIED_PLAYER.set(null); player.discard(); clearDrops(world, pos); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void ironTierUnbreakableAdventureAndCorruptChargeAllRefuseWithoutPayment(TestContext context) {
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context); var player = player(context, pos);
        try {
            ItemStack drill = tool("powered_drill", 300); player.setStackInHand(Hand.MAIN_HAND, drill);
            for (var block : java.util.List.of(Blocks.OBSIDIAN, Blocks.BEDROCK)) {
                world.setBlockState(pos, block.getDefaultState());
                context.assertTrue(!player.interactionManager.tryBreakBlock(pos) && world.getBlockState(pos).isOf(block)
                                && ElectricToolData.charge(drill) == 300,
                        "Electric drill bypassed its tier or an unbreakable block");
            }
            world.setBlockState(pos, Blocks.STONE.getDefaultState()); player.changeGameMode(GameMode.ADVENTURE);
            context.assertTrue(!player.interactionManager.tryBreakBlock(pos) && world.getBlockState(pos).isOf(Blocks.STONE)
                    && ElectricToolData.charge(drill) == 300, "Electric drill bypassed adventure permissions");
            player.changeGameMode(GameMode.SURVIVAL);
            NbtComponent.set(DataComponentTypes.CUSTOM_DATA, drill, root -> {
                var data = new NbtCompound(); data.putInt("version", 1); data.putInt("charge", ElectricToolData.CAPACITY + 1);
                root.put(ElectricToolData.KEY, data);
            });
            ItemStack before = drill.copy();
            context.assertTrue(!drill.isSuitableFor(Blocks.STONE.getDefaultState()) && !player.interactionManager.tryBreakBlock(pos)
                            && world.getBlockState(pos).isOf(Blocks.STONE) && ItemStack.areEqual(before, drill),
                    "Malformed charge was accepted or silently repaired during mining");
            context.complete();
        } finally { player.discard(); clearDrops(world, pos); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void chargerTransfersRealEnergyPreservesComponentsAndCannotRechargeOnReopen(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context), powerPos = pos.east();
        var path = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/electric-tool-tests/charge-" + UUID.randomUUID() + ".json");
        try {
            world.setBlockState(pos, FactoryContent.block("equipment_charger").getDefaultState());
            world.setBlockState(powerPos, FactoryContent.block("accumulator").getDefaultState());
            var power = (FactoryNodeEntity) world.getBlockEntity(powerPos); var powerState = power.snapshot(); powerState.energy = 1000; power.restore(powerState);
            var node = (FactoryNodeEntity) world.getBlockEntity(pos); var state = node.snapshot();
            ItemStack saw = tool("powered_chainsaw", 9000); saw.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Paid field saw"));
            NbtComponent.set(DataComponentTypes.CUSTOM_DATA, saw, root -> root.putString("owner_note", "preserve")); state.items.set(0, saw);
            for (int i = 9; i < 18; i++) state.items.set(i, new ItemStack(Items.DIRT, 64)); node.restore(state);
            try (var session = FactorySession.open(world, path)) {
                session.track(pos); cycle(session);
                context.assertTrue(power.snapshot().energy == 1000 && ElectricToolData.charge(node.getStack(0)) == 9000,
                        "Blocked charger output spent energy or changed the tool");
                session.configure(pos, value -> value.items.set(9, ItemStack.EMPTY)); cycle(session);
                context.assertTrue(power.snapshot().energy == 0 && ElectricToolData.charge(node.getStack(0)) == 10000,
                        "Charging did not exchange exactly 1000 stored machine energy for tool charge");
            }
            for (int reopen = 0; reopen < 2; reopen++) try (var session = FactorySession.open(world, path)) {
                session.recover(); session.track(pos); cycle(session);
                context.assertTrue(power.snapshot().energy == 0 && ElectricToolData.charge(node.getStack(0)) == 10000 && node.getStack(9).isEmpty(),
                        "Reopening charged again or bypassed the original completion deadline");
            }
            try (var session = FactorySession.open(world, path)) {
                session.configure(pos, value -> value.readyAt = 0); session.track(pos); cycle(session);
                ItemStack output = node.getStack(9);
                context.assertTrue(node.getStack(0).isEmpty() && output.getCount() == 1 && ElectricToolData.charge(output) == 10000
                                && output.getName().getString().equals("Paid field saw")
                                && output.get(DataComponentTypes.CUSTOM_DATA).getNbt().getString("owner_note").equals("preserve"),
                        "Charger duplicated or replaced the original tool components");
                ItemStack invalid = tool("powered_drill", 0);
                NbtComponent.set(DataComponentTypes.CUSTOM_DATA, invalid, root -> root.putInt(ElectricToolData.KEY, 7));
                session.configure(powerPos, value -> value.energy = 1000);
                session.configure(pos, value -> { value.items.set(0, invalid); value.readyAt = 0; }); cycle(session);
                context.assertTrue(power.snapshot().energy == 1000 && ItemStack.areEqual(node.getStack(0), invalid),
                        "Malformed tool was reset or charged instead of staying untouched");
            }
            context.complete();
        } finally {
            if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState());
            if (world.getBlockEntity(powerPos) instanceof FactoryNodeEntity power) power.clear(); world.setBlockState(powerPos, Blocks.AIR.getDefaultState());
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void chargerSkipsUnrelatedAndCorruptFirstSlotAndChargesTwoLaterToolsSequentially(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context), powerPos = pos.east();
        ItemStack malformed = tool("powered_drill", 0);
        NbtComponent.set(DataComponentTypes.CUSTOM_DATA, malformed, root -> root.putInt(ElectricToolData.KEY, 7));
        for (ItemStack blocker : java.util.List.of(new ItemStack(Items.STONE, 64), malformed)) {
            var path = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/electric-tool-tests/slots-" + UUID.randomUUID() + ".json");
            try {
                world.setBlockState(pos, FactoryContent.block("equipment_charger").getDefaultState());
                world.setBlockState(powerPos, FactoryContent.block("accumulator").getDefaultState());
                var power = (FactoryNodeEntity) world.getBlockEntity(powerPos); var powerState = power.snapshot();
                powerState.energy = 1500; power.restore(powerState);
                var node = (FactoryNodeEntity) world.getBlockEntity(pos); var state = node.snapshot();
                ItemStack drill = tool("powered_drill", 9500), saw = tool("powered_chainsaw", 9000);
                drill.set(DataComponentTypes.CUSTOM_NAME, Text.literal("First queued tool"));
                saw.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Last input slot tool"));
                state.items.set(0, blocker.copy()); state.items.set(1, drill); state.items.set(8, saw); node.restore(state);
                try (var session = FactorySession.open(world, path)) {
                    session.track(pos); cycle(session);
                    context.assertTrue(ItemStack.areEqual(node.getStack(0), blocker) && ElectricToolData.charge(node.getStack(1)) == 10000
                                    && ElectricToolData.charge(node.getStack(8)) == 9000 && power.snapshot().energy == 1000
                                    && node.getStack(9).isEmpty(),
                            "Earlier unrelated/corrupt input hid the valid tool or charger processed multiple tools at once");
                    session.configure(pos, value -> value.readyAt = 0); cycle(session);
                    context.assertTrue(node.getStack(1).isEmpty() && node.getStack(9).isOf(drill.getItem())
                                    && ElectricToolData.charge(node.getStack(9)) == 10000 && power.snapshot().energy == 1000
                                    && ElectricToolData.charge(node.getStack(8)) == 9000,
                            "Full tool did not transfer from its actual source slot without charging the next tool");
                    session.configure(pos, value -> value.readyAt = 0); cycle(session);
                    context.assertTrue(ElectricToolData.charge(node.getStack(8)) == 10000 && power.snapshot().energy == 0
                                    && node.getStack(10).isEmpty() && ElectricToolData.charge(node.getStack(9)) == 10000,
                            "Last input slot did not receive the remaining exact 1000 energy");
                    session.configure(pos, value -> value.readyAt = 0); cycle(session);
                    ItemStack expectedDrill = drill.copy(), expectedSaw = saw.copy();
                    ElectricToolData.charge(expectedDrill, 10000); ElectricToolData.charge(expectedSaw, 10000);
                    context.assertTrue(node.getStack(1).isEmpty() && node.getStack(8).isEmpty()
                                    && ItemStack.areEqual(node.getStack(9), expectedDrill) && ItemStack.areEqual(node.getStack(10), expectedSaw)
                                    && ItemStack.areEqual(node.getStack(0), blocker) && power.snapshot().energy == 0,
                            "Sequential charging lost components, duplicated a tool, cleared the wrong slot or changed the blocker");
                }
                try (var session = FactorySession.open(world, path)) {
                    session.recover(); session.track(pos); cycle(session);
                    context.assertTrue(ItemStack.areEqual(node.getStack(0), blocker) && node.getStack(9).getCount() == 1
                                    && node.getStack(10).getCount() == 1 && power.snapshot().energy == 0,
                            "Reopening two completed slot transfers duplicated a tool or modified rejected input");
                }
            } finally {
                if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState());
                if (world.getBlockEntity(powerPos) instanceof FactoryNodeEntity power) power.clear(); world.setBlockState(powerPos, Blocks.AIR.getDefaultState());
            }
        }
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void creativeStillRequiresChargeButNativeSuccessfulBreakNeitherBillsNorDrops(TestContext context) {
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context); var player = player(context, pos);
        try {
            player.changeGameMode(GameMode.CREATIVE);
            ItemStack drill = tool("powered_drill", 100); player.setStackInHand(Hand.MAIN_HAND, drill);
            world.setBlockState(pos, Blocks.STONE.getDefaultState());
            context.assertTrue(player.interactionManager.tryBreakBlock(pos) && world.getBlockState(pos).isAir()
                            && ElectricToolData.charge(drill) == 100 && countDrops(world, pos, Items.COBBLESTONE) == 0,
                    "Creative break did not preserve native no-payment/no-loot behavior after tool admission");
            ElectricToolData.charge(drill, 0); world.setBlockState(pos, Blocks.STONE.getDefaultState());
            context.assertTrue(!player.interactionManager.tryBreakBlock(pos) && world.getBlockState(pos).isOf(Blocks.STONE),
                    "Empty electric tool bypassed its charge gate in Creative");
            ElectricToolData.charge(drill, 100); world.setBlockState(pos, Blocks.OBSIDIAN.getDefaultState());
            context.assertTrue(!player.interactionManager.tryBreakBlock(pos) && world.getBlockState(pos).isOf(Blocks.OBSIDIAN)
                            && ElectricToolData.charge(drill) == 100,
                    "Creative bypassed the electric drill's explicit iron-tier admission gate");
            context.complete();
        } finally { player.discard(); clearDrops(world, pos); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }

    private static ItemStack tool(String id, int charge) {
        var result = new ItemStack(FactoryContent.ITEMS.get(id)); ElectricToolData.charge(result, charge); return result;
    }
    private static ServerPlayerEntity player(TestContext context, BlockPos target) {
        var result = context.createMockCreativeServerPlayerInWorld(); result.changeGameMode(GameMode.SURVIVAL);
        result.setPosition(Vec3d.ofBottomCenter(target.west(2))); return result;
    }
    private static int countDrops(ServerWorld world, BlockPos pos, net.minecraft.item.Item item) {
        return world.getEntitiesByClass(ItemEntity.class, new Box(pos).expand(2), entity -> entity.getStack().isOf(item))
                .stream().mapToInt(entity -> entity.getStack().getCount()).sum();
    }
    private static void clearDrops(ServerWorld world, BlockPos pos) {
        world.getEntitiesByClass(ItemEntity.class, new Box(pos).expand(2), entity -> true).forEach(ItemEntity::discard);
    }
    private static void cycle(FactorySession session) throws Exception {
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1); session.cycle(runtime);
    }
}
