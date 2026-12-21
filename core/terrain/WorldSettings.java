package core.terrain;

import core.rivers.RiverParams;

/**
 * Everything that, together with the seed, defines a world. Mirrors the JSON
 * config (snake_case there). Call {@link #freeze()} once after filling in the
 * fields; after that treat the object as immutable.
 *
 * UNITS. The coarse simulation works in NODE units horizontally and in "base
 * blocks" vertically (the heights a y-scale-1 world would have). xzScale only
 * changes how many blocks a node spans; yScale multiplies heights at the end.
 * So the same seed gives the same map at every scale, just bigger or taller.
 */
public final class WorldSettings {
    /** Horizontal scale. Node spacing is 16 * xzScale blocks. */
    public double xzScale = 1.0;
    /** Vertical scale of terrain relative to vanilla proportions. */
    public double yScale = 1.0;
    /** Nodes per region side. 512 = 8192 blocks at xzScale 1. Larger = bigger continents, slower regions. Min 128. */
    public int regionCells = 512;

    /**
     * What the land of a region looks like.
     *   CONTINENTS   the default mix: continents, twin landmasses, archipelagos;
     *   ISLAND       every region holds one big island about landSizeBlocks across;
     *   ARCHIPELAGO  every region holds a group of islands spread over about landSizeBlocks.
     * The region at the world origin is centred on (0, 0), so with ISLAND or
     * ARCHIPELAGO the land of a small map sits around the origin.
     */
    public static final int LAND_CONTINENTS = 0, LAND_ISLAND = 1, LAND_ARCHIPELAGO = 2;
    public int landType = LAND_CONTINENTS;
    /** Rough diameter of the land in blocks, for ISLAND and ARCHIPELAGO. Ignored for CONTINENTS. */
    public double landSizeBlocks = 2400;

