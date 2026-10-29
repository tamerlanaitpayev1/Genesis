package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.LiveInventoryProtection;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.collection.DefaultedList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Also protects a port whose vanilla barrel screen was opened before a failed checkpoint. */
@Mixin(ScreenHandler.class)
public abstract class ScreenInventoryProtectionMixin {
    @Shadow @Final public DefaultedList<Slot> slots;

    @Inject(method = "onSlotClick", at = @At("HEAD"), cancellable = true)
    private void genesis$blockLockedScreen(int slotIndex, int button, SlotActionType action, PlayerEntity player,
                                           CallbackInfo callback) {
        if (!player.getWorld().isClient && slots.stream().anyMatch(slot -> LiveInventoryProtection.isProtected(slot.inventory))) {
            callback.cancel();
            ((ScreenHandler) (Object) this).syncState();
        }
    }
}
