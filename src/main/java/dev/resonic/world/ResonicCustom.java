package dev.resonic.world;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import core.terrain.WorldSettings;

/**
 * The settings of the Customize screen. They are stored inside the chunk
 * generator ("resonic" field), so they are saved in level.dat with the world.
 * When present they override the same values of resonic.json (see WorldModels).
 *
 * HEIGHT. yScale is the terrain's height scale and can be any number. The
 * world's build limits cannot: they belong to the dimension type, which must
 * be one of the generated tiers (tools/gen_data.ps1). The screen therefore
 * also switches the overworld to the smallest tier that fits yScale; see
 * {@link #tierFor}. yScale 0 means "automatic": fill whatever tier the world has.
 */
public record ResonicCustom(double xzScale, String landType, int landSizeBlocks, double yScale, java.util.Optional<Options> options, int centerX, int centerZ) {
    public static final String CONTINENTS = "continents", ISLAND = "island", ARCHIPELAGO = "archipelago";
    /** Continents from tectonic plates, with mountain belts, rifts and volcanoes (core.terrain.Plates; experimental). */
    public static final String PLATES = "plates";
    public static final ResonicCustom DEFAULT = new ResonicCustom(1.0, PLATES, 2400, 0.0);   // plates by default since 2026-12-03 (the user)

    public ResonicCustom(double xzScale, String landType, int landSizeBlocks, double yScale) {
        this(xzScale, landType, landSizeBlocks, yScale, java.util.Optional.empty(), 0, 0);
    }

    public ResonicCustom withOptions(Options o) {
        return new ResonicCustom(xzScale, landType, landSizeBlocks, yScale, java.util.Optional.ofNullable(o), centerX, centerZ);
    }

    /** The same with a new centre (WorldSettings.centerX: the block of the uncentred world that becomes 0, 0). */
    public ResonicCustom withCenter(int x, int z) {
        return new ResonicCustom(xzScale, landType, landSizeBlocks, yScale, options, x, z);
    }

    /**
     * The More Options screen (ResonicCustomizeScreen.OptionsScreen): the rest
     * of resonic.json's settings (the user, 2026-11-22: "more world options ...
     * those that already exist in the resonic file"), plus the random origin.
     * Absent (a world made without opening that screen) the world takes them
     * from resonic.json, as before. Field names as in the file.
     */
    public record Options(double mountainHeight, double oceanDepth, double detail,
                          double latitudeStrength, double latitudePeriodBlocks, double temperatureOffset, double humidityOffset,
                          double biomeBlendBlocks, double cliffShare, double cliffHeightBlocks,
                          double lakeFrequency, double minCatchmentBlocks2, double widthCoeff, double widthExp, boolean randomOrigin) {
        public static final Codec<Options> CODEC = RecordCodecBuilder.create(i -> i.group(
            Codec.DOUBLE.fieldOf("mountain_height").forGetter(Options::mountainHeight),
            Codec.DOUBLE.fieldOf("ocean_depth").forGetter(Options::oceanDepth),
            Codec.DOUBLE.fieldOf("detail").forGetter(Options::detail),
            Codec.DOUBLE.fieldOf("latitude_strength").forGetter(Options::latitudeStrength),
            Codec.DOUBLE.fieldOf("latitude_period_blocks").forGetter(Options::latitudePeriodBlocks),
            Codec.DOUBLE.fieldOf("temperature_offset").forGetter(Options::temperatureOffset),
            Codec.DOUBLE.fieldOf("humidity_offset").forGetter(Options::humidityOffset),
            Codec.DOUBLE.fieldOf("biome_blend_blocks").forGetter(Options::biomeBlendBlocks),
            Codec.DOUBLE.fieldOf("cliff_share").forGetter(Options::cliffShare),
            Codec.DOUBLE.fieldOf("cliff_height_blocks").forGetter(Options::cliffHeightBlocks),
            Codec.DOUBLE.fieldOf("lake_frequency").forGetter(Options::lakeFrequency),
            Codec.DOUBLE.fieldOf("min_catchment_blocks2").forGetter(Options::minCatchmentBlocks2),
            Codec.DOUBLE.fieldOf("width_coeff").forGetter(Options::widthCoeff),
            Codec.DOUBLE.fieldOf("width_exp").forGetter(Options::widthExp),
            Codec.BOOL.fieldOf("random_origin").forGetter(Options::randomOrigin)
        ).apply(i, Options::new));

        /** The values of a config file (random origin: on unless the file turns it off, as for a new world). */
        public static Options of(dev.resonic.config.ResonicConfig c) {
            var cl = c.climate;
            double cs = c.coast != null ? c.coast.cliff_share : 0.2, ch = c.coast != null ? c.coast.cliff_height_blocks : 24.0;
            return new Options(c.terrain.mountain_height, c.terrain.ocean_depth, c.terrain.detail,
                cl.latitude_strength, cl.latitude_period_blocks, cl.temperature_offset, cl.humidity_offset, cl.biome_blend_blocks,
                cs, ch, c.rivers.lake_frequency, c.rivers.min_catchment_blocks2, c.rivers.width_coeff, c.rivers.width_exp,
                !Boolean.FALSE.equals(c.random_origin));
        }

        /** Writes these values into config c (the world's copy). */
        public void applyTo(dev.resonic.config.ResonicConfig c) {
            c.terrain.mountain_height = mountainHeight;
            c.terrain.ocean_depth = oceanDepth;
            c.terrain.detail = detail;
            c.climate.latitude_strength = latitudeStrength;
            c.climate.latitude_period_blocks = latitudePeriodBlocks;
            c.climate.temperature_offset = temperatureOffset;
            c.climate.humidity_offset = humidityOffset;
            c.climate.biome_blend_blocks = biomeBlendBlocks;
            if (c.coast == null) c.coast = new dev.resonic.config.ResonicConfig.Coast();
            c.coast.cliff_share = cliffShare;
            c.coast.cliff_height_blocks = cliffHeightBlocks;
            c.rivers.lake_frequency = lakeFrequency;
            c.rivers.min_catchment_blocks2 = minCatchmentBlocks2;
            c.rivers.width_coeff = widthCoeff;
            c.rivers.width_exp = widthExp;
            c.random_origin = randomOrigin;
        }
    }