    public double mountainHeight = 1.0;
    public double oceanDepth = 1.0;
    /**
     * Deeper oceans, down to about y 1 at y scale 1 where deepslate begins
     * (RegionLayout.oceanFloorBase). Off for worlds made before it existed,
     * so their new chunks still meet their old ones; on for new worlds
     * (ResonicConfig.deep_oceans).
     */
    public boolean deepOceans = false;
    /** Fewer (90 %) and smaller (70 % radius) plateaus (RegionLayout.plateau). Off for old worlds, on for new ones (ResonicConfig.small_plateaus). */
    public boolean smallPlateaus = false;
    /** Half the plateaus: the land behind cliff coasts is raised in only about 15 % of river basins (Coast.skipBasins). Off for old worlds, on for new ones (ResonicConfig.fewer_plateaus). */
    public boolean fewerPlateaus = false;
    /**
     * Biome sizes of 2026-11-26 (the user): deserts and badlands take the
     * warmer part of the savanna band (WorldModel.TEMP_KNOTS_V2), eroded
     * badlands patches twice as wide (WorldModel climate), and no small pale
     * garden patches (WorldModel.PALE_MARGIN).
     * Off for old worlds, on for new ones (ResonicConfig.biomes_v2).
     */
    public boolean biomesV2 = false;
    /**
     * Caves keep a solid lid under the ground and open the surface only
     * through small mouths, at most about 40 m2 each (CaveMouths; the user,
     * 2026-11-27: "caves ruin terrain too much"). Off for old worlds, on for
     * new ones (ResonicConfig.small_cave_mouths).
     */
    public boolean smallCaveMouths = false;
    /** Villages move off steep ground (dev.resonic.world.VillageSites). Off for old worlds, on for new ones (ResonicConfig.flat_villages). */
    public boolean flatVillages = false;
    /**
     * Deltas of 2026-11-27 (Deltas): a tide delta's river splits once, not at
     * every braid level, and delta land cut off from the coast (offshore
     * islands) is dropped. Off for old worlds, on for new ones (ResonicConfig.deltas_v2).
     */
    public boolean deltasV2 = false;
    /** River drops of 2 .. 5 blocks become slopes of 1-block steps (RiverNetwork.computeSchedules). Off for old worlds, on for new ones (ResonicConfig.gentle_falls). */
    public boolean gentleFalls = false;
    /** Village paths kept 3 blocks from rivers, arched wooden bridges where streets cross them (dev.resonic.world.VillageBridges). Off for old worlds, on for new ones (ResonicConfig.village_bridges). */
    public boolean villageBridges = false;
    /** Villages grow 10 steps from their centre (vanilla 6) and up to 90 blocks out (vanilla 80) (dev.resonic.mixin.JigsawPlacementMixin). Off for old worlds, on for new ones (ResonicConfig.big_villages). */
    public boolean bigVillages = false;
    /** Natural ground inside village buildings is cleared before they are placed (dev.resonic.world.VillageBridges.beforePlace). Off for old worlds, on for new ones (ResonicConfig.village_interiors). */
    public boolean villageInteriors = false;
    /** Snow layers thin out over 8 blocks towards warmer ground (dev.resonic.world.ResonicChunkGenerator.driftSnow). Off for old worlds, on for new ones (ResonicConfig.snow_taper). */
    public boolean snowTaper = false;
    /** Village bridges in the new style: log pillars, lanterns, wood-block beams (dev.resonic.world.BridgeLayout). Off for old worlds, on for new ones (ResonicConfig.new_bridges). */
    public boolean newBridges = false;
    /** Villages with no home are not placed (dev.resonic.world.VillageJigsaw.finish). Off for old worlds, on for new ones (ResonicConfig.no_empty_villages). */
    public boolean noEmptyVillages = false;
    /** Powder snow on top of the ground becomes a snow block (dev.resonic.world.ResonicChunkGenerator.solidPowderSnow). Off for old worlds, on for new ones (ResonicConfig.solid_powder_snow). */
    public boolean solidPowderSnow = false;
    /** The hill round a village building cut half way down to its floor, not left as a wall (dev.resonic.world.VillageBridges.softenCuts). Off for old worlds, on for new ones (ResonicConfig.soft_house_cuts). */
    public boolean softHouseCuts = false;
    /** A new bridge's far path ends within 10 blocks of the bank (dev.resonic.world.VillageJigsaw.attempt). Off for old worlds, on for new ones (ResonicConfig.short_bridge_paths). */
    public boolean shortBridgePaths = false;
    /** The offshore beach only where land is truly near (WorldModel.landWithin), not along steps in the sea floor. Off for old worlds, on for new ones (ResonicConfig.real_shore_beaches). */
    public boolean realShoreBeaches = false;
    /** No village streets on ground climbing 2 blocks or more per block (dev.resonic.world.VillageJigsaw.tooSteepForStreet). Off for old worlds, on for new ones (ResonicConfig.no_steep_streets). */
    public boolean noSteepStreets = false;
    /** Taiga villages spawn in old-growth pine and spruce taiga too (dev.resonic.world.VillageSites.alsoNative). Off for old worlds, on for new ones (ResonicConfig.old_growth_taiga_villages). */
    public boolean oldGrowthTaigaVillages = false;
    /** Half the grass and dirt patches inside village paths become dirt path (dev.resonic.world.VillageBridges.fillPathPatches). Off for old worlds, on for new ones (ResonicConfig.fewer_path_patches). */
    public boolean fewerPathPatches = false;
    /** No snow or ice on slopes of 2.5 blocks per block or steeper: bare rock (dev.resonic.world.ResonicChunkGenerator.bareSteepSlopes). Off for old worlds, on for new ones (ResonicConfig.rocky_steep_slopes). */
    public boolean rockySteepSlopes = false;
    /** Plate worlds: mushroom islands out at sea (RegionLayout.mushroomIslands). Off for old worlds, on for new ones (ResonicConfig.plate_mushroom_islands). */
    public boolean plateMushroomIslands = false;
    /** Plate worlds: seas enclosed by land are land hollows that fill as lakes (PlateWorld.pocketCont). Off for old worlds, on for new ones (ResonicConfig.inland_sea_lakes). */
    public boolean inlandSeaLakes = false;
    /**
     * Continents from tectonic plates (Plates, Continent, PlateWorld;
     * TECTONICS-PLAN.md): land crosses region borders, which are pinned to the
     * continent's macro terrain. Work in progress: not offered to worlds yet.
     */
    public boolean plateContinents = false;
    /** Multiplier for small-scale relief. */
    public double detail = 1.0;

