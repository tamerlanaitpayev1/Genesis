package dev.genesis.fabric.client;

import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryNodeBlock;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRendererFactory;
import net.minecraft.client.render.item.ItemRenderer;
import net.minecraft.client.render.model.json.ModelTransformationMode;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RotationAxis;
import net.minecraft.util.math.Vec3d;
import org.joml.Quaternionf;

/** Draws only currently confirmed display stacks. No entity, client ticker, cargo prediction or inventory NBT. */
@Environment(EnvType.CLIENT)
public final class FactoryBeltRenderer implements BlockEntityRenderer<FactoryNodeEntity> {
    public static final int MAX_RENDER_DISTANCE = 32;
    public static final int MAX_MODELS_PER_WORLD_PASS = 256;
    // Render-thread only; closed before/after a world pass. No retained entities or positions.
    private static int remainingModels;
    public static void beginWorldPass() { remainingModels = MAX_MODELS_PER_WORLD_PASS; }
    public static void endWorldPass() { remainingModels = 0; }
    private static final int SLOT_COUNT = 8;
    private static final float ITEM_SCALE = 0.23F;
    private static final float LANE_OFFSET = 0.1875F;
    private static final float FRONT_Z = -0.375F;
    private static final float CELL_SPACING = 0.25F;
    private static final Quaternionf FLAT_ITEM = RotationAxis.POSITIVE_X.rotationDegrees(90.0F);
    // Matrices read these quaternions; no per-stack rotation objects or persistent renderer-side entity map.
    private static final Quaternionf[] FACING_ROTATIONS = rotations();
    private final ItemRenderer itemRenderer;

    public FactoryBeltRenderer(BlockEntityRendererFactory.Context context) {
        itemRenderer = context.getItemRenderer();
    }

    @Override
    public void render(FactoryNodeEntity entity, float tickDelta, MatrixStack matrices,
                       VertexConsumerProvider vertices, int light, int overlay) {
        var world = entity.getWorld();
        if (remainingModels == 0 || world == null || entity.isRemoved() || !entity.hasBeltRenderCargo()) return;
        var state = entity.getCachedState();
        if (!state.contains(FactoryNodeBlock.FACING) || !isBelt(FactoryContent.kind(state))) return;

        Direction facing = state.get(FactoryNodeBlock.FACING);
        int duration = MathHelper.clamp(entity.beltRenderDurationTicks(), 1, 10);
        float age = (float) (world.getTime() - entity.beltRenderReceivedTick()) + MathHelper.clamp(tickDelta, 0.0F, 1.0F);
        float progress = MathHelper.clamp(age / duration, 0.0F, 1.0F);
        int seed = (int) entity.getPos().asLong();
        matrices.push();
        try {
            matrices.translate(0.5, 0.0, 0.5);
            matrices.multiply(FACING_ROTATIONS[facing.getHorizontal()]);
            for (int slot = 0; slot < SLOT_COUNT; slot++) {
                // Getter returns a cached, component-free visual stack. Never copy or mutate the real inventory.
                ItemStack display = entity.beltRenderStack(slot);
                if (display.isEmpty()) continue;
                if (remainingModels == 0) return; // The outer finally still restores the matrix stack.
                remainingModels--;
                int previous = entity.beltRenderFromSlot(slot);
                float cell = slot / 2;
                // Only an explicitly confirmed adjacent move in the same lane may animate.
                // Newly received cargo snaps; departed cargo is never drawn from a previous snapshot.
                if (previous == slot + 2 && previous < SLOT_COUNT)
                    cell = MathHelper.lerp(progress, previous / 2, cell);
                float x = (slot & 1) == 0 ? -LANE_OFFSET : LANE_OFFSET;
                float z = FRONT_Z + cell * CELL_SPACING;
                float height = display.getItem() instanceof BlockItem ? 0.33F : 0.275F;
                matrices.push();
                try {
                    matrices.translate(x, height, z);
                    matrices.multiply(FLAT_ITEM);
                    matrices.scale(ITEM_SCALE, ITEM_SCALE, ITEM_SCALE);
                    // One model represents one occupied stack, independently of its count.
                    itemRenderer.renderItem(display, ModelTransformationMode.FIXED, light, overlay,
                            matrices, vertices, world, seed + slot);
                } finally { matrices.pop(); }
            }
        } finally { matrices.pop(); }
    }

    @Override
    public int getRenderDistance() { return MAX_RENDER_DISTANCE; }

    @Override
    public boolean isInRenderDistance(FactoryNodeEntity entity, Vec3d camera) {
        return entity.hasBeltRenderCargo() && BlockEntityRenderer.super.isInRenderDistance(entity, camera);
    }

    private static boolean isBelt(String kind) {
        return switch (kind) {
            case "transport_belt", "fast_belt", "express_belt", "splitter", "underground_belt" -> true;
            default -> false;
        };
    }

    private static Quaternionf[] rotations() {
        Quaternionf[] result = new Quaternionf[4];
        for (Direction direction : new Direction[]{Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST})
            result[direction.getHorizontal()] = RotationAxis.POSITIVE_Y.rotationDegrees(180.0F - direction.asRotation());
        return result;
    }
}
