package dev.genesis.fabric.live;

import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.village.VillagerType;

/** Stable individual clothing and age using vanilla tracked data, assets and entity packets. */
public final class LiveResidentAppearance {
    private static final VillagerType[] CLOTHING = {VillagerType.PLAINS, VillagerType.TAIGA,
            VillagerType.DESERT, VillagerType.SAVANNA, VillagerType.SNOW, VillagerType.SWAMP, VillagerType.JUNGLE};
    private static final int[] COLORS = {0xE6BE72, 0x82CE9B, 0x86B9E7, 0xE59AB5, 0xC3A2EC,
            0xE8A978, 0x83CDCD, 0xCAD68A, 0xB2BDEA, 0xE5C5A0, 0xE3A6D5, 0xA3C7B1};

    private LiveResidentAppearance() { }

    /** Appearance carries no profession, ancestry, skill, health or other gameplay advantage. */
    public static void apply(VillagerEntity entity, String residentId, boolean child) {
        VillagerType clothing = CLOTHING[Math.floorMod(index(residentId), CLOTHING.length)];
        if (entity.getVillagerData().getType() != clothing)
            entity.setVillagerData(entity.getVillagerData().withType(clothing));
        // The colony owns biological age. Do not let the vanilla breeding timer grow a child early.
        if (entity.isBaby() != child || child && entity.getBreedingAge() > -1200)
            entity.setBreedingAge(child ? -24000 : 0);
    }

    public static int color(String residentId) { return COLORS[Math.floorMod(index(residentId), COLORS.length)]; }

    private static int index(String id) {
        if (id == null) return 0;
        try { return Integer.parseInt(id.substring("resident-".length())) - 1; }
        catch (RuntimeException ignored) { return id.hashCode(); }
    }
}
