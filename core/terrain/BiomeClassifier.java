package core.terrain;

import static core.terrain.BiomeId.*;

/**
 * NOT USED BY THE MOD ANY MORE. In game, biomes come from the vanilla climate
 * table, looked up with the values of {@link WorldModel#climate} (tune biomes
 * there). This class only colours the PNGs of TerrainDemo and may disagree
 * with the game in detail. LAPSE is still shared with WorldModel.
 *
 * Chooses a biome from physical quantities. No noise in here: the inputs are
 * smooth fields, so the output forms large zones whose borders follow
 * coastlines, altitude lines and climate gradients.
 *
 * WHY BIOMES COME OUT LARGE AND COHERENT
 *  - temperature and humidity vary over thousands of blocks (ClimateModel);
 *  - altitude zones follow the eroded terrain, so a mountain range is one
 *    connected band of slopes/peaks biomes, not confetti;
 *  - the "variant" input is constant over irregular patches about 900 blocks
 *    across (WorldModel picks it with cellular noise). It selects between
 *    biomes that fit the same climate (forest / birch forest / flower forest),
 *    so each of those is patch-sized too.
 *
 * To retune, edit the thresholds below; to add modded biomes, add enum
 * constants and branches (or remap ids in the mod's biome source JSON).
 *
 * All inputs are in y-scale-independent units.
 */
public final class BiomeClassifier {
    private BiomeClassifier() {}

    // Temperature zone limits (sea-level temperature minus altitude cooling).
    static final double T_FROZEN = -0.45, T_COLD = -0.15, T_WARM = 0.25, T_HOT = 0.55;
    // Humidity zone limits.
    static final double H_ARID = 0.25, H_DRY = 0.42, H_WET = 0.60, H_SOAKED = 0.78;
    /** Temperature drop per base block of altitude: 150 blocks up is one full zone and a half colder. */
    public static final double LAPSE = 1.0 / 190.0;

