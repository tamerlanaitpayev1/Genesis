package dev.genesis.core.biology;

import java.util.Objects;

/**
 * Display colours derived from an {@link AppearanceGenome} for skins and portraits. Colours are
 * continuous gradients (not discrete categories) and purely visual: identity, relationships and
 * abilities never depend on them. Hair/eye pigments do not describe any resident's ethnicity.
 */
public record VisualAppearance(int skinRgb, int hairRgb, int eyeRgb, AppearanceGenome.HairTexture hairTexture) {
    private static final int SKIN_LIGHT = 0xFFE0CD, SKIN_DARK = 0x543426;
    private static final int HAIR_LIGHT = 0xE6C88C, HAIR_DARK = 0x19140F;
    private static final int EYE_LIGHT = 0x78AAD2, EYE_DARK = 0x3C2314;

    public VisualAppearance {
        Objects.requireNonNull(hairTexture, "hairTexture");
        if ((skinRgb | hairRgb | eyeRgb) >>> 24 != 0) throw new IllegalArgumentException("Colours are 24-bit RGB");
    }

    public static VisualAppearance of(AppearanceGenome genome) {
        Objects.requireNonNull(genome, "genome");
        return new VisualAppearance(mix(SKIN_LIGHT, SKIN_DARK, genome.skinPigmentation()),
                mix(HAIR_LIGHT, HAIR_DARK, genome.hairPigmentation()),
                mix(EYE_LIGHT, EYE_DARK, genome.eyePigmentation()), genome.hairTexture());
    }

    private static int mix(int light, int dark, double t) {
        int result = 0;
        for (int shift = 16; shift >= 0; shift -= 8) {
            int a = (light >> shift) & 0xFF, b = (dark >> shift) & 0xFF;
            result |= (int) Math.round(a + (b - a) * t) << shift;
        }
        return result;
    }
}
