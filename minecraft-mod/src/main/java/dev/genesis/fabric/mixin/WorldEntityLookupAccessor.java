package dev.genesis.fabric.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.world.World;
import net.minecraft.world.entity.EntityLookup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Uses vanilla's spatial lookup with an abortable callback instead of building an unbounded entity list. */
@Mixin(World.class)
public interface WorldEntityLookupAccessor {
    @Invoker("getEntityLookup") EntityLookup<Entity> genesis$getEntityLookup();
}