    /**
     * @param seaTemp  sea-level temperature, about -1..1
     * @param humidity 0..1
     * @param elev     surface elevation above sea level in BASE blocks (negative = sea floor)
     * @param relief   height difference between neighbouring nodes in BASE blocks (ruggedness)
     * @param cont     continentalness (0 at the coast, about 1 deep inland)
     * @param water    true if the column is river or lake water
     * @param variant  any hash, constant over a large patch
     */
    public static BiomeId surface(double seaTemp, double humidity, double elev, double relief, double cont,
                                  boolean water, long variant) {
        int v = (int) ((variant >>> 8) & 0x7FFFFFFF);
        double t = seaTemp - LAPSE * Math.max(0, elev);

        // ---- sea ----------------------------------------------------------------
        if (elev < 0 && !water) {
            boolean deep = elev < -28;
            if (seaTemp < T_FROZEN) return deep ? DEEP_FROZEN_OCEAN : FROZEN_OCEAN;
            if (seaTemp < T_COLD) return deep ? DEEP_COLD_OCEAN : COLD_OCEAN;
            if (seaTemp < 0.30) return deep ? DEEP_OCEAN : OCEAN;
            if (seaTemp < 0.60) return deep ? DEEP_LUKEWARM_OCEAN : LUKEWARM_OCEAN;
            return deep ? DEEP_LUKEWARM_OCEAN : WARM_OCEAN;
        }
        if (water) return t < T_FROZEN ? FROZEN_RIVER : RIVER;

        // ---- coast --------------------------------------------------------------
        if (elev < 2.5 && cont < 0.05) {
            if (relief > 6) return STONY_SHORE;
            if (t < T_FROZEN) return SNOWY_BEACH;
            if (t > T_HOT - 0.1 && humidity > H_WET) return MANGROVE_SWAMP;
            return BEACH;
        }

        // ---- high mountains -----------------------------------------------------
        if (elev > 150) {
            if (seaTemp > 0.45) return STONY_PEAKS;
            return relief > 7 ? JAGGED_PEAKS : FROZEN_PEAKS;
        }
        if (elev > 105) {
            if (seaTemp > 0.55) return humidity < H_DRY ? (relief > 5 ? ERODED_BADLANDS : WOODED_BADLANDS) : SAVANNA_PLATEAU;
            if (relief > 5) return seaTemp > 0.3 ? STONY_PEAKS : SNOWY_SLOPES;
            if (t < T_FROZEN) return humidity > 0.5 ? GROVE : SNOWY_SLOPES;
            return v % 5 == 0 ? CHERRY_GROVE : MEADOW;
        }
        if (elev > 62 && relief > 4.5) {
            if (seaTemp > T_HOT) return humidity < H_DRY ? ERODED_BADLANDS : WINDSWEPT_SAVANNA;
            if (v % 4 == 0) return WINDSWEPT_GRAVELLY_HILLS;
            return humidity > 0.5 ? WINDSWEPT_FOREST : WINDSWEPT_HILLS;
        }

        // ---- lowlands and hills: temperature x humidity -------------------------
        boolean flatLow = elev < 9 && relief < 1.2;
        if (t < T_FROZEN) {
            if (humidity < H_DRY) return v % 6 == 0 ? ICE_SPIKES : SNOWY_PLAINS;
            if (humidity < H_WET) return v % 2 == 0 ? SNOWY_PLAINS : SNOWY_TAIGA;
            return SNOWY_TAIGA;
        }
        if (t < T_COLD) {
            if (humidity < H_DRY) return PLAINS;
            if (humidity < H_WET) return TAIGA;
            return v % 2 == 0 ? OLD_GROWTH_PINE_TAIGA : OLD_GROWTH_SPRUCE_TAIGA;
        }
        if (t < T_WARM) {
            if (humidity > H_SOAKED - 0.08 && flatLow) return SWAMP;
            if (humidity < H_ARID) return PLAINS;
            if (humidity < H_DRY) return v % 6 == 0 ? SUNFLOWER_PLAINS : PLAINS;
            if (humidity < H_WET) {
                int m = v % 7;
                return m == 0 ? FLOWER_FOREST : m <= 2 ? BIRCH_FOREST : FOREST;
            }
            int m = v % 8;
            return m == 0 ? PALE_GARDEN : m <= 2 ? OLD_GROWTH_BIRCH_FOREST : DARK_FOREST;
        }
        if (t < T_HOT) {
            if (humidity > H_SOAKED - 0.08 && flatLow) return v % 2 == 0 ? SWAMP : MANGROVE_SWAMP;
            if (humidity < H_DRY) return elev > 70 && relief < 2 ? SAVANNA_PLATEAU : SAVANNA;
            if (humidity < H_WET) return v % 3 == 0 ? SPARSE_JUNGLE : FOREST;
            return v % 5 == 0 ? BAMBOO_JUNGLE : JUNGLE;
        }
        // hot
        if (humidity < H_ARID) {
            if (elev > 55) return relief > 3 ? ERODED_BADLANDS : WOODED_BADLANDS;
            return v % 3 == 0 ? BADLANDS : DESERT;
        }
        if (humidity < H_DRY) return v % 4 == 0 ? BADLANDS : DESERT;
        if (humidity < H_WET) return elev > 70 && relief < 2 ? SAVANNA_PLATEAU : SAVANNA;
        if (humidity > H_SOAKED && flatLow) return MANGROVE_SWAMP;
        return v % 5 == 0 ? BAMBOO_JUNGLE : JUNGLE;
    }

    /**
     * Cave biome for a point below the surface, or null to keep the surface biome.
     *
     * @param depthBelowSurface blocks
     * @param depthFraction     0 at the surface, 1 at the bottom of the world
     * @param n1,n2             two independent smooth noises in [-1, 1]
     */
    public static BiomeId cave(double humidity, double elev, double cont, double depthBelowSurface,
                               double depthFraction, double n1, double n2) {
        if (depthBelowSurface < 24) return null;
        // Deep dark: far down under high ground, as in vanilla.
        if (elev > 80 && depthFraction > 0.62 && n2 > -0.15) return DEEP_DARK;
        if (humidity > 0.58 && n1 > 0.25) return LUSH_CAVES;
        if (cont > 0.35 && n1 < -0.42) return DRIPSTONE_CAVES;
        return null;
    }
}