    /** Height tiers that exist as data files. Keep in sync with $tiers in tools/gen_data.ps1. */
    public static final double[] TIERS = {1, 1.5, 2, 2.5, 3, 3.5, 4};
    public static final double MIN_Y_SCALE = 0.5, MAX_Y_SCALE = 4.0;

    public static final Codec<ResonicCustom> CODEC = RecordCodecBuilder.create(i -> i.group(
        Codec.DOUBLE.fieldOf("xz_scale").forGetter(ResonicCustom::xzScale),
        Codec.STRING.fieldOf("land_type").forGetter(ResonicCustom::landType),
        Codec.INT.fieldOf("land_size_blocks").forGetter(ResonicCustom::landSizeBlocks),
        // Optional: worlds saved before this field existed still load.
        Codec.DOUBLE.optionalFieldOf("y_scale", 0.0).forGetter(ResonicCustom::yScale),
        Options.CODEC.optionalFieldOf("options").forGetter(ResonicCustom::options),
        // New centre (More Options); worlds saved before it existed: 0, 0.
        Codec.INT.optionalFieldOf("center_x", 0).forGetter(ResonicCustom::centerX),
        Codec.INT.optionalFieldOf("center_z", 0).forGetter(ResonicCustom::centerZ)
    ).apply(i, ResonicCustom::new));

    /** True for the plate-tectonics land type (WorldSettings.plateContinents). */
    public static boolean isPlates(String name) {
        return PLATES.equalsIgnoreCase(name);
    }

    /** Config text to WorldSettings.LAND_*; unknown text means continents (plates are continents too). */
    public static int landTypeId(String name) {
        if (ISLAND.equalsIgnoreCase(name)) return WorldSettings.LAND_ISLAND;
        if (ARCHIPELAGO.equalsIgnoreCase(name)) return WorldSettings.LAND_ARCHIPELAGO;
        return WorldSettings.LAND_CONTINENTS;
    }

    /**
     * The smallest tier whose world is tall enough for the given height scale,
     * with half a tier of headroom (1.0 -> the y 464 tier): a tier's own scale
     * filled it to the top and the tallest peaks were cut (the user,
     * 2026-11-26, seed 1621425406042231763 at 1000 -900, cut at y 254).
     */
    public static double tierFor(double yScale) {
        yScale += dev.resonic.config.ResonicConfig.HEADROOM;
        for (double t : TIERS) if (t >= yScale - 1e-9) return t;
        return TIERS[TIERS.length - 1];
    }

    /** Preset / dimension type suffix of a tier: 1 -> "y1", 2.5 -> "y2_5". */
    public static String tierName(double tier) {
        return tier == Math.floor(tier) ? "y" + (int) tier : "y" + String.valueOf(tier).replace('.', '_');
    }

    /** Lowest and highest+1 block y of a tier. Same formulas as tools/gen_data.ps1: the bottom is -64 for every tier. */
    public static int tierMinY(double tier) {
        return -64;
    }

    public static int tierMaxY(double tier) {
        return (int) Math.ceil((63 + 257 * tier) / 16.0) * 16;
    }
}