    /**
     * Each region (continent, island or island group) has one temperature
     * theme: 0 = chosen by chance, 1 = by north-south bands (its latitude);
     * see ClimateModel.regionTheme.
     */
    public double latitudeStrength = 0.5;
    /** Blocks (at xzScale 1) from one warm band to the next. Where the origin lies on them depends on the seed. */
    public double latitudePeriodBlocks = 24000;
    /** Climate zones (ClimateModel.zonePush): now and then a group of neighbouring regions shares one extreme climate. */
    public boolean climateZones = true;
    public double temperatureOffset = 0.0;
    public double humidityOffset = 0.0;
    /**
     * Largest biome blend distance (blocks, 0 .. 50): how far biomes reach
     * into each other at their borders, in blobs (WorldModel.climate). It
     * varies by region from 0 (sharp lines) up to this (biomeBlendAt);
     * 0 here = sharp lines everywhere.
     */
    public double biomeBlend = 35.0;   // 50 until the user asked for 35, 2026-12-06

    /**
     * Biome palettes (dev.resonic.world.BiomePalettes): each stretch of land
     * shows only a few biomes of each kind (forests, deserts ...), different
     * from place to place (the user, 2026-12-11).
     */
    public boolean biomePalettes = true;
    /** About how far across (blocks) a biome's stretches of land in the palettes are (500 .. 20000). */
    public double paletteSizeBlocks = 2000.0;

    /** Glacial valleys (Glaciers): the ice age's glaciers ground river valleys into U shapes, with hanging valleys and cirques. */
    public boolean glacialValleys = true;
    /** Today's glaciers on the coldest, highest mountains (GlacierIce): ice in the valleys, moraines where it ends. */
    public boolean glaciers = true;

    /**
     * Share of the coastline that is cliff (0 .. 1); the rest are beaches.
     * Which stretches is decided by a regional noise, nudged towards cliffs
     * on headlands and hard rock and away from them in bays (Coast). 0.35
     * at first; the user: "dont bother making them super prevalent".
     */
    public double cliffShare = 0.2;
    /** Typical height of a cliff coast in BASE blocks (times yScale in the world); each stretch 0.65 .. 1.35 of it. */
    public double cliffHeight = 24.0;

    /**
     * Lakes: 1 = normal, 0 = none. Scales the chance of lakes on rivers and how
     * much water natural hollows away from rivers collect (more = more and
     * fuller lakes there).
     */
    public double lakeFrequency = 1.0;

    /**
     * Random origin (continents only): the grid of regions is moved so that
     * world (0, 0) falls on a random inland spot of the continent of region 0
     * (not on a mushroom island), chosen by the seed: a plateau, a valley, a
     * beach. Without it (0, 0) is always the middle of that region, where the
     * continent's mountains usually are (the user, 2026-11-22: a server with
     * a 2600-block world border "cant visit the whole map, so instead of 0,0
     * always being the center of the island ... let it be almost any part of
     * the continent"). Set by WorldModel: shiftX, shiftZ (blocks, whole nodes).
     */
    public boolean randomOrigin = false;
    public double shiftX = 0, shiftZ = 0;

    /**
     * New centre (the user, 2026-12-04: "after creating a seed and finding a spot I
     * would like to use as the new center, remake the world with that spot as the
     * new 0,0"): the block (x, z), in the world this seed and these settings make
     * without it, that becomes world (0, 0). WorldModel adds it to the origin
     * shift (shiftX, shiftZ), rounded to whole nodes (cellSize blocks), so the
     * spot lands within half a node of (0, 0). Everything the terrain is built
     * from on the node grid (plates, continents, mountains, erosion, rivers,
     * lakes, coasts, volcanoes, climate) moves with it unchanged; detail drawn
     * from world block coordinates (small bumps and crags, some river and coast
     * wiggles, vanilla's caves, ores and trees) comes out differently.
     */
    public double centerX = 0, centerZ = 0;

