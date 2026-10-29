package dev.genesis.fabric.client;

import dev.genesis.fabric.factory.vehicle.GroundVehicleEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.render.entity.EntityRenderer;
import net.minecraft.client.render.entity.EntityRendererFactory;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.RotationAxis;

/** Seven simple boxes built from Minecraft's own cached block models; no inventory copies or visual entities. */
@Environment(EnvType.CLIENT)
public final class GroundVehicleRenderer extends EntityRenderer<GroundVehicleEntity> {
    private static final BlockState BODY=Blocks.IRON_BLOCK.getDefaultState(), HOOD=Blocks.COPPER_BLOCK.getDefaultState(),
            CABIN=Blocks.CYAN_TERRACOTTA.getDefaultState(), WHEEL=Blocks.COAL_BLOCK.getDefaultState();
    private final BlockRenderManager blocks;
    public GroundVehicleRenderer(EntityRendererFactory.Context context){super(context);blocks=context.getBlockRenderManager();shadowRadius=0.7F;}
    @Override public Identifier getTexture(GroundVehicleEntity entity){return SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE;}
    @Override public void render(GroundVehicleEntity entity,float yaw,float delta,MatrixStack matrices,VertexConsumerProvider vertices,int light){
        if(entity.isRemoved()||dispatcher.getSquaredDistanceToCamera(entity)>64*64)return;
        matrices.push();
        try {
            matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(-yaw));
            box(BODY,matrices,vertices,light,-0.55F,0.22F,-0.6F,1.1F,0.34F,1.2F);
            box(CABIN,matrices,vertices,light,-0.42F,0.56F,-0.5F,0.84F,0.38F,0.65F);
            box(HOOD,matrices,vertices,light,-0.5F,0.56F,0.15F,1F,0.1F,0.42F);
            for(int side=-1;side<=1;side+=2)for(int axle=-1;axle<=1;axle+=2)
                box(WHEEL,matrices,vertices,light,side<0?-0.7F:0.5F,0,axle*0.4F-0.18F,0.2F,0.36F,0.36F);
        }finally{matrices.pop();}
        super.render(entity,yaw,delta,matrices,vertices,light);
    }
    private void box(BlockState state,MatrixStack matrices,VertexConsumerProvider vertices,int light,float x,float y,float z,float width,float height,float depth){
        matrices.push();try{matrices.translate(x,y,z);matrices.scale(width,height,depth);blocks.renderBlockAsEntity(state,matrices,vertices,light,OverlayTexture.DEFAULT_UV);}finally{matrices.pop();}
    }
}
