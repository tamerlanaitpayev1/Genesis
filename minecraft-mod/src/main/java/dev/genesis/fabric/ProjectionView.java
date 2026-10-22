package dev.genesis.fabric;

import dev.genesis.core.WorldState;
import dev.genesis.core.WorldState.AgentState;
import dev.genesis.core.WorldState.Position;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LightningEntity;
import net.minecraft.entity.decoration.DisplayEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Disposable view of the core grid. No terrain edits, item drops, or second inventory. */
final class ProjectionView implements AutoCloseable {
    private final ServerWorld world;
    private final Vec3d origin;
    private final Map<String, Entity> entities = new HashMap<>();

    ProjectionView(ServerWorld world, Vec3d center, WorldState state) {
        this.world = world;
        this.origin = new Vec3d(Math.floor(center.x) - state.settlement().position().x(),
                Math.floor(center.y), Math.floor(center.z) - state.settlement().position().z());
        update(state);
    }

    void update(WorldState state) {
        Set<String> visible = new HashSet<>();
        for (AgentState agent : state.agents()) {
            if (agent.health() <= 0) continue;
            Vec3d position = position(agent.position());
            if (!loaded(position)) continue;
            String key = "resident:" + agent.id();
            visible.add(key);
            Entity entity = entities.get(key);
            if (entity == null || entity.isRemoved()) {
                var villager = new ProjectionVillager(world);
                villager.setAiDisabled(true);
                villager.setNoGravity(true);
                villager.setInvulnerable(true);
                villager.setSilent(true);
                villager.noClip = true;
                villager.setCustomNameVisible(true);
                villager.refreshPositionAndAngles(position.x, position.y, position.z, 0, 0);
                if (!world.spawnEntity(villager)) continue;
                entity = villager;
                entities.put(key, entity);
            }
            entity.refreshPositionAndAngles(position.x, position.y, position.z, entity.getYaw(), 0);
            entity.setCustomName(Text.literal(agent.name() + " [" + agent.id() + "] " + agent.task()));
        }
        marker(visible, "store", state.settlement().position(), "minecraft:chest", "Genesis stockpile");
        for (var node : state.resourceNodes()) {
            if (node.amount() == 0) continue;
            String block = switch (node.type()) {
                case WOOD -> "minecraft:oak_log";
                case FOOD -> "minecraft:hay_block";
                case WATER -> "minecraft:blue_concrete";
            };
            marker(visible, "node:" + node.id(), node.position(), block, node.type() + ": " + node.amount());
        }
        for (var building : state.settlement().buildings()) {
            marker(visible, "building:" + building.id(), building.position(),
                    building.type() == WorldState.BuildingType.HOUSE ? "minecraft:oak_planks" : "minecraft:farmland",
                    building.type() + " [" + building.id() + "]");
        }
        for (var entry : entities.entrySet()) {
            if (!visible.contains(entry.getKey())) entry.getValue().discard();
        }
        entities.keySet().retainAll(visible);
    }

    private void marker(Set<String> visible, String key, Position grid, String block, String label) {
        Vec3d position = position(grid);
        if (!loaded(position)) return;
        visible.add(key);
        Entity entity = entities.get(key);
        if (entity == null || entity.isRemoved()) {
            var display = new ProjectionBlock(world);
            NbtCompound nbt = new NbtCompound();
            NbtCompound blockState = new NbtCompound();
            blockState.putString("Name", block);
            nbt.put("block_state", blockState);
            display.readNbt(nbt);
            display.setPosition(position.x - 0.5, position.y - 0.25, position.z - 0.5);
            display.setCustomNameVisible(true);
            display.setInvulnerable(true);
            if (!world.spawnEntity(display)) return;
            entity = display;
            entities.put(key, display);
        }
        entity.setCustomName(Text.literal(label));
    }

    private Vec3d position(Position position) {
        return origin.add(position.x() + 0.5, 0, position.z() + 0.5);
    }

    private boolean loaded(Vec3d position) {
        return world.isChunkLoaded(BlockPos.ofFloored(position));
    }

    @Override
    public void close() {
        entities.values().forEach(Entity::discard);
        entities.clear();
    }

    private static final class ProjectionVillager extends VillagerEntity {
        private ProjectionVillager(ServerWorld world) { super(EntityType.VILLAGER, world); }
        @Override public boolean shouldSave() { return false; }
        @Override public boolean isPushable() { return false; }
        @Override public boolean canUsePortals(boolean allowVehicles) { return false; }
        @Override public boolean canAvoidTraps() { return true; }
        @Override public void onStruckByLightning(ServerWorld world, LightningEntity lightning) { }
        @Override public ActionResult interactMob(PlayerEntity player, Hand hand) { return ActionResult.PASS; }
    }

    private static final class ProjectionBlock extends DisplayEntity.BlockDisplayEntity {
        private ProjectionBlock(ServerWorld world) { super(EntityType.BLOCK_DISPLAY, world); }
        @Override public boolean shouldSave() { return false; }
        @Override public boolean canUsePortals(boolean allowVehicles) { return false; }
    }
}