    /** Dimension limits: lowest block y, and one above the highest block y. */
    public int minY = -64, maxY = 320;
    public int seaLevel = 63;

    public final RiverParams rivers = new RiverParams();

    // ---- derived, set by freeze() ------------------------------------------
    /** Highest allowed terrain, in BASE blocks above sea level. */
    public double heightCapBase;
    /**
     * Deepest terrain may go below the top sea water block (final blocks):
     * down to 24 blocks above the world's bottom, where vanilla's bottom slide
     * begins (y -40 with the bottom at -64). See limitDepth.
     */
    public double depthCap;

    /**
     * The land is this much wetter for the rivers in every world (RiverParams.riverWater; the user,
     * 2026-11-21: 50 %, then 100 %; 2026-12-07: "too many creeks and lakes", rivers "should end up
     * with about 60% of the water": 2.0 x 0.6 = 1.2).
     * RIVER_MOIST_WATER: the value the river moisture was tuned with (RiverParams.moistWater).
     */
    static final double RIVER_WATER = 1.2, RIVER_MOIST_WATER = 2.0;

    public WorldSettings freeze() {
        xzScale = Math.max(0.5, Math.min(8.0, xzScale));
        biomeBlend = Math.max(0, Math.min(50, biomeBlend));
        paletteSizeBlocks = Math.max(500, Math.min(20000, paletteSizeBlocks));
        cliffShare = Math.max(0, Math.min(1, cliffShare));
        cliffHeight = Math.max(0, Math.min(80, cliffHeight));
        regionCells = Math.max(128, regionCells);
        rivers.seaTopY = seaLevel - 1;
        rivers.depressionLakes = Math.max(0, lakeFrequency);
        rivers.minGroundY = minY + 8;
        rivers.maxGroundY = maxY - 2;
        rivers.yScale = yScale;
        rivers.riverWater = RIVER_WATER;
        rivers.moistWater = RIVER_MOIST_WATER;
        rivers.braidCatch = deltasV2;
        rivers.gentleSteps = gentleFalls;
        rivers.lakesOverSea = inlandSeaLakes;
        // Leave 24 blocks above the highest peak for trees and structures.
        double capBlocks = maxY - 1 - 24 - seaLevel;
        heightCapBase = Math.min(233.0, capBlocks / yScale);
        depthCap = Math.max(16.0, (seaLevel - 1) - (minY + 24));
        return this;
    }

    /**
     * Keeps terrain height h (final blocks relative to sea level) above the
     * world's bottom: depths down to 0.7 depthCap are unchanged, deeper ones
     * approach depthCap smoothly. The bottom is -64 at every height scale, so
     * only the oceans of taller worlds (height scale above about 1.4) get that
     * deep; at 1x the deepest sea floor (51 blocks) is untouched.
     */
    public double limitDepth(double h) {
        double d = -h, knee = 0.7 * depthCap;
        if (d <= knee) return h;
        return -(knee + (depthCap - knee) * (1.0 - StrictMath.exp(-(d - knee) / (depthCap - knee))));
    }

    /**
     * y scale that fills a dimension of the given limits (the "auto" setting),
     * rounded down to a multiple of 0.25. Tier heights are rounded up to 16,
     * so this recovers the tier's nominal scale: 320 -> 1, 592 -> 2, 848 -> 3.
     */
    public static double autoYScale(int maxY, int seaLevel) {
        return Math.max(1.0, Math.floor((maxY - seaLevel) / 257.0 * 4.0) / 4.0);
    }

    public double cellSize() {
        return 16.0 * xzScale;
    }

    public double regionSize() {
        return regionCells * cellSize();
    }
}
