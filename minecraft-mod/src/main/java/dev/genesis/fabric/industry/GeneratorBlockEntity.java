package dev.genesis.fabric.industry;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.util.math.BlockPos;

import java.util.UUID;

/** A replacement generator must never inherit the energy journaled for an older placement. */
public final class GeneratorBlockEntity extends BlockEntity {
    private static final String IDENTITY_KEY = "GenesisGeneratorIdentity";
    private UUID identity = UUID.randomUUID();

    public GeneratorBlockEntity(BlockPos pos, BlockState state) {
        super(IndustryContent.GENERATOR_BLOCK_ENTITY, pos, state);
    }

    public UUID identity() {
        return identity;
    }

    @Override
    protected void writeNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        super.writeNbt(nbt, registries);
        nbt.putUuid(IDENTITY_KEY, identity);
    }

    @Override
    protected void readNbt(NbtCompound nbt, RegistryWrapper.WrapperLookup registries) {
        super.readNbt(nbt, registries);
        identity = nbt.containsUuid(IDENTITY_KEY) ? nbt.getUuid(IDENTITY_KEY) : UUID.randomUUID();
    }
}
