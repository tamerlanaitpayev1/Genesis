package dev.genesis.fabric.ui;

import net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

/** Discoverable entry points. No third-party content or separate simulation state. */
public final class GenesisUiContent {
    public static final Item GUIDE = new Item(new Item.Settings().maxCount(1));
    private GenesisUiContent() { }
    public static void register() {
        Registry.register(Registries.ITEM, Identifier.of("genesis", "guide_book"), GUIDE);
        Registry.register(Registries.ITEM_GROUP, Identifier.of("genesis", "genesis"), FabricItemGroup.builder()
                .displayName(Text.translatable("itemGroup.genesis")).icon(() -> new ItemStack(GUIDE))
                .entries((context, entries) -> {
                    entries.add(GUIDE);
                    Registries.ITEM.getIds().stream().filter(id -> id.getNamespace().equals("genesis")
                            && !id.getPath().equals("guide_book")).sorted().forEach(id -> entries.add(Registries.ITEM.get(id)));
                }).build());
        PayloadTypeRegistry.playC2S().register(ColonyPanelPayloads.Request.ID, ColonyPanelPayloads.Request.CODEC);
        PayloadTypeRegistry.playS2C().register(ColonyPanelPayloads.Snapshot.ID, ColonyPanelPayloads.Snapshot.CODEC);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                handler.player.sendMessage(Text.translatable("genesis.guide.join_hint"), false));
    }
}
