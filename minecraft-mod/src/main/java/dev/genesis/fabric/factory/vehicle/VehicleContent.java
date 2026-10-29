package dev.genesis.fabric.factory.vehicle;

import net.minecraft.entity.EntityType;
import net.minecraft.entity.EntityDimensions;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricEntityTypeBuilder;
import net.minecraft.entity.SpawnGroup;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.util.Identifier;

/** Own entity type and own movement; no renamed boat, animal, or invisible carrier. */
public final class VehicleContent {
    public static final EntityType<GroundVehicleEntity> VEHICLE = FabricEntityTypeBuilder
            .<GroundVehicleEntity>create(SpawnGroup.MISC, GroundVehicleEntity::new).dimensions(EntityDimensions.fixed(1.4f, 1.0f))
            .trackRangeBlocks(64).trackedUpdateRate(3).build();
    private static boolean registered;
    private VehicleContent() { }
    public static void register() {
        if (registered) return;
        Registry.register(Registries.ENTITY_TYPE, Identifier.of("genesis", "utility_vehicle"), VEHICLE); registered = true;
    }
}
