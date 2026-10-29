package dev.genesis.fabric.factory.equipment;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.attribute.EntityAttributeModifier;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.DamageTypeTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;
import java.util.IdentityHashMap;
import java.util.Map;

/** Paid vanilla player effects. At most three modules and one twenty-tick movement lease per online wearer. */
public final class EquipmentRuntime {
    public static final Identifier SPEED_MODIFIER = Identifier.of("genesis", "powered_exoskeleton");
    public static final int MAX_POWERED_PLAYERS = 128;
    private static final Map<ServerPlayerEntity, Lease> PLAYERS = new IdentityHashMap<>();
    private static boolean registered;
    private EquipmentRuntime() { }
    private static final class Lease {
        final ItemStack armor;
        long nextUpdate, speedUntil;
        Lease(ItemStack armor, long tick) { this.armor = armor; nextUpdate = tick; }
    }
    public static void register() {
        if (registered) return; registered = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            PerformanceRuntime runtime = PerformanceRuntime.forServer(server); runtime.beginTick(server.getTicks());
            long tick = Integer.toUnsignedLong(server.getTicks());
            var players = server.getPlayerManager().getPlayerList();
            // Rotate the first claimant while still visiting everyone to expire previously paid leases.
            int size = players.size(), first = size == 0 ? 0 : (int) (tick % size);
            for (int i = 0; i < size; i++) tickPlayer(players.get((first + i) % size), tick, runtime);
        });
        ServerLivingEntityEvents.ALLOW_DAMAGE.register(EquipmentRuntime::allowDamage);
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> { if (entity instanceof ServerPlayerEntity player) clear(player); });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> clear(handler.player));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> clear(handler.player));
        ServerPlayerEvents.COPY_FROM.register((old, player, alive) -> { clear(old); clear(player); });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            for (var player : java.util.List.copyOf(PLAYERS.keySet())) if (player.getServer() == server) clear(player);
        });
    }
    /** Public deterministic entrypoint also used by native GameTests; no inventory is copied to a side ledger. */
    public static void tickPlayer(ServerPlayerEntity player, long tick, PerformanceRuntime runtime) {
        ItemStack armor = player.getEquippedStack(EquipmentSlot.CHEST);
        if (!player.isAlive() || player.isSpectator() || !EquipmentData.armor(armor)) { clear(player); return; }
        Lease lease = PLAYERS.get(player);
        if (lease != null && lease.armor != armor) { clear(player); lease = null; }
        if (lease == null) {
            if (PLAYERS.size() >= MAX_POWERED_PLAYERS) { removeSpeed(player); return; }
            lease = new Lease(armor, tick); PLAYERS.put(player, lease);
        }
        if (tick >= lease.speedUntil) removeSpeed(player);
        if (tick < lease.nextUpdate) return;
        if (!runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION)) { lease.nextUpdate = tick + 1; return; }
        lease.nextUpdate = tick + 20;
        try {
            var modules = EquipmentData.modules(armor); EquipmentData.charge(armor);
            boolean speed = modules.stream().anyMatch(item -> EquipmentData.module(item).equals(EquipmentData.SPEED));
            boolean vision = modules.stream().anyMatch(item -> EquipmentData.module(item).equals(EquipmentData.VISION));
            if (speed && EquipmentData.spend(armor, 20)) {
                var attribute = player.getAttributeInstance(EntityAttributes.GENERIC_MOVEMENT_SPEED);
                if (attribute != null) {
                    attribute.removeModifier(SPEED_MODIFIER);
                    attribute.addTemporaryModifier(new EntityAttributeModifier(SPEED_MODIFIER, 0.2, EntityAttributeModifier.Operation.ADD_MULTIPLIED_BASE));
                    lease.speedUntil = tick + 20;
                }
            } else { lease.speedUntil = tick; removeSpeed(player); }
            if (vision) {
                StatusEffectInstance existing = player.getStatusEffect(StatusEffects.NIGHT_VISION);
                if (existing == null || !existing.isInfinite() && existing.getDuration() < 220) {
                    int extension = 220 - (existing == null ? 0 : Math.max(0, existing.getDuration()));
                    if (EquipmentData.spend(armor, (extension + 1) / 2)) player.addStatusEffect(new StatusEffectInstance(StatusEffects.NIGHT_VISION,
                            220, existing == null ? 0 : existing.getAmplifier(), true, false, true));
                }
            }
            player.getInventory().markDirty();
        } catch (IllegalArgumentException corrupt) { lease.speedUntil = tick; removeSpeed(player); }
    }
    /** Shield pays the original hit's exact rounded-up cost; insufficient energy lets vanilla handle the complete hit. */
    public static boolean allowDamage(LivingEntity entity, DamageSource source, float amount) {
        if (!(entity instanceof ServerPlayerEntity player) || !player.isAlive() || player.isSpectator()
                || !Float.isFinite(amount) || amount <= 0 || source.isIn(DamageTypeTags.BYPASSES_ARMOR)
                || player.timeUntilRegen > 10 && !source.isIn(DamageTypeTags.BYPASSES_COOLDOWN)
                || player.blockedByShield(source)) return true;
        ItemStack armor = player.getEquippedStack(EquipmentSlot.CHEST);
        if (!EquipmentData.armor(armor)) return true;
        double exactCost = Math.ceil((double) amount * 100);
        if (exactCost > EquipmentData.CAPACITY) return true;
        try {
            if (!EquipmentData.has(armor, EquipmentData.SHIELD) || !EquipmentData.spend(armor, (int) exactCost)) return true;
            player.getInventory().markDirty(); return false;
        } catch (IllegalArgumentException corrupt) { return true; }
    }
    public static void clear(ServerPlayerEntity player) { PLAYERS.remove(player); removeSpeed(player); }
    private static void removeSpeed(ServerPlayerEntity player) {
        var attribute = player.getAttributeInstance(EntityAttributes.GENERIC_MOVEMENT_SPEED);
        if (attribute != null) attribute.removeModifier(SPEED_MODIFIER);
    }
}
