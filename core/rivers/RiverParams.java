package core.rivers;

/**
 * Tunables for the river system. All lengths are in blocks unless stated.
 * Field names match the "rivers" section of the JSON config (snake_case there).
 * Treat an instance as immutable once it has been handed to a generator.
 */
public final class RiverParams {
    // ---- which nodes are rivers ------------------------------------------
    /**
     * Catchment area (blocks^2) from which streams grow wider than widthCoeff,
     * weighted by the water running off it (RegionGenerator.runoff: about 1
     * per node on average, less where it is dry or hot, more where it is wet
     * or cold). Creeks start at half of it (RiverNetwork.CREEK_START).
     */
    public double minCatchmentBlocks2 = 33000;
    /** Lower bound of the above in nodes, so huge xz scales do not turn every node into a river. */
    public double minCatchmentCells = 6;

    // ---- hydraulic geometry: width = coeff * (Q / Qmin)^exp --------------
    // No upper cap (until 2026-11-17 maxWidth = 48; the user: rivers "without
    // a max size"); RiverNetwork.maxHalfWidth is the widest of a network.
    public double widthCoeff = 2.2;
    public double widthExp = 0.42;
    /**
     * How fast a river widens past a creek's width: the width law's growth
     * above widthCoeff, times this (RiverNetwork.computeWidths). 1.5 for a
     * while on 2026-11-21, then back to 1 (the user: rivers wider for the
     * same water is water "appearing out of nowhere"; more water instead, see
     * riverWater).
     */
    public double widthGrowth = 1.0;
    /**
     * The land is this much wetter for the rivers: the runoff the final
     * routing gathers into them is multiplied by it (RegionGenerator), so
     * rivers carry 50 % more water and grow by the width law as they would
     * with it (the user, 2026-11-21: "make land in general 50% wetter so
     * river volume grows by 50%"). Lakes keep what they were: the lake
     * basins are dug, and lakes in hollows found, from the plain runoff, and
     * a lake on a river is left dry by its inflow divided by this
     * (RiverNetwork, labelLakes). More creeks start (the creek threshold
     * stays), as on wetter land. 1 here (a network built on a flow as it is,
     * e.g. RiverDemo); the worlds set 1.5 (WorldSettings.RIVER_WATER).
     */
    public double riverWater = 1.0;
    /**
     * The riverWater the river moisture (RiverNetwork.moistureAt) was tuned
     * with: its thresholds are scaled by riverWater / moistWater, so less
     * river water makes fewer and smaller rivers but leaves the moisture
     * of the rivers that remain, and so the biomes, as they were (the user,
     * 2026-12-07: fewer creeks, "I dont want changes to biomes").
     */
    public double moistWater = 1.0;
    /** Creeks end at the first braid lane they cross and give it their water (RiverNetwork.catchCreeks); WorldSettings.deltasV2. */
    public boolean braidCatch = false;
    /** A lake is a lake where its floor dips under the sea's level (not sea): enclosed seas fill as lakes (WorldSettings.inlandSeaLakes, core.terrain.PlateWorld.pocketCont). */
    public boolean lakesOverSea = false;
    /** Drops of 2 .. 5 blocks become slopes of 1-block steps (RiverNetwork.computeSchedules); WorldSettings.gentleFalls. */
    public boolean gentleSteps = false;
    /** depth = depthBase + depthPerWidth * width, clamped to [1.5, maxDepth]. */
    public double depthBase = 1.0;
    public double depthPerWidth = 0.13;
    public double maxDepth = 6;

    // ---- lakes ------------------------------------------------------------
    /** A filled depression deeper than this (blocks) is a lake; shallower fill is just river. */
    public double lakeMinDepth = 1.2;
    /** How strongly terrain is forced up at the edge of a lake's node set. See RiverRasterizer. */
    public double rimStrength = 8;
    /** Extra depth dug into lake interiors so lakes are not all 1 block deep. */
    public double lakeExtraDepth = 5;

    /**
     * Water multiplier for lakes in natural hollows away from rivers (1 =
     * normal, 0 = none); see RiverRasterizer, depression lakes. Set from lake_frequency.
     */
    public double depressionLakes = 1.0;

    // ---- river centre lines -----------------------------------------------
    /** Random offset of river vertices, fraction of the node spacing. Breaks the 8-direction look. */
    public double jitter = 0.30;
    /**
     * Largest sideways shift of river courses on flat ground, fraction of the
     * node spacing, from a smooth noise field (bends a few nodes long).
     * 0 turns it off. Above about 0.8 rivers start to cut through hills.
     */
    public double meander = 0.6;
    /**
     * Below a 1-block step the water surface slopes down over this many
     * blocks of flowing water before it reaches the lower level (see
     * RiverNetwork.Edge). Changes no terrain. 0 = a plain 1-block step. At most 6.
     */
    public int maxRamp = 5;
    /** Smoothing passes along each river after jittering. */
    public int smoothIterations = 2;

    // ---- valley and bank shape --------------------------------------------
    /** Rise of valley walls per block of distance from the water edge. */
    public double bankSlope = 0.7;
    /** Beyond this distance from the water edge a river no longer lowers terrain. */
    public double valleyRadius = 48;
    /** Width of the guaranteed bank next to the channel. */
    public double leveeWidth = 1.5;
    /** Small-scale terrain detail fades to zero over this distance from the water edge. */
    public double detailFadeRadius = 24;

    // ---- vertical placement in the world ----------------------------------
    /** y of the topmost sea water block (sea level 63 means 62). */
    public int seaTopY = 62;
    /** Final clamp of ground y. Set from the dimension's build limits. */
    public int minGroundY = -56;
    public int maxGroundY = 310;
    /** The world's vertical scale (set from WorldSettings); lake islands get hillier with it. */
    public double yScale = 1.0;
}
