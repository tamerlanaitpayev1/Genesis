package dev.genesis.fabric.client;

import com.google.gson.JsonParser;
import dev.genesis.fabric.ui.ColonyPanelPayloads;
import dev.genesis.fabric.ui.GenesisUiContent;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

/** One connection-wide sequence; no polling when the guide is closed. */
public final class GenesisGuideClient {
    private static KeyBinding open;
    private static int sequence;
    private GenesisGuideClient() { }
    public static void register() {
        open = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.genesis.guide", InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_G, "key.categories.genesis"));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (open.wasPressed()) if (client.player != null && client.currentScreen == null)
                client.setScreen(new GenesisGuideScreen());
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> sequence = 0);
        ClientPlayNetworking.registerGlobalReceiver(ColonyPanelPayloads.Snapshot.ID, (payload, context) -> {
            try {
                var data = JsonParser.parseString(payload.json()).getAsJsonObject();
                if (payload.open() && context.client().player != null) context.client().setScreen(new GenesisGuideScreen());
                if (context.client().currentScreen instanceof GenesisGuideScreen screen) screen.receive(payload.sequence(), data);
            } catch (RuntimeException ignored) { /* A malformed display snapshot never changes game state. */ }
        });
        UseItemCallback.EVENT.register((player, world, hand) -> {
            var stack = player.getStackInHand(hand);
            if (world.isClient && stack.isOf(GenesisUiContent.GUIDE)) {
                MinecraftClient.getInstance().setScreen(new GenesisGuideScreen());
                return TypedActionResult.success(stack);
            }
            return TypedActionResult.pass(stack);
        });
        ItemTooltipCallback.EVENT.register((stack, context, type, lines) -> {
            var id = Registries.ITEM.getId(stack.getItem());
            if (id.getNamespace().equals("genesis")) {
                if (stack.isOf(GenesisUiContent.GUIDE)) lines.add(Text.translatable("genesis.guide.book_tip").formatted(Formatting.GOLD));
                lines.add(Text.translatable("genesis.guide.item_tip", open.getBoundKeyLocalizedText()).formatted(Formatting.GRAY));
            }
        });
    }
    public static int request(int action, BlockPos target) {
        if (MinecraftClient.getInstance().getNetworkHandler() == null) return -1;
        if (!ClientPlayNetworking.canSend(ColonyPanelPayloads.Request.ID)) return -1;
        if (sequence == Integer.MAX_VALUE) return -1;
        int next = ++sequence;
        ClientPlayNetworking.send(new ColonyPanelPayloads.Request(next, action, target));
        return next;
    }
}
