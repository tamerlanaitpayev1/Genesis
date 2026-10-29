package dev.genesis.fabric;

import dev.genesis.fabric.factory.*;
import dev.genesis.fabric.factory.equipment.*;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.GameMode;
import java.util.List;
import java.util.UUID;

/** Native item components, player hooks and block-only charging transactions. */
public final class EquipmentGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void survivalUseInstallsAndExtractsRealModulesWithoutDuplicatingOrLosingFullInventory(TestContext context) {
        var player = context.createMockPlayer(GameMode.SURVIVAL); player.setSneaking(true);
        ItemStack armor = armor(); player.setStackInHand(Hand.MAIN_HAND, armor);
        var module = new ItemStack(FactoryContent.ITEMS.get("energy_shield_module"), 2); player.setStackInHand(Hand.OFF_HAND, module);
        armor.getItem().use(context.getWorld(), player, Hand.MAIN_HAND);
        context.assertTrue(EquipmentData.has(armor, EquipmentData.SHIELD) && module.getCount() == 1, "Installing a module did not consume exactly one real offhand item");
        armor.getItem().use(context.getWorld(), player, Hand.MAIN_HAND);
        context.assertTrue(module.getCount() == 1 && EquipmentData.modules(armor).stream().filter(stack -> !stack.isEmpty()).count() == 1, "Duplicate module insertion consumed or copied resources");
        player.setStackInHand(Hand.OFF_HAND, ItemStack.EMPTY);
        for (int i = 0; i < player.getInventory().main.size(); i++) if (player.getInventory().main.get(i) != armor) player.getInventory().main.set(i, new ItemStack(Items.STONE, 64));
        armor.getItem().use(context.getWorld(), player, Hand.MAIN_HAND);
        context.assertTrue(EquipmentData.has(armor, EquipmentData.SHIELD), "Full inventory discarded an installed module");
        player.getInventory().main.set(8, ItemStack.EMPTY); armor.getItem().use(context.getWorld(), player, Hand.MAIN_HAND);
        context.assertTrue(!EquipmentData.has(armor, EquipmentData.SHIELD)
                && player.getInventory().main.stream().filter(stack -> EquipmentData.module(stack).equals(EquipmentData.SHIELD)).mapToInt(ItemStack::getCount).sum() == 1,
                "Module extraction failed to transfer exactly one item");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void shieldPaysExactNativeDamageAndCannotBlockBypassOrInsufficientCharge(TestContext context) {
        var player = player(context);
        // Native server players start with sixty ticks of join protection, before Fabric's damage callback.
        for (int tick = 0; tick < 61; tick++) player.tick();
        var armor = armor("energy_shield_module"); player.equipStack(EquipmentSlot.CHEST, armor);
        var source = player.getDamageSources().cactus(); // Fixed damage independent of the server difficulty.
        try {
            EquipmentData.charge(armor, 1000); float health = player.getHealth();
            player.damage(source, 2.5f);
            context.assertTrue(player.getHealth() == health && EquipmentData.charge(armor) == 750,
                    "Native shield payment: health=" + player.getHealth() + "/" + health + ", charge=" + EquipmentData.charge(armor));
            context.assertTrue(EquipmentRuntime.allowDamage(player, player.getDamageSources().outOfWorld(), 2)
                    && EquipmentData.charge(armor) == 750, "Shield blocked a bypass-armor damage source or charged for it");
            EquipmentData.charge(armor, 99);
            context.assertTrue(EquipmentRuntime.allowDamage(player, source, 1) && EquipmentData.charge(armor) == 99,
                    "Insufficient shield energy granted partial/free protection or consumed a failed payment");
            context.assertTrue(EquipmentRuntime.allowDamage(player, source, Float.NaN), "Nonfinite hit was accepted as payable equipment work");
            EquipmentData.charge(armor, 1000); player.timeUntilRegen = 20;
            context.assertTrue(EquipmentRuntime.allowDamage(player, source, 1) && EquipmentData.charge(armor) == 1000,
                    "Shield charged during native hurt cooldown before vanilla could reject a repeated hit");
            context.complete();
        } finally { EquipmentRuntime.clear(player); player.discard(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void movementLeaseExpiresAndUnequipDeathAndRejoinCleanupNeverLeaveAFreeModifier(TestContext context) {
        var player = player(context); var armor = armor("exoskeleton_module"); player.equipStack(EquipmentSlot.CHEST, armor);
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced());
        try {
            EquipmentData.charge(armor, 60); runtime.beginTick(0); EquipmentRuntime.tickPlayer(player, 0, runtime);
            var attribute = player.getAttributeInstance(EntityAttributes.GENERIC_MOVEMENT_SPEED);
            context.assertTrue(attribute.hasModifier(EquipmentRuntime.SPEED_MODIFIER) && EquipmentData.charge(armor) == 40, "Exoskeleton did not buy a twenty-tick vanilla movement modifier");
            runtime.beginTick(19); EquipmentRuntime.tickPlayer(player, 19, runtime);
            context.assertTrue(EquipmentData.charge(armor) == 40 && attribute.hasModifier(EquipmentRuntime.SPEED_MODIFIER), "Movement lease billed twice before expiry");
            player.equipStack(EquipmentSlot.CHEST, ItemStack.EMPTY); runtime.beginTick(20); EquipmentRuntime.tickPlayer(player, 20, runtime);
            context.assertTrue(!attribute.hasModifier(EquipmentRuntime.SPEED_MODIFIER), "Unequipping retained the movement effect");
            player.equipStack(EquipmentSlot.CHEST, armor); runtime.beginTick(21); EquipmentRuntime.tickPlayer(player, 21, runtime);
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(player, player.getDamageSources().generic());
            context.assertTrue(!attribute.hasModifier(EquipmentRuntime.SPEED_MODIFIER), "Death cleanup retained the temporary modifier");
            runtime.beginTick(22); EquipmentRuntime.tickPlayer(player, 22, runtime); EquipmentRuntime.clear(player);
            context.assertTrue(!attribute.hasModifier(EquipmentRuntime.SPEED_MODIFIER) && EquipmentData.charge(armor) == 0,
                    "Disconnect/rejoin cleanup refunded spent energy or retained the speed effect");
            runtime.beginTick(42); EquipmentRuntime.tickPlayer(player, 42, runtime);
            context.assertTrue(!attribute.hasModifier(EquipmentRuntime.SPEED_MODIFIER), "Empty battery recreated the movement modifier");
            context.complete();
        } finally { EquipmentRuntime.clear(player); player.discard(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void visionOnlyPaysForAddedDurationAndNativeDropNbtPreservesModulesChargeAndName(TestContext context) {
        var player = player(context); var armor = armor("night_vision_module", "energy_shield_module"); player.equipStack(EquipmentSlot.CHEST, armor);
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced());
        try {
            armor.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Field suit 7")); EquipmentData.charge(armor, 1000);
            player.addStatusEffect(new StatusEffectInstance(StatusEffects.NIGHT_VISION, 600, 0)); runtime.beginTick(0); EquipmentRuntime.tickPlayer(player, 0, runtime);
            context.assertTrue(EquipmentData.charge(armor) == 1000 && player.getStatusEffect(StatusEffects.NIGHT_VISION).getDuration() == 600, "Equipment replaced or charged for an existing longer potion");
            player.removeStatusEffect(StatusEffects.NIGHT_VISION); runtime.beginTick(20); EquipmentRuntime.tickPlayer(player, 20, runtime);
            context.assertTrue(EquipmentData.charge(armor) == 890 && player.getStatusEffect(StatusEffects.NIGHT_VISION).getDuration() == 220, "Vision did not prepay exactly the added 220 ticks");
            ItemStack restored = ItemStack.fromNbt(context.getWorld().getRegistryManager(), armor.encode(context.getWorld().getRegistryManager())).orElseThrow();
            context.assertTrue(ItemStack.areEqual(restored, armor) && EquipmentData.has(restored, EquipmentData.VISION)
                    && EquipmentData.has(restored, EquipmentData.SHIELD) && EquipmentData.charge(restored) == 890, "Native item NBT lost charge/modules/name");
            player.equipStack(EquipmentSlot.CHEST, ItemStack.EMPTY); var dropped = player.dropItem(armor, false, true);
            context.assertTrue(dropped != null && ItemStack.areEqual(dropped.getStack(), restored), "Native drop changed the owned equipment stack");
            dropped.discard(); context.complete();
        } finally { EquipmentRuntime.clear(player); player.discard(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void chargerPaysInsideFactoryWalAndReopenCannotDuplicateBatteryEnergyOrArmor(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = SettlementFixture.prepare(context), powerPos = pos.east();
        var path = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/equipment-tests/charge-" + UUID.randomUUID() + ".json");
        try {
            world.setBlockState(pos, FactoryContent.block("equipment_charger").getDefaultState());
            world.setBlockState(powerPos, FactoryContent.block("accumulator").getDefaultState());
            var power = (FactoryNodeEntity) world.getBlockEntity(powerPos); var powerState = power.snapshot();
            powerState.energy = 1000; power.restore(powerState);
            var node = (FactoryNodeEntity) world.getBlockEntity(pos); var state = node.snapshot();
            var armor = armor("exoskeleton_module"); armor.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Charger-owned suit")); EquipmentData.charge(armor, 9000);
            state.items.set(0, armor);
            for (int i = 9; i < 18; i++) state.items.set(i, new ItemStack(Items.DIRT, 64)); node.restore(state);
            try (var session = FactorySession.open(world, path)) {
                session.track(pos); cycle(session);
                context.assertTrue(power.snapshot().energy == 1000 && EquipmentData.charge(node.getStack(0)) == 9000, "Blocked charger spent energy or edited its battery");
                session.configure(pos, value -> value.items.set(9, ItemStack.EMPTY)); cycle(session);
                context.assertTrue(power.snapshot().energy == 0 && EquipmentData.charge(node.getStack(0)) == 10000
                        && EquipmentData.has(node.getStack(0), EquipmentData.SPEED), "Charger exchange: source=" + power.snapshot().energy
                        + ", charge=" + EquipmentData.charge(node.getStack(0)) + ", modules=" + EquipmentData.modules(node.getStack(0)));
            }
            for (int reopen = 0; reopen < 2; reopen++) try (var session = FactorySession.open(world, path)) {
                session.recover(); session.track(pos); cycle(session);
                context.assertTrue(power.snapshot().energy == 0 && EquipmentData.charge(node.getStack(0)) == 10000 && node.getStack(9).isEmpty(), "Reload duplicated charge or bypassed charger deadline");
            }
            try (var session = FactorySession.open(world, path)) {
                session.configure(pos, value -> value.readyAt = 0); session.track(pos); cycle(session);
                context.assertTrue(node.getStack(0).isEmpty() && node.getStack(9).getCount() == 1 && EquipmentData.charge(node.getStack(9)) == 10000
                        && node.getStack(9).getName().getString().equals("Charger-owned suit"), "Completed charger did not output exactly the original named armor");
                var invalid = armor(); NbtComponent.set(DataComponentTypes.CUSTOM_DATA, invalid, root -> {
                    var data = new NbtCompound(); data.putInt("version", 1); data.putInt("charge", 10001); root.put(EquipmentData.KEY, data);
                });
                session.configure(powerPos, value -> value.energy = 1000);
                session.configure(pos, value -> { value.items.set(0, invalid); value.readyAt = 0; }); cycle(session);
                context.assertTrue(power.snapshot().energy == 1000 && ItemStack.areEqual(node.getStack(0), invalid), "Malformed equipment was reset or charged instead of remaining untouched");
            }
            context.complete();
        } finally {
            if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState());
            if (world.getBlockEntity(powerPos) instanceof FactoryNodeEntity power) power.clear(); world.setBlockState(powerPos, Blocks.AIR.getDefaultState());
        }
    }
    private static ItemStack armor(String... modules) {
        var result = new ItemStack(FactoryContent.ITEMS.get("modular_armor"));
        if (modules.length > 0) result.set(DataComponentTypes.CONTAINER, ContainerComponent.fromStacks(java.util.Arrays.stream(modules).map(id -> new ItemStack(FactoryContent.ITEMS.get(id))).toList()));
        return result;
    }
    private static ServerPlayerEntity player(TestContext context) { var player = context.createMockCreativeServerPlayerInWorld(); player.changeGameMode(GameMode.SURVIVAL); return player; }
    private static void cycle(FactorySession session) throws Exception { var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1); session.cycle(runtime); }
}
