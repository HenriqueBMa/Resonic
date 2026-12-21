package dev.resonic.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import core.terrain.WorldSettings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * JSON config. Global defaults live in config/resonic.json; the first time a
 * world starts they are copied to &lt;world&gt;/resonic.json and from then on only
 * the world copy is read, so editing the global file never changes an
 * existing world.
 */
public final class ResonicConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public double xz_scale = 1.0;
    /** "auto" (derive from the dimension height) or a number. */
    public JsonElement y_scale = GSON.toJsonTree("auto");
    public int region_cells = 512;
    /**
     * "plates" (continents from tectonic plates; the default since 2026-12-03, the user),
     * "continents", "island" (one big island per region) or "archipelago". Every world
     * file has it written, so worlds made before keep their land type.
     */
    public String land_type = "plates";
    /** Rough land diameter in blocks for "island" and "archipelago". */
    public int land_size_blocks = 2400;
    /**
     * Continents only: world (0, 0) on a random inland spot of the continent
     * instead of its middle (WorldSettings.randomOrigin). Null (a file without
     * it) means off, so worlds made before it existed keep their land where
     * it was; WorldModels turns it on for newly created worlds.
     */
    public Boolean random_origin = null;
    /**
     * New centre (WorldSettings.centerX): the block x, z of the world this seed and
     * these settings make without it that becomes 0, 0. Set from More Options or
     * here; /resonic centre tells the values for where you stand. Null = 0, 0 as
     * usual. In the global resonic.json it applies to every new world.
     */
    public Integer center_x = null, center_z = null;    /**
     * With y_scale "auto": true = the terrain scale is the height tier less
     * HEADROOM (the user, 2026-11-26: mountains were cut at the top of a
     * y 320 world; the default world type is now y 464 with today's 1.0
     * terrain, "I dont want them to be made higher and steeper"). Null (worlds
     * made before) = the tier's own scale, as then. Set for new worlds.
     */
    public Boolean auto_headroom = null;
    public static final double HEADROOM = 0.5;
    /**
     * Deep oceans reaching deepslate (WorldSettings.deepOceans; the user,
     * 2026-11-26). Null (worlds made before) = the old depth, so new chunks
     * still meet old ones; set true for new worlds by WorldModels.
     */
    public Boolean deep_oceans = null;
    /** Fewer, smaller plateaus (WorldSettings.smallPlateaus; the user, 2026-11-26). Null (worlds made before) = as then; true for new worlds. */
    public Boolean small_plateaus = null;
    /** Half the plateaus (WorldSettings.fewerPlateaus; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean fewer_plateaus = null;
    /** Bigger deserts and eroded badlands, no small pale gardens (WorldSettings.biomesV2). Null (worlds made before) = as then; true for new worlds. */
    public Boolean biomes_v2 = null;
    /** Caves open the surface only through small mouths (WorldSettings.smallCaveMouths; the user, 2026-11-27). Null (worlds made before) = as then; true for new worlds. */
    public Boolean small_cave_mouths = null;
    /** Villages move off steep ground to flat ground nearby (WorldSettings.flatVillages; the user, 2026-11-27). Null (worlds made before) = as then; true for new worlds. */
    public Boolean flat_villages = null;
    /** Tide deltas split their river once, no detached delta islands (WorldSettings.deltasV2; the user, 2026-11-27). Null (worlds made before) = as then; true for new worlds. */
    public Boolean deltas_v2 = null;
    /** River drops of 5 blocks or less become slopes (WorldSettings.gentleFalls; the user, 2026-11-27). Null (worlds made before) = as then; true for new worlds. */
    public Boolean gentle_falls = null;
    /** Arched bridges where village streets cross rivers, no path within 3 blocks of the water (WorldSettings.villageBridges; the user, 2026-11-27). Null (worlds made before) = as then; true for new worlds. */
    public Boolean village_bridges = null;
    /** Villages grow 10 steps deep and 90 blocks out (WorldSettings.bigVillages; the user, 2026-11-27). Null (worlds made before) = vanilla's 6 and 80; true for new worlds. */
    public Boolean big_villages = null;
    /** No hillside dirt and grass inside village houses (WorldSettings.villageInteriors; the user, 2026-11-27). Null (worlds made before) = as then; true for new worlds. */
    public Boolean village_interiors = null;
    /** Snow thins towards warmer biomes (WorldSettings.snowTaper; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean snow_taper = null;
    /** Village bridges in the new style (WorldSettings.newBridges; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean new_bridges = null;
    /** Villages with no home are not placed (WorldSettings.noEmptyVillages; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean no_empty_villages = null;
    /** No powder snow on top of the ground: a snow block over it (WorldSettings.solidPowderSnow; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean solid_powder_snow = null;
    /** The hill round village buildings cut half way down, not a wall (WorldSettings.softHouseCuts; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean soft_house_cuts = null;
    /** Bridge paths end within 10 blocks past the bank (WorldSettings.shortBridgePaths; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean short_bridge_paths = null;
    /** No beach strips out at sea, only by real shores (WorldSettings.realShoreBeaches; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean real_shore_beaches = null;
    /** No village streets up slopes of 2 blocks per block or more (WorldSettings.noSteepStreets; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean no_steep_streets = null;
    /** Taiga villages in old-growth taiga too (WorldSettings.oldGrowthTaigaVillages; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean old_growth_taiga_villages = null;
    /** Half the patches inside village paths filled with path (WorldSettings.fewerPathPatches; the user, 2026-11-28). Null (worlds made before) = as then; true for new worlds. */
    public Boolean fewer_path_patches = null;
    /** Bare rock instead of snow and ice on very steep slopes (WorldSettings.rockySteepSlopes; the user, 2026-11-30). Null (worlds made before) = as then; true for new worlds. */
    public Boolean rocky_steep_slopes = null;
    /** Plate worlds: mushroom islands out at sea (WorldSettings.plateMushroomIslands; the user, 2026-12-04). Null (worlds made before) = none; true for new worlds. */
    public Boolean plate_mushroom_islands = null;
    /** Plate worlds: small seas enclosed by land are freshwater lakes (WorldSettings.inlandSeaLakes; the user, 2026-12-04). Null (worlds made before) = as then; true for new worlds. */
    public Boolean inland_sea_lakes = null;
    public Terrain terrain = new Terrain();
    public Climate climate = new Climate();
    public Rivers rivers = new Rivers();
    public Coast coast = new Coast();

    public static final class Terrain {
        public double mountain_height = 1.0, ocean_depth = 1.0, detail = 1.0;
        /** Glacial valleys: the ice age's glaciers ground cold mountain valleys into wide U shapes, with hanging side valleys and cirque lakes. */
        public boolean glacial_valleys = true;
        /** Today's glaciers: ice on the coldest, highest mountains, with moraines where it ends and rivers coming out from under it. */
        public boolean glaciers = true;
    }

    /** Cliff coasts (core.terrain.Coast). Files without this section get the defaults. */
    public static final class Coast {
        /** Share of the coastline that is cliff (0 .. 1); the rest are beaches. The land behind a cliff coast stands high too. */
        public double cliff_share = 0.2;
        /** Typical cliff height in blocks at y scale 1 (taller worlds multiply it); each stretch 0.65 .. 1.35 of it. 0 .. 80. */
        public double cliff_height_blocks = 24.0;
    }

    public static final class Climate {
        public double latitude_strength = 0.5, latitude_period_blocks = 24000, temperature_offset = 0.0, humidity_offset = 0.0;
        /** Largest biome blend distance, blocks (0 .. 50): biomes reach into each other in blobs at their borders, by region from 0 up to this. */
        public double biome_blend_blocks = 35.0;
        /** Climate zones: now and then a group of neighbouring landmasses shares one extreme climate (a big desert, a big frozen land). */
        public boolean climate_zones = true;
        /** Biome palettes: each stretch of land shows only a few biomes of each kind (forests, deserts, peaks ...), different from place to place. */
        public boolean biome_palettes = true;
        /** About how far across (blocks, 500 .. 20000) the stretches of land of each palette are. */
        public double biome_palette_size_blocks = 2000.0;
    }

    /**
     * River settings. There is no max_width any more (rivers have no size
     * cap); files that still have it load fine, the value is ignored.
     */
    public static final class Rivers {
        public double min_catchment_blocks2 = 33000, width_coeff = 2.2, width_exp = 0.42, lake_frequency = 1.0;
    }

    public static ResonicConfig load(Path file) throws IOException {
        ResonicConfig c = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), ResonicConfig.class);
        return c == null ? new ResonicConfig() : c;
    }

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, GSON.toJson(this), StandardCharsets.UTF_8);
    }

    /** Loads the file, creating it with defaults if missing. Falls back to defaults on any error. */
    public static ResonicConfig loadOrCreate(Path file) {
        try {
            if (Files.exists(file)) return load(file);
            ResonicConfig c = new ResonicConfig();
            c.save(file);
            return c;
        } catch (Exception e) {
            dev.resonic.Resonic.LOGGER.error("Could not read {}, using defaults", file, e);
            return new ResonicConfig();
        }
    }

    /** Builds frozen generator settings for a dimension with the given vertical limits. */
    public WorldSettings toSettings(int minY, int height) {
        WorldSettings s = new WorldSettings();
        s.minY = minY;
        s.maxY = minY + height;
        s.seaLevel = 63;
        s.xzScale = xz_scale;
        s.regionCells = region_cells;
        s.landType = dev.resonic.world.ResonicCustom.landTypeId(land_type);
        s.landSizeBlocks = Math.max(600, land_size_blocks);
        s.randomOrigin = Boolean.TRUE.equals(random_origin);
        s.centerX = center_x == null ? 0 : center_x;
        s.centerZ = center_z == null ? 0 : center_z;
        s.plateContinents = dev.resonic.world.ResonicCustom.isPlates(land_type);
        s.deepOceans = Boolean.TRUE.equals(deep_oceans);
        s.smallPlateaus = Boolean.TRUE.equals(small_plateaus);
        s.fewerPlateaus = Boolean.TRUE.equals(fewer_plateaus);
        s.biomesV2 = Boolean.TRUE.equals(biomes_v2);
        s.smallCaveMouths = Boolean.TRUE.equals(small_cave_mouths);
        s.flatVillages = Boolean.TRUE.equals(flat_villages);
        s.deltasV2 = Boolean.TRUE.equals(deltas_v2);
        s.gentleFalls = Boolean.TRUE.equals(gentle_falls);
        s.villageBridges = Boolean.TRUE.equals(village_bridges);
        s.bigVillages = Boolean.TRUE.equals(big_villages);
        s.villageInteriors = Boolean.TRUE.equals(village_interiors);
        s.snowTaper = Boolean.TRUE.equals(snow_taper);
        s.newBridges = Boolean.TRUE.equals(new_bridges);
        s.noEmptyVillages = Boolean.TRUE.equals(no_empty_villages);
        s.solidPowderSnow = Boolean.TRUE.equals(solid_powder_snow);
        s.softHouseCuts = Boolean.TRUE.equals(soft_house_cuts);
        s.shortBridgePaths = Boolean.TRUE.equals(short_bridge_paths);
        s.realShoreBeaches = Boolean.TRUE.equals(real_shore_beaches);
        s.noSteepStreets = Boolean.TRUE.equals(no_steep_streets);
        s.oldGrowthTaigaVillages = Boolean.TRUE.equals(old_growth_taiga_villages);
        s.fewerPathPatches = Boolean.TRUE.equals(fewer_path_patches);
        s.rockySteepSlopes = Boolean.TRUE.equals(rocky_steep_slopes);
        s.plateMushroomIslands = Boolean.TRUE.equals(plate_mushroom_islands);
        s.inlandSeaLakes = Boolean.TRUE.equals(inland_sea_lakes);
        boolean auto = y_scale == null || !y_scale.isJsonPrimitive() || !y_scale.getAsJsonPrimitive().isNumber();
        s.yScale = auto ? WorldSettings.autoYScale(s.maxY, s.seaLevel) : Math.max(0.25, y_scale.getAsDouble());
        if (auto && Boolean.TRUE.equals(auto_headroom)) s.yScale = Math.max(1.0, s.yScale - HEADROOM);
        s.mountainHeight = terrain.mountain_height;
        s.oceanDepth = terrain.ocean_depth;
        s.detail = terrain.detail;
        s.glacialValleys = terrain.glacial_valleys;
        s.glaciers = terrain.glaciers;
        s.latitudeStrength = climate.latitude_strength;
        s.latitudePeriodBlocks = climate.latitude_period_blocks;
        s.temperatureOffset = climate.temperature_offset;
        s.humidityOffset = climate.humidity_offset;
        s.climateZones = climate.climate_zones;
        s.biomeBlend = climate.biome_blend_blocks;
        s.biomePalettes = climate.biome_palettes;
        s.paletteSizeBlocks = climate.biome_palette_size_blocks;
        if (coast != null) {
            s.cliffShare = coast.cliff_share;
            s.cliffHeight = coast.cliff_height_blocks;
        }
        s.lakeFrequency = rivers.lake_frequency;
        s.rivers.minCatchmentBlocks2 = rivers.min_catchment_blocks2;
        s.rivers.widthCoeff = rivers.width_coeff;
        s.rivers.widthExp = rivers.width_exp;
        return s.freeze();
    }
}
