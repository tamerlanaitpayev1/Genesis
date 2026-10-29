package dev.genesis.fabric.client;

import dev.genesis.fabric.factory.FactoryContent;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreens;
import net.minecraft.client.render.block.entity.BlockEntityRendererFactories;

/** Fabric only loads this entrypoint on the graphical client, never on a dedicated server. */
@Environment(EnvType.CLIENT)
public final class GenesisClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        GenesisGuideClient.register();
        net.fabricmc.fabric.api.blockrenderlayer.v1.BlockRenderLayerMap.INSTANCE.putBlocks(
                net.minecraft.client.render.RenderLayer.getCutout(), FactoryContent.block("lab"), FactoryContent.block("beacon"));
        net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents.START.register(context -> FactoryBeltRenderer.beginWorldPass());
        net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents.END.register(context -> FactoryBeltRenderer.endWorldPass());
        BlockEntityRendererFactories.register(FactoryContent.NODE_ENTITY, FactoryBeltRenderer::new);
        HandledScreens.register(FactoryContent.BELT_SCREEN, GenericContainerScreen::new);
        HandledScreens.register(FactoryContent.MACHINE_SCREEN, FactoryMachineScreen::new);
        net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry.register(
                dev.genesis.fabric.factory.vehicle.VehicleContent.VEHICLE, GroundVehicleRenderer::new);
    }
}
